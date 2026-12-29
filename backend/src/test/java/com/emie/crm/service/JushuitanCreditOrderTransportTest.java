package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class JushuitanCreditOrderTransportTest {
  private static final String SO = "CRM-0123456789abcdef0123456789abcdef";
  private static final String NUMBER = "N2611260001";
  private static final String SANDBOX_WARNING = "【CRM沙箱测试，禁止实际发货】";
  private static final String OLD_BUYER = "CRM-C-" + "a".repeat(40);
  private static final String OLD_REMARK = SANDBOX_WARNING + "CRM订单：o1；审批快照时CRM已收：0.00；账期挂账（非实收）；财务须在聚水潭审核";
  private final ObjectMapper mapper = new ObjectMapper();
  private CrmRepository db;
  private JushuitanClient client;
  private JushuitanCreditPushService queue;
  private JushuitanService shipments;
  private PlatformTransactionManager manager;
  private JdbcTemplate jdbc;
  private JushuitanCreditOrderTransport transport;
  private String persisted;
  private boolean linked;

  private JsonNode json(String value) throws Exception { return mapper.readTree(value); }
  private ObjectNode saved() throws Exception { return (ObjectNode)json(persisted); }
  private JushuitanCreditOrderTransport configured(String environment, String mode) {
    return new JushuitanCreditOrderTransport(db,client,mapper,manager,queue,shipments,environment,mode);
  }

  @BeforeEach void setup() throws Exception {
    db=mock(CrmRepository.class); client=mock(JushuitanClient.class); queue=mock(JushuitanCreditPushService.class);
    shipments=mock(JushuitanService.class); manager=mock(PlatformTransactionManager.class); jdbc=mock(JdbcTemplate.class);
    when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    when(db.jdbc()).thenReturn(jdbc);
    when(db.state(true)).thenReturn(mapper.createObjectNode());
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree((String)call.getArgument(0)));
    when(db.encode(any())).thenAnswer(call->mapper.writeValueAsString(call.getArgument(0)));
    when(db.rows(anyString(),eq("o1"))).thenAnswer(call->{
      String sql=call.getArgument(0);
      if(sql.contains("FROM jst_document_sales")) return linked?List.of(Map.of("order_id","o1")):List.of();
      return persisted==null?List.of():List.of(Map.of("payload",persisted));
    });
    when(jdbc.update(anyString(),any(Object[].class))).thenAnswer(call->{
      String sql=call.getArgument(0); Object[] args=(Object[])call.getRawArguments()[1];
      if(sql.startsWith("INSERT INTO jst_shipments")) persisted=(String)args[1];
      else if(sql.startsWith("UPDATE jst_shipments")) persisted=(String)args[0];
      else fail("Unexpected persistence: "+sql);
      return 1;
    });
    when(client.configured()).thenReturn(true); when(client.uploadsEnabled()).thenReturn(true);
    when(queue.renew(any())).thenReturn(true);
    doAnswer(call->{
      ObjectNode request=call.getArgument(0);
      ((ObjectNode)request.path("items").get(0)).put("i_id","STYLE-A").put("shop_i_id","STYLE-A");
      return null;
    }).when(shipments).validateCreditRequest(any());
    when(client.upload(any())).thenReturn(upload(true,"123",SO));
    when(client.query(eq("/open/orders/single/query"),any())).thenReturn(queried("WaitConfirm",123,SO));
    transport=configured("sandbox","ON_ACCOUNT_TENDER");
  }

  private JushuitanCreditPushService.Submission submission() throws Exception {
    return new JushuitanCreditPushService.Submission("o1",SO,"approval-1","instance-1","sandbox",json("""
        {"id":"o1","customerId":"c1","customer":"客户甲","type":"销售订单","status":"已批准","total":10,"paid":0,
         "items":[{"product":"p1","qty":1,"price":10}]}
        """),json("""
        [{"id":"p1","name":"产品甲","source":"jushuitan","enabled":true,"jstEnvironment":"sandbox","jstSku":"A"}]
        """),json("""
        {"accountingMode":"ON_ACCOUNT_TENDER","shopId":1,"warehouseId":15136229,"items":[{"skuId":"A"}],
         "recipient":{"name":"客户甲","phone":"13800000000","address":"广东省深圳市南山区测试路1号"}}
        """),"attempt-1");
  }

  private JsonNode upload(boolean success,String id,String so) throws Exception {
    return json("{\"code\":0,\"data\":{\"datas\":[{\"so_id\":\""+so+"\",\"o_id\":"+id+",\"issuccess\":"+success+"}]}}");
  }

  private JushuitanCreditPushService.Submission numbered(String soId, String attempt) throws Exception {
    var original = submission(); var snapshot = (ObjectNode) original.orderSnapshot().deepCopy();
    snapshot.put("orderNumber", NUMBER);
    return new JushuitanCreditPushService.Submission(original.orderId(), soId, original.approvalUuid(), original.instanceCode(),
        original.environment(), snapshot, original.products(), original.input(), attempt);
  }

  private JsonNode emptyNumberLookup() throws Exception {
    return json("{\"code\":0,\"data\":{\"orders\":[],\"has_next\":false}}");
  }

  @Test void newBusinessNumberIsUsedByNativeOrderPaymentAndItemReferencesAfterReadOnlyCollisionCheck() throws Exception {
    var submission = numbered(NUMBER, "number-first"); var before = submission.orderSnapshot().deepCopy();
    when(client.query(eq("/open/orders/single/query"), any())).thenAnswer(call -> {
      JsonNode query = call.getArgument(1);
      assertEquals(1, query.path("shop_id").asLong()); assertEquals(NUMBER, query.path("so_ids").get(0).asText());
      assertFalse(saved().path("upstreamAttempted").asBoolean()); return emptyNumberLookup();
    });
    when(client.upload(any())).thenAnswer(call -> {
      JsonNode request = ((JsonNode) call.getArgument(0)).get(0);
      assertEquals(NUMBER, request.path("so_id").asText());
      assertEquals("亿觅CRM推送", request.path("labels").asText());
      assertEquals(NUMBER + "-1", request.path("items").get(0).path("outer_oi_id").asText());
      assertEquals(NUMBER + "-PAY", request.path("pay").path("outer_pay_id").asText());
      assertEquals(NUMBER, request.path("pay").path("buyer_account").asText());
      return upload(true, "123", NUMBER);
    });
    assertEquals("ACCEPTED", transport.push(submission).path("status").asText());
    assertEquals(NUMBER, saved().path("soId").asText()); assertEquals(before, submission.orderSnapshot());
    assertEquals(0, saved().path("snapshot").path("paid").asInt());
    verify(client, times(1)).query(eq("/open/orders/single/query"), any()); verify(client, times(1)).upload(any());
  }

  @Test void collisionOrUnverifiableLookupBlocksANewNumberWithoutClaimingAnUpstreamAttempt() throws Exception {
    for (JsonNode response : new JsonNode[]{queried("WaitConfirm", 999, NUMBER), json("{\"code\":500}"), json("{\"code\":0,\"data\":{}}")}) {
      persisted = null;
      when(client.query(eq("/open/orders/single/query"), any())).thenReturn(response);
      assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(numbered(NUMBER, "number-first")));
      assertEquals(NUMBER, saved().path("soId").asText()); assertFalse(saved().path("upstreamAttempted").asBoolean());
      assertFalse(saved().path("busy").asBoolean());
    }
    persisted = null;
    when(client.query(eq("/open/orders/single/query"), any())).thenThrow(new ApiException("lookup unavailable"));
    assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(numbered(NUMBER, "number-first")));
    assertFalse(saved().path("upstreamAttempted").asBoolean());
    verify(client, never()).upload(any()); verify(queue, times(4)).renew(any());
  }

  @Test void unknownNumberedUploadOnlyQueriesTheFrozenShopAndNeverResends() throws Exception {
    when(client.query(eq("/open/orders/single/query"), any())).thenReturn(emptyNumberLookup());
    when(client.upload(any())).thenThrow(new ApiException("timeout"));
    assertEquals("UNKNOWN", transport.push(numbered(NUMBER, "number-first")).path("status").asText());
    var original = saved().path("request").deepCopy(); var source = numbered(NUMBER, "number-recovery");
    var changed = (ObjectNode) source.input().deepCopy(); changed.put("shopId", 999).put("warehouseId", 999);
    var retry = new JushuitanCreditPushService.Submission(source.orderId(), NUMBER, source.approvalUuid(), source.instanceCode(),
        source.environment(), source.orderSnapshot(), mapper.createArrayNode(), changed, source.attemptId());
    when(client.query(eq("/open/orders/single/query"), any())).thenAnswer(call -> {
      JsonNode query = call.getArgument(1);
      assertEquals(1, query.path("shop_id").asLong()); assertEquals(NUMBER, query.path("so_ids").get(0).asText());
      return queried("Sent", 123, NUMBER);
    });
    assertEquals("SHIPPED", transport.push(retry).path("status").asText());
    assertEquals(original, saved().path("request")); verify(client, times(1)).upload(any());
    verify(queue, times(3)).renew(any()); verify(client, times(2)).query(eq("/open/orders/single/query"), any());
  }

  @Test void anUnrelatedBusinessNumberCannotAuthorizeOrReplaceThePersistedFrozenSnapshot() throws Exception {
    assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(numbered("N2611260002", "foreign")));
    assertNull(persisted); verify(client, never()).query(anyString(), any()); verify(client, never()).upload(any());
    when(client.query(eq("/open/orders/single/query"), any())).thenReturn(emptyNumberLookup());
    when(client.upload(any())).thenReturn(upload(true, "123", NUMBER));
    transport.push(numbered(NUMBER, "first"));
    var changed = saved(); ((ObjectNode) changed.path("snapshot")).put("orderNumber", "N2611260002"); persisted = changed.toString();
    assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(numbered(NUMBER, "second")));
    verify(client, times(1)).upload(any());
  }

  @Test void aConfirmedNumberedRejectionRetriesOnlyTheSameFrozenBodyAfterAnotherEmptyCollisionCheck() throws Exception {
    when(client.query(eq("/open/orders/single/query"), any())).thenReturn(emptyNumberLookup());
    when(client.upload(any())).thenReturn(upload(false, "0", NUMBER));
    assertEquals("FAILED", transport.push(numbered(NUMBER, "first")).path("status").asText());
    var frozen = saved().path("request").deepCopy(); var original = numbered(NUMBER, "explicit-retry");
    var changedInput = (ObjectNode) original.input().deepCopy(); changedInput.put("shopId", 999);
    var retry = new JushuitanCreditPushService.Submission(original.orderId(), NUMBER, original.approvalUuid(), original.instanceCode(),
        original.environment(), original.orderSnapshot(), original.products(), changedInput, original.attemptId());
    when(client.upload(any())).thenAnswer(call -> {
      assertEquals(frozen, ((JsonNode) call.getArgument(0)).get(0)); return upload(true, "123", NUMBER);
    });
    assertEquals("ACCEPTED", transport.push(retry).path("status").asText());
    assertEquals(frozen, saved().path("request"));
    verify(client, times(2)).query(eq("/open/orders/single/query"), any()); verify(client, times(2)).upload(any());
    verify(db, times(1)).audit(eq("SYSTEM"), anyString(), any(JsonNode.class));
  }

  @Test void aCollisionAfterConfirmedRejectionDoesNotPermitASecondNumberedUpload() throws Exception {
    when(client.query(eq("/open/orders/single/query"), any())).thenReturn(emptyNumberLookup());
    when(client.upload(any())).thenReturn(upload(false, "0", NUMBER)); transport.push(numbered(NUMBER, "first"));
    var frozen = saved().path("request").deepCopy();
    when(client.query(eq("/open/orders/single/query"), any())).thenReturn(queried("WaitConfirm", 999, NUMBER));
    assertTrue(assertThrows(JushuitanCreditPushService.Blocked.class,
        () -> transport.push(numbered(NUMBER, "explicit-retry"))).getMessage().contains("已存在"));
    assertEquals(frozen, saved().path("request")); assertTrue(saved().path("confirmedRejected").asBoolean());
    assertTrue(saved().path("upstreamAttempted").asBoolean()); verify(client, times(1)).upload(any());
  }

  @Test void anExistingCrmRequestOnANumberedOrderRetainsItsExactIdentityDuringUnknownRecovery() throws Exception {
    var record = oldFrozenRecord("UNKNOWN", false); ((ObjectNode) record.path("snapshot")).put("orderNumber", NUMBER);
    persisted = record.toString(); var frozen = record.path("request").deepCopy();
    when(client.query(eq("/open/orders/single/query"), any())).thenAnswer(call -> {
      JsonNode query = call.getArgument(1);
      assertEquals(SO, query.path("so_ids").get(0).asText()); return queried("WaitConfirm", 123, SO);
    });
    assertEquals("ACCEPTED", transport.push(numbered(SO, "legacy-recovery")).path("status").asText());
    assertEquals(frozen, saved().path("request")); assertEquals(SO + "-PAY", saved().at("/request/pay/outer_pay_id").asText());
    verify(client, never()).upload(any()); verify(queue, times(1)).renew(any()); verify(shipments, never()).validateCreditRequest(any());
  }

  private JushuitanCreditPushService.Submission submitted(String approvalUuid,String instanceCode,String identity) throws Exception {
    var original=submission();var order=(ObjectNode)original.orderSnapshot().deepCopy();
    order.put("status","审批中");order.putObject("approvalDraft").put("creditFulfillment",true);
    return new JushuitanCreditPushService.Submission(original.orderId(),original.soId(),approvalUuid,instanceCode,
        original.environment(),order,original.products(),original.input(),original.attemptId(),2,"ORDER_SUBMISSION",identity);
  }

  @Test void formalSubmissionPushesBeforeFeishuInstanceExistsAndDoesNotBookCash() throws Exception {
    var submitted=submitted("initial-approval","","submission-stable");var before=submitted.orderSnapshot().deepCopy();
    assertEquals("ACCEPTED",transport.push(submitted).path("status").asText());
    assertEquals("审批中",saved().path("snapshot").path("status").asText());
    assertEquals("ORDER_SUBMISSION",saved().path("trigger").asText());
    assertEquals("submission-stable",saved().path("submissionId").asText());
    assertEquals(0,saved().path("snapshot").path("paid").asInt());
    String remark=saved().path("request").path("remark").asText();
    assertEquals(SANDBOX_WARNING,remark.strip());
    assertFalse(remark.contains("CRM订单"));assertFalse(remark.contains("审批"));assertFalse(remark.contains("账期挂账"));
    assertEquals(before,submitted.orderSnapshot());verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void firstAutomaticSubmissionUsesSnapshotCustomerAndOnlyBusinessRemarkWhileKeepingNoncashSettlement() throws Exception {
    var automatic=submitted("initial-approval","","submission-stable");
    var snapshot=(ObjectNode)automatic.orderSnapshot();
    String note="请按客户要求分箱\n到货前联系收货人";
    snapshot.put("customer","爱品儿（授权定制）").put("note",note);
    var before=snapshot.deepCopy();
    when(client.upload(any())).thenAnswer(call->{
      var request=((JsonNode)call.getArgument(0)).get(0);
      assertEquals("爱品儿（授权定制）",request.path("shop_buyer_id").asText());
      String remark=request.path("remark").asText();
      assertTrue(remark.startsWith(SANDBOX_WARNING));assertEquals(note,remark.substring(SANDBOX_WARNING.length()).strip());
      assertFalse(remark.contains("CRM订单"));assertFalse(remark.contains("审批"));assertFalse(remark.contains("账期"));
      assertFalse(remark.contains("财务"));assertFalse(remark.contains(SO));
      assertEquals(10,request.path("pay_amount").asInt());assertEquals(10,request.path("pay").path("amount").asInt());
      assertEquals("账期挂账（非实收）",request.path("pay").path("payment").asText());
      assertEquals(SO,request.path("so_id").asText());assertEquals(SO+"-PAY",request.path("pay").path("outer_pay_id").asText());
      assertEquals(SO,request.path("pay").path("buyer_account").asText());
      assertEquals(request,saved().path("request"));assertEquals(0,saved().path("snapshot").path("paid").asInt());
      return upload(true,"123",SO);
    });
    assertEquals("ACCEPTED",transport.push(automatic).path("status").asText());
    assertEquals(before,snapshot);assertFalse(saved().has("effectiveOrder"));
    verify(client,times(1)).upload(any());verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void productionAutomaticSubmissionSendsTheBusinessRemarkWithoutAnySystemPrefix() throws Exception {
    var original=submitted("initial-approval","","submission-stable");
    var products=original.products().deepCopy();((ObjectNode)products.get(0)).put("jstEnvironment","production");
    var snapshot=(ObjectNode)original.orderSnapshot().deepCopy();snapshot.put("customer","爱品儿（授权定制）").put("note","请分箱送货");
    var production=new JushuitanCreditPushService.Submission(original.orderId(),SO,original.approvalUuid(),original.instanceCode(),"production",
        snapshot,products,original.input(),original.attemptId(),original.policyVersion(),original.trigger(),original.submissionId());
    when(client.upload(any())).thenAnswer(call->{
      var request=((JsonNode)call.getArgument(0)).get(0);
      assertEquals("爱品儿（授权定制）",request.path("shop_buyer_id").asText());assertEquals("请分箱送货",request.path("remark").asText());
      assertEquals("账期挂账（非实收）",request.path("pay").path("payment").asText());return upload(true,"123",SO);
    });
    assertEquals("ACCEPTED",configured("production","ON_ACCOUNT_TENDER").push(production).path("status").asText());
    assertEquals(0,saved().path("snapshot").path("paid").asInt());verify(db,never()).receipt(any());
  }

  /** Simulates a request already durably written by the earlier hash/system-remark mapper. */
  private ObjectNode oldFrozenRecord(String status,boolean rejected) throws Exception {
    var request=(ObjectNode)json("""
        {"shop_id":1,"wms_co_id":15136229,"shop_status":"WAIT_SELLER_SEND_GOODS","order_date":"2026-11-24 09:00:00",
         "pay_amount":10,"freight":0,"receiver_name":"客户甲","receiver_mobile":"13800000000","receiver_address":"广东省深圳市南山区测试路1号",
         "items":[{"sku_id":"A","shop_sku_id":"A","i_id":"STYLE-A","shop_i_id":"STYLE-A","name":"产品甲","qty":1,"amount":10.0,"price":10,"base_price":10}],
         "pay":{"amount":10,"payment":"账期挂账（非实收）","seller_account":"EMIE-CRM","pay_date":"2026-11-24 09:00:00"}}
        """);
    request.put("so_id",SO).put("shop_buyer_id",OLD_BUYER).put("remark",OLD_REMARK);
    ((ObjectNode)request.path("items").get(0)).put("outer_oi_id",SO+"-1");
    ((ObjectNode)request.path("pay")).put("outer_pay_id",SO+"-PAY").put("buyer_account",SO);
    var record=mapper.createObjectNode().put("orderId","o1").put("soId",SO).put("environment","sandbox")
        .put("approvalUuid","approval-1").put("instanceCode","instance-1").put("creditFulfillment",true)
        .put("accountingMode","ON_ACCOUNT_TENDER").put("status",status).put("upstreamAttempted",true)
        .put("confirmedRejected",rejected).put("attemptId","legacy-attempt").put("transportVersion","legacy-frozen-version").put("busy",false);
    record.set("request",request);record.set("snapshot",submission().orderSnapshot().deepCopy());return record;
  }

  @Test void unknownLegacyHashAndSystemRemarkRemainFrozenAndOnlyTheOriginalIdentityIsQueried() throws Exception {
    persisted=oldFrozenRecord("UNKNOWN",false).toString();var original=saved().path("request").deepCopy();
    var submission=submission();((ObjectNode)submission.orderSnapshot()).put("customer","客户已改名").put("note","新规则的业务备注");
    when(client.query(eq("/open/orders/single/query"),any())).thenAnswer(call->{
      JsonNode query=call.getArgument(1);assertEquals(1,query.path("shop_id").asLong());assertEquals(SO,query.path("so_ids").get(0).asText());
      return queried("WaitConfirm",123,SO);
    });
    var result=transport.push(submission);
    assertEquals("ACCEPTED",result.path("status").asText());assertEquals(SO,result.path("soId").asText());
    assertEquals(original,saved().path("request"));assertEquals(OLD_BUYER,saved().path("request").path("shop_buyer_id").asText());
    assertEquals(OLD_REMARK,saved().path("request").path("remark").asText());
    assertFalse(saved().path("request").has("labels"));
    assertEquals(SO+"-PAY",saved().path("request").path("pay").path("outer_pay_id").asText());
    verify(client,never()).upload(any());verify(shipments,never()).validateCreditRequest(any());verify(queue,times(1)).renew(any());
    verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void explicitlyRejectedLegacyRequestRetriesTheSameOldHashRemarkAndPaymentReferences() throws Exception {
    var retained=oldFrozenRecord("FAILED",true);((ObjectNode)retained.path("snapshot")).put("orderNumber",NUMBER);
    persisted=retained.toString();var original=saved().path("request").deepCopy();
    var base=numbered(SO,"legacy-explicit-original");var snapshot=(ObjectNode)base.orderSnapshot().deepCopy();snapshot.put("customer","客户已改名").put("note","新的业务备注");
    var retry=new JushuitanCreditPushService.Submission(base.orderId(),SO,base.approvalUuid(),base.instanceCode(),base.environment(),
        snapshot,base.products(),base.input(),"explicit-new-attempt");
    when(client.upload(any())).thenAnswer(call->{
      var request=((JsonNode)call.getArgument(0)).get(0);
      assertEquals(original,request);assertEquals(original,saved().path("request"));
      assertFalse(request.has("labels"));
      assertEquals(OLD_BUYER,request.path("shop_buyer_id").asText());assertEquals(OLD_REMARK,request.path("remark").asText());
      assertEquals(SO,request.path("so_id").asText());assertEquals(SO+"-PAY",request.path("pay").path("outer_pay_id").asText());
      assertEquals(SO,request.path("pay").path("buyer_account").asText());assertEquals("账期挂账（非实收）",request.path("pay").path("payment").asText());
      return upload(true,"123",SO);
    });
    assertEquals("ACCEPTED",transport.push(retry).path("status").asText());assertEquals(original,saved().path("request"));
    verify(client,times(1)).upload(any());verify(queue,times(2)).renew(retry);verify(client,never()).query(eq("/open/orders/single/query"),any());
    assertEquals(0,saved().path("snapshot").path("paid").asInt());verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void feishuResubmissionKeepsTheOriginalErpIdentityAndCannotUploadTwice() throws Exception {
    transport.push(submitted("first-approval","","submission-stable"));
    assertEquals("ACCEPTED",transport.push(submitted("replacement-approval","new-instance","submission-stable")).path("status").asText());
    verify(client,times(1)).upload(any());
    assertThrows(JushuitanCreditPushService.Blocked.class,
        ()->transport.push(submitted("replacement-approval","new-instance","different-submission")));
    verify(client,times(1)).upload(any());
  }
  private JsonNode queried(String status,long id,String so) throws Exception {
    return json("{\"code\":0,\"data\":{\"has_next\":false,\"orders\":[{\"shop_id\":1,\"so_id\":\""+so+"\",\"o_id\":"+id+",\"status\":\""+status+"\"}]}}");
  }

  @Test void explicitServerAccountingModeAndUploadCapabilityAreBothRequired() throws Exception {
    for(String mode:new String[]{"","CREDIT","on_account_tender"}) {
      var disabled=configured("sandbox",mode); assertFalse(disabled.ready());
      assertThrows(JushuitanCreditPushService.Blocked.class,()->disabled.push(submission()));
    }
    assertFalse(configured("unknown","ON_ACCOUNT_TENDER").ready());
    when(client.configured()).thenReturn(false); assertFalse(transport.ready());
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    when(client.configured()).thenReturn(true); when(client.uploadsEnabled()).thenReturn(false);
    assertFalse(transport.ready()); assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    assertNull(persisted); verify(client,never()).upload(any()); verify(queue,never()).renew(any());
  }

  @Test void rejectsWrongEnvironmentOrUnconfirmedInputBeforePersistence() throws Exception {
    var original=submission();
    var wrongMode=(ObjectNode)original.input().deepCopy(); wrongMode.remove("accountingMode");
    var invalidMode=new JushuitanCreditPushService.Submission(original.orderId(),SO,original.approvalUuid(),original.instanceCode(),
        "sandbox",original.orderSnapshot(),original.products(),wrongMode,original.attemptId());
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(invalidMode));
    var wrongEnvironment=new JushuitanCreditPushService.Submission(original.orderId(),SO,original.approvalUuid(),original.instanceCode(),
        "production",original.orderSnapshot(),original.products(),original.input(),original.attemptId());
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(wrongEnvironment));
    assertNull(persisted); verify(client,never()).upload(any());
  }

  @Test void persistsApprovalAndExactValidatedRequestBeforeRenewedUploadWithoutChangingCrmMoney() throws Exception {
    var submission=submission(); var orderBefore=submission.orderSnapshot().deepCopy(); var inputBefore=submission.input().deepCopy();
    when(client.upload(any())).thenAnswer(call->{
      var record=saved(); var actual=((JsonNode)call.getArgument(0)).get(0);
      assertTrue(record.path("upstreamAttempted").asBoolean());
      assertTrue(record.path("busy").asBoolean()); assertEquals("SUBMITTING",record.path("status").asText());
      assertEquals(actual,record.path("request")); assertEquals("STYLE-A",actual.path("items").get(0).path("i_id").asText());
      assertFalse(actual.has("receiver_state")); assertFalse(actual.has("receiver_city")); assertFalse(actual.has("receiver_district"));
      assertEquals(10,actual.path("pay").path("amount").asInt());
      assertEquals("账期挂账（非实收）",actual.path("pay").path("payment").asText());
      assertEquals(0,record.path("snapshot").path("paid").asInt()); assertFalse(record.has("effectiveOrder"));
      verify(queue,times(2)).renew(submission);
      return upload(true,"123",SO);
    });
    var result=transport.push(submission);
    assertEquals("ACCEPTED",result.path("status").asText()); assertEquals(123,result.path("oId").asLong());
    var record=saved(); assertEquals(SO,record.path("soId").asText());
    assertEquals("approval-1",record.path("approvalUuid").asText()); assertEquals("instance-1",record.path("instanceCode").asText());
    assertEquals("sandbox",record.path("environment").asText()); assertTrue(record.path("creditFulfillment").asBoolean());
    assertEquals("ON_ACCOUNT_TENDER",record.path("accountingMode").asText()); assertFalse(record.path("busy").asBoolean());
    assertEquals(orderBefore,submission.orderSnapshot()); assertEquals(inputBefore,submission.input());
    verify(db,never()).state(any(JsonNode.class)); verify(db,never()).audit(anyString(),anyString());
    verify(db).audit(eq("SYSTEM"),eq("飞书审批自动账期推送：o1"),argThat(details->
        details.path("soId").asText().equals(SO) && details.path("approvalUuid").asText().equals("approval-1")
        && details.path("instanceCode").asText().equals("instance-1") && details.path("accountingMode").asText().equals("ON_ACCOUNT_TENDER")
        && details.path("noncash").asBoolean() && details.size()==5));
  }

  @Test void readOnlyPreflightFailureAndLostLeaseNeverUpload() throws Exception {
    doThrow(new ApiException("仓库不存在")).when(shipments).validateCreditRequest(any());
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    assertFalse(saved().path("upstreamAttempted").asBoolean()); assertFalse(saved().path("busy").asBoolean());
    verify(queue,times(1)).renew(any()); verify(client,never()).upload(any());
    String beforeLostLease = persisted;
    doNothing().when(shipments).validateCreditRequest(any()); when(queue.renew(any())).thenReturn(false);
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    assertEquals(beforeLostLease,persisted); verify(client,never()).upload(any());
  }

  @Test void refusesOtherShipmentIdentityOrExistingSalesDocument() throws Exception {
    linked=true;
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    assertNull(persisted); linked=false; transport.push(submission());
    var record=saved(); record.put("soId","CRM-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"); persisted=record.toString();
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    verify(client,times(1)).upload(any());
  }

  @Test void timeoutAndRepeatPushOnlyQueryFrozenOriginalIdentity() throws Exception {
    when(client.upload(any())).thenThrow(new ApiException("timeout"));
    assertEquals("UNKNOWN",transport.push(submission()).path("status").asText());
    var first=saved().path("request").deepCopy();
    var original=submission(); var changed=(ObjectNode)original.input().deepCopy(); changed.put("shopId",999).put("warehouseId",999);
    var retry=new JushuitanCreditPushService.Submission("o1",SO,"approval-1","instance-1","sandbox",
        original.orderSnapshot(),mapper.createArrayNode(),changed,"attempt-2");
    when(client.query(eq("/open/orders/single/query"),any())).thenAnswer(call->{
      JsonNode query=call.getArgument(1); assertEquals(1,query.path("shop_id").asLong());
      assertEquals(SO,query.path("so_ids").get(0).asText()); return queried("Sent",123,SO);
    });
    var result=transport.push(retry);
    assertEquals("SHIPPED",result.path("status").asText()); assertEquals("Sent",result.path("nativeStatus").asText());
    assertEquals(first,saved().path("request")); verify(client,times(1)).upload(any()); verify(queue,times(3)).renew(any());
  }

  @Test void uploadSuccessRequiresMatchingSoAndStrictPositiveIntegralOrderId() throws Exception {
    for(String id:new String[]{"0","-1","123.5","\"123\"","9223372036854775808","18446744073709551616"}) {
      persisted=null; when(client.upload(any())).thenReturn(upload(true,id,SO));
      assertEquals("UNKNOWN",transport.push(submission()).path("status").asText(),id);
    }
    persisted=null; when(client.upload(any())).thenReturn(upload(true,"123","OTHER"));
    assertEquals("UNKNOWN",transport.push(submission()).path("status").asText());
    persisted=null; when(client.upload(any())).thenReturn(json("{\"code\":0,\"data\":{\"datas\":[{\"so_id\":\""+SO+"\",\"o_id\":123,\"issuccess\":\"true\"}]}}"));
    assertEquals("UNKNOWN",transport.push(submission()).path("status").asText());
  }

  @Test void explicitRejectionIsFailedButAnotherPushStillCannotBlindlyResend() throws Exception {
    when(client.upload(any())).thenReturn(upload(false,"0",SO));
    var result=transport.push(submission()); assertEquals("FAILED",result.path("status").asText());
    assertTrue(result.path("upstreamAttempted").asBoolean());
    when(client.query(eq("/open/orders/single/query"),any())).thenReturn(json("{\"code\":0,\"data\":{\"orders\":[]}}"));
    assertEquals("UNKNOWN",transport.push(submission()).path("status").asText()); verify(client,times(1)).upload(any());
  }

  @Test void explicitNewAttemptCanResendConfirmedRejectionUsingIdenticalFrozenRequest() throws Exception {
    when(client.upload(any())).thenReturn(upload(false,"0",SO));
    var original = submission();
    ((ObjectNode) original.orderSnapshot()).put("freight", 3.25).put("total", 13.25);
    transport.push(original); var frozen=saved().path("request").deepCopy();
    assertEquals("3.25", frozen.path("freight").asText());
    assertEquals("13.25", frozen.path("pay_amount").asText());
    assertEquals(10, frozen.at("/items/0/amount").asInt());
    assertTrue(saved().path("confirmedRejected").asBoolean());
    var changed=(ObjectNode)original.input().deepCopy(); changed.put("shopId",999).put("freight",0);
    var retry=new JushuitanCreditPushService.Submission("o1",SO,"approval-1","instance-1","sandbox",
        original.orderSnapshot(),original.products(),changed,"explicit-retry-2");
    when(client.upload(any())).thenAnswer(call->{
      assertEquals(frozen,((JsonNode)call.getArgument(0)).get(0)); assertEquals(frozen,saved().path("request"));
      assertFalse(saved().path("confirmedRejected").asBoolean()); return upload(true,"123",SO);
    });
    assertEquals("ACCEPTED",transport.push(retry).path("status").asText());
    verify(client,times(2)).upload(any()); verify(client,never()).query(eq("/open/orders/single/query"),any());
    verify(queue,times(2)).renew(retry);
    verify(db,times(1)).audit(eq("SYSTEM"),eq("飞书审批自动账期推送：o1"),any(JsonNode.class));
  }

  @Test void changedReadOnlyValidationBlocksRejectedRetryWithoutChangingFrozenPayload() throws Exception {
    when(client.upload(any())).thenReturn(upload(false,"0",SO)); transport.push(submission());
    var frozen=saved().path("request").deepCopy(); var original=submission();
    var retry=new JushuitanCreditPushService.Submission("o1",SO,"approval-1","instance-1","sandbox",
        original.orderSnapshot(),original.products(),original.input(),"explicit-retry-2");
    doAnswer(call->{
      ObjectNode request=call.getArgument(0); ((ObjectNode)request.path("items").get(0)).put("i_id","NEW-STYLE"); return null;
    }).when(shipments).validateCreditRequest(any());
    var failure=assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(retry));
    assertTrue(failure.getMessage().contains("不能修改冻结请求")); assertEquals(frozen,saved().path("request"));
    assertTrue(saved().path("confirmedRejected").asBoolean()); assertTrue(saved().path("upstreamAttempted").asBoolean());
    verify(client,times(1)).upload(any()); verify(queue,times(1)).renew(retry);
  }

  @Test void staleUploadCompletionCannotOverwriteNewerReconciledShipmentStatus() throws Exception {
    when(client.upload(any())).thenAnswer(call->{
      var newer=transport.reconcile(submission()); assertEquals("ACCEPTED",newer.path("status").asText());
      throw new ApiException("late timeout");
    });
    assertEquals("UNKNOWN",transport.push(submission()).path("status").asText());
    assertEquals("ACCEPTED",saved().path("status").asText()); assertEquals("WaitConfirm",saved().path("nativeStatus").asText());
    verify(client,times(1)).upload(any());
  }

  @Test void queryRetainsUncertaintyForMissingMismatchedDuplicateOrInvalidOrderAndNeverUploads() throws Exception {
    when(client.upload(any())).thenThrow(new ApiException("timeout")); transport.push(submission());
    for(JsonNode response:new JsonNode[]{json("{\"code\":0,\"data\":{\"orders\":[]}}"),queried("WaitConfirm",0,SO),
        queried("WaitConfirm",123,"OTHER"),json("{\"code\":500,\"data\":{\"orders\":[]}}"),
        json("{\"code\":0,\"data\":{\"orders\":[{\"so_id\":\""+SO+"\",\"o_id\":123},{\"so_id\":\""+SO+"\",\"o_id\":124}]}}")}) {
      when(client.query(eq("/open/orders/single/query"),any())).thenReturn(response);
      assertEquals("UNKNOWN",transport.reconcile(submission()).path("status").asText());
    }
    verify(client,times(1)).upload(any());
    persisted=null;
    assertEquals("UNKNOWN",transport.reconcile(submission()).path("status").asText()); assertNull(persisted);
  }

  @Test void exposesNativeWaitPayAndRejectsChangedUpstreamIdentity() throws Exception {
    transport.push(submission());
    when(client.query(eq("/open/orders/single/query"),any())).thenReturn(queried("WaitPay",123,SO));
    var result=transport.reconcile(submission()); assertEquals("ACCEPTED",result.path("status").asText());
    assertEquals("WaitPay",result.path("nativeStatus").asText()); assertTrue(result.path("message").asText().contains("仍待付款"));
    when(client.query(eq("/open/orders/single/query"),any())).thenReturn(queried("Sent",124,SO));
    assertEquals("UNKNOWN",transport.reconcile(submission()).path("status").asText());
    var wrongShop=(ObjectNode)queried("Sent",123,SO); ((ObjectNode)wrongShop.path("data").path("orders").get(0)).put("shop_id",2);
    when(client.query(eq("/open/orders/single/query"),any())).thenReturn(wrongShop);
    assertEquals("UNKNOWN",transport.reconcile(submission()).path("status").asText()); verify(client,times(1)).upload(any());
  }

  @Test void refusesAmountsThatWouldLosePrecisionInThePersistedFrozenRequest() throws Exception {
    var original=submission(); var order=(ObjectNode)original.orderSnapshot().deepCopy();
    order.put("total","9007199254740993.01"); ((ObjectNode)order.path("items").get(0)).put("price","9007199254740993.01");
    var invalid=new JushuitanCreditPushService.Submission("o1",SO,"approval-1","instance-1","sandbox",
        order,original.products(),original.input(),original.attemptId());
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(invalid));
    assertNull(persisted); verify(client,never()).upload(any());
  }

  @Test void logisticsChoiceIsFrozenForTheErpRequestAndUnknownResultsAreQueryOnly() throws Exception {
    var original = submitted("first-approval", "", "submission-stable");
    var order = (ObjectNode) original.orderSnapshot().deepCopy();
    order.withObject("approvalDraft").put("logisticsMode", "CARRIER").put("logisticsCode", "SF.5").put("logisticsCompany", "顺丰到付");
    var input = (ObjectNode) original.input().deepCopy();
    input.put("logisticsMode", "CARRIER").put("logisticsCode", "SF.5").put("logisticsCompany", "顺丰到付");
    var shipment = new JushuitanCreditPushService.Submission(original.orderId(),original.soId(),original.approvalUuid(),
        original.instanceCode(),original.environment(),order,original.products(),input,original.attemptId(),
        original.policyVersion(),original.trigger(),original.submissionId());
    when(client.upload(any())).thenAnswer(call -> {
      var payload = ((JsonNode) call.getArgument(0)).get(0);
      assertEquals("SF.5", payload.path("lc_id").asText());
      assertEquals("顺丰到付", payload.path("logistics_company").asText());
      assertEquals(payload, saved().path("request"));
      throw new ApiException("isolated timeout");
    });
    assertEquals("UNKNOWN", transport.push(shipment).path("status").asText());
    var frozen = saved().path("request").deepCopy();
    assertEquals("ACCEPTED", transport.reconcile(shipment).path("status").asText());
    assertEquals(frozen, saved().path("request"));
    verify(client,times(1)).upload(any());verify(db,never()).receipt(any());
  }

  @Test void aPreviouslySelectedCarrierCannotSilentlyBecomeWarehouseArrangedDuringRebuild() throws Exception {
    doThrow(new ApiException("isolated preflight failure")).when(shipments).validateCreditRequest(any());
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    var previous=saved();((ObjectNode)previous.path("request")).put("lc_id","SF.5").put("logistics_company","顺丰到付");
    persisted=previous.toString();
    assertThrows(JushuitanCreditPushService.Blocked.class,()->transport.push(submission()));
    assertEquals("SF.5",saved().path("request").path("lc_id").asText());verify(client,never()).upload(any());
  }

  @Test void revisedOrderUsesOneSuffixedIdentityForLookupUploadPaymentAndItems() throws Exception {
    String so = NUMBER + "-R2";
    var original = submitted("revision-approval", "", "second-revision");
    var snapshot = (ObjectNode) original.orderSnapshot().deepCopy();
    snapshot.put("orderNumber", NUMBER);
    var submission = new JushuitanCreditPushService.Submission(original.orderId(), so, original.approvalUuid(),
        original.instanceCode(), original.environment(), snapshot, original.products(), original.input(),
        original.attemptId(), original.policyVersion(), original.trigger(), original.submissionId());
    var origin = mapper.createObjectNode().put("soId", NUMBER + "-R1").put("oId", 99);
    try (var revisions = mockStatic(OrderRevisionService.class)) {
      revisions.when(() -> OrderRevisionService.executionOrigin(db, "o1", so)).thenReturn(origin);
      when(client.query(eq("/open/orders/single/query"), any())).thenAnswer(call -> {
        JsonNode query = call.getArgument(1);
        assertEquals(so, query.at("/so_ids/0").asText());
        return emptyNumberLookup();
      });
      when(client.upload(any())).thenAnswer(call -> {
        verify(shipments).verifyCancelledCreditRevision(origin);
        JsonNode request = ((JsonNode) call.getArgument(0)).get(0);
        assertEquals(so, request.path("so_id").asText());
        assertEquals(so + "-1", request.at("/items/0/outer_oi_id").asText());
        assertEquals(so + "-PAY", request.at("/pay/outer_pay_id").asText());
        return upload(true, "123", so);
      });
      assertEquals("ACCEPTED", transport.push(submission).path("status").asText());
      verify(client).query(eq("/open/orders/single/query"), any());
      verify(client).upload(any());
      assertEquals(so, saved().path("soId").asText());
      assertEquals(NUMBER, saved().at("/snapshot/orderNumber").asText());
    }
  }

  @Test void revisionRechecksTheArchivedCancellationBeforeUploadButUnknownRecoveryOnlyQueriesTheNewIdentity() throws Exception {
    var submission = submitted("revision-approval", "", "revision-submission");
    var origin = mapper.createObjectNode().put("soId", "N2611260001").put("oId", 99);
    try (var revisions = mockStatic(OrderRevisionService.class)) {
      revisions.when(() -> OrderRevisionService.executionOrigin(db, "o1", SO)).thenReturn(origin);
      doAnswer(call -> {
        assertFalse(saved().path("upstreamAttempted").asBoolean());
        verify(client, never()).upload(any());
        return null;
      }).when(shipments).verifyCancelledCreditRevision(origin);
      when(client.upload(any())).thenAnswer(call -> {
        verify(shipments).verifyCancelledCreditRevision(origin);
        verify(queue,times(2)).renew(submission);
        assertEquals(SO, ((JsonNode) call.getArgument(0)).get(0).path("so_id").asText());
        throw new ApiException("isolated uncertain write");
      });

      assertEquals("UNKNOWN", transport.push(submission).path("status").asText());
      assertEquals("ACCEPTED", transport.reconcile(submission).path("status").asText());

      revisions.verify(() -> OrderRevisionService.executionOrigin(db, "o1", SO), times(1));
      verify(shipments, times(1)).verifyCancelledCreditRevision(origin);
      verify(client, times(1)).upload(any());
      assertEquals(SO, saved().path("soId").asText());
      assertEquals("o1", saved().path("snapshot").path("id").asText());
      verify(db, never()).receipt(any());
    }
  }

  @Test void restoredOrUnverifiableOldCancellationBlocksRevisionBeforeAnyNewErpWrite() throws Exception {
    var submission = submitted("revision-approval", "", "revision-submission");
    var origin = mapper.createObjectNode().put("soId", "N2611260001").put("oId", 99);
    try (var revisions = mockStatic(OrderRevisionService.class)) {
      revisions.when(() -> OrderRevisionService.executionOrigin(db, "o1", SO)).thenReturn(origin);
      doThrow(new ApiException("原聚水潭单不再是已取消状态，不能推送修订单"))
          .when(shipments).verifyCancelledCreditRevision(origin);

      var failure = assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(submission));

      assertTrue(failure.getMessage().contains("已取消"));
      assertFalse(saved().path("upstreamAttempted").asBoolean());
      assertEquals("FAILED", saved().path("status").asText());
      verify(queue, times(1)).renew(any());
      verify(client, never()).upload(any());
    }
  }

  @Test void aDefinitelyRejectedRevisionRetriesItsReservedExternalIdentityWithoutAnotherShipmentOrCashEntry() throws Exception {
    var first = submitted("revision-approval", "", "revision-submission");
    var origin = mapper.createObjectNode().put("soId", "N2611260001").put("oId", 99);
    try (var revisions = mockStatic(OrderRevisionService.class)) {
      revisions.when(() -> OrderRevisionService.executionOrigin(db, "o1", SO)).thenReturn(origin);
      when(client.upload(any())).thenReturn(upload(false, "0", SO), upload(true, "123", SO));
      assertEquals("FAILED", transport.push(first).path("status").asText());
      var frozen = saved().path("request").deepCopy();
      var retry = new JushuitanCreditPushService.Submission(first.orderId(), first.soId(), first.approvalUuid(),
          first.instanceCode(), first.environment(), first.orderSnapshot(), first.products(), first.input(),
          "revision-retry-attempt", first.policyVersion(), first.trigger(), first.submissionId());

      assertEquals("ACCEPTED", transport.push(retry).path("status").asText());
      assertEquals("ACCEPTED", transport.push(retry).path("status").asText());

      assertEquals(SO, saved().path("soId").asText());
      assertEquals("o1", saved().path("orderId").asText());
      assertEquals(frozen, saved().path("request"));
      assertEquals(0, saved().path("snapshot").path("paid").asInt());
      verify(shipments, times(2)).verifyCancelledCreditRevision(origin);
      verify(client, times(2)).upload(any());
      verify(jdbc, times(1)).update(startsWith("INSERT INTO jst_shipments"), eq("o1"), anyString());
      verify(db, never()).receipt(any());
      verify(db, never()).state(any(JsonNode.class));
    }
  }

  @Test void failureToReadRevisionOriginBlocksInsteadOfAssumingAnOrdinaryOrder() throws Exception {
    var submission = submitted("revision-approval", "", "revision-submission");
    try (var revisions = mockStatic(OrderRevisionService.class)) {
      revisions.when(() -> OrderRevisionService.executionOrigin(db, "o1", SO))
          .thenThrow(new IllegalStateException("isolated revision lookup unavailable"));

      assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(submission));

      assertFalse(saved().path("upstreamAttempted").asBoolean());
      verify(shipments, never()).verifyCancelledCreditRevision(any());
      verify(queue, times(1)).renew(any());
      verify(client, never()).upload(any());
    }
  }

  @Test void oldRevisionUploadCompletionCannotOverwriteAReplacementShipment() throws Exception {
    var replacement = new java.util.concurrent.atomic.AtomicReference<ObjectNode>();
    when(client.upload(any())).thenAnswer(call -> {
      var newer = saved();
      newer.put("soId", "CRM-ffffffffffffffffffffffffffffffff").put("submissionId", "revision-new")
          .put("attemptId", "revision-new-attempt").put("transportVersion", "revision-new-transport");
      ((ObjectNode) newer.path("request")).put("so_id", newer.path("soId").asText());
      persisted = newer.toString(); replacement.set(newer.deepCopy());
      return upload(true, "123", SO);
    });

    transport.push(submitted("old-approval", "", "old-submission"));

    assertEquals(replacement.get(), saved());
    assertFalse(saved().has("oId"));
    assertEquals("SUBMITTING", saved().path("status").asText());
    verify(client, times(1)).upload(any());
  }

  @Test void anArchivedClaimCannotRecreateItsDeletedShipmentBeforeTheLeaseIsChecked() throws Exception {
    var old = submitted("archived-approval", "", "archived-submission");
    when(queue.renew(old)).thenReturn(false);

    assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(old));

    assertNull(persisted, "An archived worker must not resurrect an old ERP identity");
    var order = inOrder(db, queue);
    order.verify(db).state(true);
    order.verify(queue).renew(old);
    verify(db, never()).rows(startsWith("SELECT payload FROM jst_shipments"), eq("o1"));
    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(shipments, never()).validateCreditRequest(any());
    verify(client, never()).query(anyString(), any());
    verify(client, never()).upload(any());
  }

  @Test void anExpiredClaimCannotRewriteAnExistingOriginalOrReplacementShipment() throws Exception {
    var old = submitted("archived-approval", "", "archived-submission");
    when(queue.renew(old)).thenReturn(false);
    for (String so : List.of(SO, "CRM-ffffffffffffffffffffffffffffffff")) {
      persisted = oldFrozenRecord("CANCELLED", false).put("soId", so).toString();
      String before = persisted;

      assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(old));

      assertEquals(before, persisted);
    }
    verify(db, never()).rows(startsWith("SELECT payload FROM jst_shipments"), eq("o1"));
    verify(jdbc, never()).update(anyString(), any(Object[].class));
    verify(shipments, never()).validateCreditRequest(any());
    verify(client, never()).query(anyString(), any());
    verify(client, never()).upload(any());
  }

  @Test void approvalChangesAtTheFinalPersistenceBoundaryAreCheckedUnderTheSameStateLock() throws Exception {
    var submission = submitted("current-approval", "", "current-submission");
    var rejected = new java.util.concurrent.atomic.AtomicBoolean();
    var locks = new java.util.concurrent.atomic.AtomicInteger();
    when(db.state(true)).thenAnswer(call -> {
      if (locks.incrementAndGet() == 2) rejected.set(true);
      return mapper.createObjectNode();
    });
    when(queue.renew(submission)).thenAnswer(call -> !rejected.get());

    assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(submission));

    verify(queue, times(2)).renew(submission);
    assertFalse(saved().path("upstreamAttempted").asBoolean());
    assertFalse(saved().path("busy").asBoolean());
    verify(client, never()).upload(any());
  }

  @Test void losingTheLeaseAfterSlowValidationStillBlocksTheFinalUploadBoundary() throws Exception {
    var submission = submitted("current-approval", "", "current-submission");
    when(queue.renew(submission)).thenReturn(true, false);

    assertThrows(JushuitanCreditPushService.Blocked.class, () -> transport.push(submission));

    verify(queue, times(2)).renew(submission);
    verify(shipments).validateCreditRequest(any());
    assertFalse(saved().path("upstreamAttempted").asBoolean());
    assertFalse(saved().path("busy").asBoolean());
    assertEquals("FAILED", saved().path("status").asText());
    verify(client, never()).upload(any());
  }
}
