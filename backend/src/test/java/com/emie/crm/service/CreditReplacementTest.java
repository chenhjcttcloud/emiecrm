package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CreditReplacementTest {
  static final String ID = "N2612010012";
  private final ObjectMapper mapper = new ObjectMapper();
  private final JushuitanClient client = mock(JushuitanClient.class);
  final ObjectNode state = mapper.createObjectNode().put("revision", 8);
  final ObjectNode shipment = mapper.createObjectNode().put("orderId", ID).put("soId", ID)
      .put("oId", 15).put("submissionId", "submit-id").put("environment", "sandbox").put("approvalUuid", "orig")
      .put("editVersion", "v1").put("creditFulfillment", true).put("accountingMode", "ON_ACCOUNT_TENDER")
      .put("externalReadVerified", true).put("nativeStatus", "Cancelled").put("status", "CANCELLED");
  final ObjectNode approval = mapper.createObjectNode().put("orderId", ID).put("uuid", "orig")
      .put("instanceCode", "approved-sale").put("status", "APPROVED");
  ObjectNode order, proposed, old;

  @BeforeEach void setup() {
    order = state.putArray("orders").addObject().put("id", ID).put("type", "销售订单").put("status", "已批准")
        .put("customerId", "c").put("customer", "测试客户").put("owner", "签单人").put("note","原备注")
        .put("total", 322).put("paid", 0).put("freight", 0);
    order.putObject("approvalDraft").put("creditFulfillment",true).put("shopId","20").put("warehouseId","10")
        .put("recipientName","测试收货人").put("recipientPhone","13800000000").put("recipientAddress","广东省深圳市南山区测试地址1号");
    order.putArray("items").addObject().put("product", "adult").put("qty", "2").put("price", "161");
    var products = state.putArray("products");
    for (String id : List.of("adult", "child"))
      products.addObject().put("id", id).put("name", id).put("enabled", true).put("source", "jushuitan")
          .put("jstEnvironment", "sandbox").put("jstSku", "SKU-" + id);
    var request = JushuitanOrderMapper.buildCredit(mapper, order, products, JushuitanCreditPushPolicy.input(order, products), ID, true);
    request.put("remark","已核对的发货备注").put("receiver_address","广东省深圳市南山区已修改地址2号");
    shipment.set("request", request);
    shipment.set("snapshot", order.deepCopy().put("status", "审批中"));
    shipment.putArray("shipments");
    shipment.putObject("externalApproval").put("id","stale-edit").put("approvalMode","ORDER_EDIT")
        .put("status","APPROVED").put("applicationStatus","STALE");
    var observation = shipment.putObject("lastExternalObservation");
    observation.putArray("outbounds");
    old = request.deepCopy().put("status","Cancelled").put("o_id",15);
    old.withArray("items").addObject().put("item_status","Replaced").put("sku_id","SKU-adult")
        .put("qty",0).put("amount",0).put("price",161);
    observation.putArray("orders").add(old);
    var edit = mapper.createObjectNode().put("freight",0);
    edit.putArray("items").addObject().put("product","child").put("qty",2).put("price",161);
    proposed = ApprovedOrderEdit.propose(mapper, order, products, edit, "sandbox");
  }

  private ObjectNode draft() {
    return CreditReplacement.draft(mapper, state, shipment, order, proposed, approval, "submitter", "换款", true);
  }

  private ObjectNode start() {
    var amendment = draft();
    shipment.set("amendment", amendment);
    CreditReplacement.ready(amendment);
    return amendment.put("status","SUBMITTING");
  }

  private ObjectNode actual(ObjectNode amendment) {
    var request = amendment.path("request");
    return request.<ObjectNode>deepCopy().put("status", "WaitConfirm").put("o_id", 99)
        .put("paid_amount",request.path("pay_amount").decimalValue());
  }

  @Test void cancelledOrderPreservesContractAndRepushesOnceWithVerifiedNewBinding() throws Exception {
    var amendment = start();
    assertEquals(ID + "-R1", amendment.path("newSoId").asText());
    assertTrue(amendment.path("manualCancellation").asBoolean());
    assertEquals("SKU-child", amendment.at("/request/items/0/sku_id").asText());
    assertEquals(ID + "-R1-1", amendment.at("/request/items/0/outer_oi_id").asText());
    assertEquals(ID + "-R1-PAY", amendment.at("/request/pay/outer_pay_id").asText());
    assertEquals("账期挂账（非实收）", amendment.at("/request/pay/payment").asText());
    assertEquals(322, amendment.at("/request/pay/amount").asInt());
    assertEquals(old.path("remark"),amendment.at("/request/remark"));
    assertEquals(old.path("receiver_address"),amendment.at("/request/receiver_address"));

    var response = mapper.createObjectNode().put("code",0);
    response.putObject("data").putArray("datas").addObject().put("so_id",ID+"-R1").put("o_id",99).put("issuccess",true);
    when(client.upload(any())).thenReturn(response);
    CreditReplacement.upload(client, mapper, amendment);
    assertEquals("UNKNOWN",amendment.path("status").asText());
    assertFalse(shipment.has("effectiveOrder"));
    assertThrows(ApiException.class, () -> CreditReplacement.upload(client,mapper,amendment));
    assertFalse(CreditReplacement.reconcile(mapper, shipment, mapper.createArrayNode()));
    var rows = mapper.createArrayNode().add(actual(amendment));
    assertTrue(CreditReplacement.reconcile(mapper, shipment, rows));
    assertFalse(CreditReplacement.reconcile(mapper, shipment, rows));
    verify(client,times(1)).upload(any());
    assertEquals("COMPLETE",amendment.path("status").asText());
    assertEquals(ID,order.path("id").asText());
    assertEquals(ID+"-R1",shipment.path("soId").asText());
    assertEquals(99,shipment.path("oId").asLong());
    assertEquals(0,shipment.at("/effectiveOrder/paid").asInt(-1));
    assertEquals("adult",shipment.at("/snapshot/items/0/product").asText());
    assertEquals("adult",order.at("/items/0/product").asText());
    assertEquals("child",shipment.at("/effectiveOrder/items/0/product").asText());
    assertEquals("stale-edit",shipment.at("/externalApprovalHistory/0/id").asText());
    assertEquals("JUSHUITAN_CONFIRMED",shipment.at("/executionApproval/source").asText());
    assertEquals("submitter",shipment.at("/executionApproval/confirmedBy").asText());
    assertTrue(ApprovedCreditExecution.trusted(mapper.readTree(mapper.writeValueAsBytes(shipment)), order));
    assertFalse(ApprovedCreditExecution.trusted(shipment.deepCopy().put("oId", 100),order));
  }

  @Test void activeOrderNeedsCancellationAndBothKindsOfOutboundEvidence() {
    shipment.put("status","ACCEPTED").put("nativeStatus","WaitConfirm");
    old.put("status","WaitConfirm");
    var amendment = draft();
    assertFalse(amendment.path("manualCancellation").asBoolean());
    assertThrows(ApiException.class, () -> CreditReplacement.upload(client,mapper,amendment));
    shipment.withArray("externalTimeline").addObject().putObject("observation").putArray("outbounds").addObject().put("io_id",1);
    assertThrows(ApiException.class, this::draft);
    shipment.remove("externalTimeline");
    ((ObjectNode)shipment.path("lastExternalObservation")).withArray("outbounds").addObject().put("io_id",2);
    assertThrows(ApiException.class, this::draft);
    verifyNoInteractions(client);
  }

  @Test void duplicateOrInconclusiveLookupBlocksBeforeCancellationAndBeforeUpload() {
    var amendment = draft();
    var ok = mapper.createObjectNode().put("code",0);
    ok.putObject("data").put("has_next",false).putArray("orders");
    var duplicate = ok.deepCopy();
    ((ObjectNode)duplicate.path("data")).withArray("orders").add(actual(amendment));
    when(client.query(anyString(),any())).thenReturn(ok,duplicate);
    assertThrows(ApiException.class, () -> CreditReplacement.requireUnused(client,mapper,amendment));
    verify(client,times(2)).query(eq("/open/orders/single/query"),any());
    verify(client,never()).upload(any());
    ((ObjectNode)ok.path("data")).remove("has_next");
    when(client.query(anyString(),any())).thenReturn(ok);
    assertThrows(ApiException.class, () -> CreditReplacement.requireUnused(client,mapper,amendment));
  }

  @Test void mismatchedReadbackAndLostResponseNeverCauseAnotherUploadOrPrematureReceivable() {
    proposed.put("total",350);
    ((ObjectNode)proposed.at("/items/0")).put("price",175);
    var amendment = start();
    when(client.upload(any())).thenThrow(new ApiException("timeout"));
    CreditReplacement.upload(client,mapper,amendment);
    assertEquals("UNKNOWN",amendment.path("status").asText());
    assertThrows(ApiException.class, () -> CreditReplacement.upload(client,mapper,amendment));
    var correct = actual(amendment);
    var wrong = correct.deepCopy();
    ((ObjectNode)wrong.at("/items/0")).put("sku_id","SKU-adult");
    for (var bad : List.of(wrong, correct.deepCopy().put("o_id",15), correct.deepCopy().put("so_id",ID),
        correct.deepCopy().put("shop_id",99),correct.deepCopy().put("wms_co_id",99),
        correct.deepCopy().put("status","Cancelled"),correct.deepCopy().put("paid_amount",0))) {
      assertFalse(CreditReplacement.reconcile(mapper,shipment,mapper.createArrayNode().add(bad)));
      assertEquals(ID,shipment.path("soId").asText());
      assertFalse(shipment.has("effectiveOrder"));
    }
    assertTrue(CreditReplacement.reconcile(mapper,shipment,mapper.createArrayNode().add(correct)));
    assertEquals(350, ApprovedCreditExecution.effective(shipment, order).path("total").asInt());
    assertEquals(0,order.path("paid").asInt(-1));
    verify(client,times(1)).upload(any());
  }

  @Test void commitRetainsTaskHistoryAndOriginalSnapshotForBackupProtection() {
    var jdbc = mock(JdbcTemplate.class);
    var db = spy(new CrmRepository(jdbc,mapper));
    var task = shipment.deepCopy().put("status","ACCEPTED").put("attempted",true);
    task.putObject("input").put("shopId",20);
    task.set("orderSnapshot",shipment.path("snapshot"));
    doReturn(List.of(Map.of("payload",task.toString()))).when(db).rows(startsWith("SELECT payload FROM jst_credit_pushes"),eq(ID));
    doReturn(List.of(Map.of("payload",approval.toString()))).when(db).rows(startsWith("SELECT payload FROM feishu_order_approvals"),eq(ID));
    doNothing().when(db).state(any(ObjectNode.class));
    when(jdbc.update(startsWith("UPDATE jst_credit_pushes"),anyString(),eq(ID))).thenReturn(1);
    CreditReplacement.requireTask(db, shipment);
    assertThrows(ApiException.class, () -> CreditReplacement.requireTask(db,shipment.deepCopy().put("oId",18)));
    var amendment = start();
    assertTrue(CreditReplacement.reconcile(mapper,shipment,mapper.createArrayNode().add(actual(amendment))));
    CreditReplacement.commitTask(db,state,shipment);
    assertEquals(9,state.path("revision").asInt());
    verify(jdbc).update(startsWith("UPDATE jst_credit_pushes"),argThat((String value) -> {
      var updated = db.parse(value);
      return updated.path("soId").asText().equals(ID+"-R1") && updated.path("oId").asInt()==99
          && updated.at("/replacementHistory/0/soId").asText().equals(ID)
          && "adult".equals(updated.at("/orderSnapshot/items/0/product").asText());
    }),eq(ID));
    verify(db).state(state);
  }
}
