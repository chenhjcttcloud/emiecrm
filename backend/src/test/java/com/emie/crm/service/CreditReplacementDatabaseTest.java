package com.emie.crm.service;

import static com.emie.crm.service.CreditReplacementTest.ID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

/** Same disposable MySQL fixture as the approval tests. All ERP and Feishu operations are local mocks. */
@EnabledIfEnvironmentVariable(named = "CRM_EXTERNAL_APPROVAL_DB_TEST", matches = "1")
class CreditReplacementDatabaseTest {
  private final ExternalCreditChangeApplicationDatabaseTest f = new ExternalCreditChangeApplicationDatabaseTest();
  private final CreditReplacementTest sale = new CreditReplacementTest();
  private final Actor creator = new Actor("author", "销售", Set.of("business.read", "business.write"));
  private final Actor admin = new Actor("admin", "管理员", creator.permissions());
  private final Actor approver = new Actor("supervisor", "主管", Set.of("business.read","business.write","order.approve"));
  private OrderEditConfirmationService edits;
  private final Map<String, ObjectNode> erp = new HashMap<>();
  private boolean timeout, archivedOutbound, showNew = true;

  @BeforeEach void setup() throws Exception {
    f.setup();
    sale.setup();
    erp.put(ID,sale.old);
    var db = f.db;
    var jdbc = f.jdbc;
    var snapshot = sale.shipment.path("snapshot");
    sale.approval.set("orderSnapshot",snapshot.deepCopy());
    var stale = (ObjectNode) sale.shipment.path("externalApproval");
    stale.put("formVerified",true).put("requestedBy","author").put("reason","客户换儿童款");
    stale.set("originalApprovalSnapshot",sale.approval.deepCopy());
    stale.set("beforeOrder",sale.order.deepCopy());
    stale.set("effectiveOrder",sale.proposed.deepCopy());
    var task = JushuitanCreditPushPolicy.intentForSubmission(sale.approval,snapshot,sale.state.path("products"),"sandbox");
    task.put("status","ACCEPTED").put("attempted",true).put("submissionId","submit-id").put("oId",15)
        .put("accountingMode",JushuitanCreditPushPolicy.ACCOUNTING_MODE);
    jdbc.update("UPDATE state SET payload=? WHERE id=1",db.encode(sale.state));
    jdbc.update("UPDATE jst_shipments SET order_id=?, payload=? WHERE order_id='o1'",ID,db.encode(sale.shipment));
    jdbc.update("UPDATE feishu_order_approvals SET order_id=?,instance_code='approved-sale',payload=? WHERE order_id='o1'",ID,db.encode(sale.approval));
    jdbc.update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES(?,?)",ID,db.encode(task));
    jdbc.update("""
        INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed)
        VALUES('author','ORDINARY','test-replacement','2026-12-01',12,?,?,TRUE)
        """,ID,ID);
    var business = new BusinessService(db,mock(AssetService.class));
    var editor = new OrderEditorService(db,business,mock(FeishuSalesApprovalService.class),f.service,f.manager);
    edits = new OrderEditConfirmationService(db,editor,mock(FeishuOrderNotesApprovalService.class),
        f.service,f.mapper,f.manager,"sandbox");
    ReflectionTestUtils.setField(f.service,"creditMode",JushuitanCreditPushPolicy.ACCOUNTING_MODE);
    when(f.client.configured()).thenReturn(true);
    when(f.client.cancellationEnabled()).thenReturn(true);
    when(f.client.uploadsEnabled()).thenReturn(true);
    when(f.client.query(anyString(),any())).thenAnswer(invocation ->
        query(invocation.getArgument(0),f.mapper.valueToTree(invocation.getArgument(1))));
    when(f.client.mutate(anyString(),eq("/open/jushuitan/orderbyoid/cancel"),any())).thenAnswer(invocation -> {
      int oid = invocation.<JsonNode>getArgument(2).at("/o_ids/0").asInt();
      assertEquals(shipment().path("oId").asInt(),oid);
      var active = erp.get(shipment().path("soId").asText());
      assertEquals("WaitConfirm",active.path("status").asText());
      active.put("status","Cancelled");
      return db.object().put("code",0);
    });
    when(f.client.upload(any())).thenAnswer(invocation -> {
      assertTrue(erp.values().stream().allMatch(row -> "Cancelled".equals(row.path("status").asText())));
      assertEquals("SUBMITTING",shipment().at("/amendment/status").asText());
      ObjectNode uploaded = invocation.<JsonNode>getArgument(0).path(0).deepCopy();
      String next = ID+"-R"+erp.size();
      int oid = 98+erp.size();
      assertEquals(next,uploaded.path("so_id").asText());
      assertEquals("账期挂账（非实收）",uploaded.at("/pay/payment").asText());
      assertNull(erp.putIfAbsent(next,uploaded.put("o_id",oid).put("status","WaitConfirm")
          .put("paid_amount",uploaded.path("pay_amount").decimalValue())));
      if (timeout) throw new ApiException("连接超时");
      var reply = db.object().put("code",0);
      reply.putArray("datas").addObject().put("so_id",next).put("o_id",oid).put("issuccess",true);
      return reply;
    });
  }

  private ObjectNode query(String path, JsonNode request) {
    var result = f.db.object().put("code",0);
    var data = result.putObject("data").put("has_next",false);
    switch (path) {
      case "/open/wms/partner/query" -> data.putArray("datas").addObject().put("wms_co_id",10).put("name","测试仓");
      case "/open/shops/query" -> data.putArray("datas").addObject().put("shop_id",20).put("shop_site","线下店铺");
      case "/open/sku/query" -> data.putArray("datas").addObject().put("sku_id","SKU-child").put("enabled",1).put("i_id","i-child").put("name","儿童款");
      case "/open/inventory/query" -> data.putArray("inventorys").addObject().put("sku_id","SKU-child").put("wms_co_id",10).put("qty",50);
      case "/open/orders/single/query" -> {
        var orders = data.putArray("orders");
        if (request.path("archive").asBoolean()) return result;
        String so = request.at("/so_ids/0").asText();
        if (erp.containsKey(so) && (ID.equals(so) || showNew)) orders.add(erp.get(so).deepCopy());
      }
      case "/open/orders/out/simple/query" -> {
        var outs = data.putArray("datas");
        if (archivedOutbound && request.path("archive").asBoolean()) outs.addObject().put("io_id",123).put("o_id",15);
      }
      default -> fail("unexpected query " + path);
    }
    return result;
  }

  private JsonNode shipment() {
    return f.db.parse(f.jdbc.queryForObject("SELECT payload FROM jst_shipments WHERE order_id=?",String.class,ID));
  }

  private ObjectNode confirmation(int price) { return confirmation(price,creator); }

  private ObjectNode confirmation(int price, Actor operator) {
    var view = edits.get(ID,operator);
    assertTrue(view.path("canConfirm").asBoolean(),view.toString());
    var input = OrderEditorService.project(view,List.of("baseOrderEtag","version"))
        .put("intent","CONFIRM").put("confirmed",true).put("requestId","confirm-credit-change-001")
        .put("reason","客户换儿童款").put("freight",0);
    input.putArray("items").addObject().put("product","child").put("qty",2).put("price",price);
    return input;
  }

  private void checkCompleted(int total, Actor operator) {
    String authority=operator.equals(creator)?"ORDER_CREATOR":"ADMIN";
    var current = f.db.state(false);
    var order = current.at("/orders/0");
    var record = shipment();
    var task = f.db.parse(f.jdbc.queryForObject("SELECT payload FROM jst_credit_pushes WHERE order_id=?",String.class,ID));
    assertEquals(9,current.path("revision").asInt());
    assertEquals(1,current.path("orders").size());
    assertEquals(ID,OrderNumbers.display(order));
    assertEquals("已批准",order.path("status").asText());
    assertEquals(322,order.path("total").asInt());
    assertEquals(0,order.path("paid").asInt(-1));
    assertEquals(total,BusinessService.receiptExecutionView(f.db,order).path("total").asInt());
    assertTrue(ApprovedCreditExecution.trusted(record,order));
    assertEquals(ID+"-R1",record.path("soId").asText());
    assertEquals(99,record.path("oId").asLong());
    assertEquals("child",record.at("/effectiveOrder/items/0/product").asText());
    assertEquals("COMPLETE",record.at("/amendment/status").asText());
    assertEquals(record.path("soId"),task.path("soId"));
    assertEquals(record.path("oId"),task.path("oId"));
    assertEquals(ID,task.at("/replacementHistory/0/soId").asText());
    assertEquals(1,f.jdbc.queryForObject("SELECT COUNT(*) FROM order_edit_confirmations WHERE status='CONFIRMED'",Integer.class));
    var ledger=f.db.parse(f.jdbc.queryForObject("SELECT payload FROM order_edit_confirmations WHERE actor_name=? AND status='CONFIRMED'",String.class,operator.name()));
    assertEquals("author",ledger.path("submitterAccount").asText());
    assertEquals(operator.role(),ledger.path("operatorRole").asText());
    assertEquals(authority,ledger.path("confirmedAs").asText());
    assertEquals(record.at("/amendment/id"),ledger.path("amendmentId"));
    assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
    assertEquals(sale.approval,f.db.parse(f.jdbc.queryForObject("SELECT payload FROM feishu_order_approvals",String.class)));
    assertEquals(0,f.jdbc.queryForObject("SELECT COUNT(*) FROM feishu_order_notes_approvals",Integer.class));
    verify(f.client,times(1)).upload(any());
    var logs = f.db.documents("audit",true,500);
    assertTrue(logs.stream().anyMatch(log -> operator.name().equals(log.path("user").asText())
        && authority.equals(log.at("/details/confirmedAs").asText()) && "author".equals(log.at("/details/submitterAccount").asText())
        && "EXECUTING".equals(log.at("/details/stage").asText()) && "客户换儿童款".equals(log.at("/details/reason").asText())));
    var completed = logs.stream().map(log -> log.path("details"))
        .filter(detail -> "COMPLETE".equals(detail.path("operationStatus").asText())).toList();
    assertEquals(1,completed.size());
    var event = completed.getFirst();
    assertEquals(operator.name(),event.path("operator").asText());
    assertEquals(operator.name(),event.path("requestedBy").asText());
    assertEquals("author",event.path("submitterAccount").asText());
    assertEquals(authority,event.path("confirmedAs").asText());
    assertEquals(ID,event.path("oldSoId").asText());
    assertEquals(ID+"-R1",event.path("newSoId").asText());
    assertEquals("adult",event.at("/before/items/0/product").asText());
    assertEquals("child",event.at("/after/items/0/product").asText());
    assertFalse(logs.toString().contains("receiver_mobile"));
    assertFalse(logs.toString().contains("13800000000"));
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void staleCancelledEditRequiresConfirmationAndUsesOnlyOneNewExecution(boolean byAdmin) {
    var operator=byAdmin?admin:creator;
    var view = edits.get(ID,operator);
    assertEquals("child",view.at("/proposedOrder/items/0/product").asText());
    assertTrue(view.path("cancelled").asBoolean());
    var input = confirmation(161,operator);
    assertThrows(ApiException.class, () -> edits.submit(ID,input.deepCopy().put("confirmed",false),operator));
    assertEquals(403,assertThrows(ApiException.class, () -> edits.submit(ID,input,approver)).status());
    var first = edits.submit(ID,input,operator);
    assertEquals("CONFIRMED",first.path("status").asText(),first.toString());
    assertEquals(first,edits.submit(ID,input,operator));
    assertThrows(ApiException.class,() -> edits.submit(ID,input,byAdmin?creator:admin));
    assertEquals("STALE",shipment().at("/externalApprovalHistory/0/applicationStatus").asText());
    verify(f.client,never()).mutate(anyString(),anyString(),any());
    checkCompleted(322,operator);
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void editableActiveOrderCancelsOldExecutionThenUpdatesOnlyReceivable(boolean byAdmin) {
    var operator=byAdmin?admin:creator;
    sale.old.put("status","WaitConfirm");
    sale.shipment.remove("externalApproval");
    sale.shipment.put("status","ACCEPTED").put("nativeStatus","WaitConfirm");
    f.jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id=?",f.db.encode(sale.shipment),ID);
    var result = edits.submit(ID,confirmation(180,operator),operator);
    assertEquals("CONFIRMED",result.path("status").asText(),result.toString());
    verify(f.client,times(1)).mutate(anyString(),anyString(),any());
    checkCompleted(360,operator);
  }

  @Test void unapprovedSaleOrArchivedOutboundNeverAllowsDispatch() {
    var input = confirmation(161);
    var pending = sale.approval.deepCopy().put("status","PENDING");
    f.jdbc.update("UPDATE feishu_order_approvals SET status='PENDING',payload=?",f.db.encode(pending));
    assertThrows(ApiException.class, () -> edits.submit(ID,input,creator));
    f.jdbc.update("UPDATE feishu_order_approvals SET status='APPROVED',payload=?",f.db.encode(sale.approval));
    archivedOutbound = true;
    assertThrows(ApiException.class, () -> edits.submit(ID,input,creator));
    verify(f.client,never()).upload(any());
    verify(f.client,never()).mutate(anyString(),anyString(),any());
    assertFalse(shipment().has("amendment"));
  }

  @ParameterizedTest @ValueSource(booleans={true,false})
  void timedOutUploadOnlyReconcilesThePersistedNumber(boolean byAdmin) {
    var operator=byAdmin?admin:creator;
    var resumer=byAdmin?creator:admin;
    timeout = true;
    showNew = false;
    var input = confirmation(180,operator);
    assertEquals("PENDING",edits.submit(ID,input,operator).path("status").asText());
    assertEquals("UNKNOWN",shipment().at("/amendment/status").asText());
    assertEquals("PENDING",edits.submit(ID,input,operator).path("status").asText());
    assertThrows(ApiException.class, () -> BusinessService.receiptExecutionView(f.db,sale.order));
    var resume = f.db.object().put("amendmentId",shipment().at("/amendment/id").asText());
    assertThrows(ApiException.class, () -> f.service.continueAmendment(ID,resume,approver));
    assertThrows(ApiException.class, () -> f.service.continueAmendment(ID,resume.deepCopy().put("amendmentId","older"),resumer));
    f.service.continueAmendment(ID,resume,resumer);
    assertEquals(ID,shipment().path("soId").asText());
    assertEquals(8,f.db.state(false).path("revision").asInt());
    showNew = true;
    f.service.sync(ID);
    f.service.sync(ID);
    checkCompleted(360,operator);
  }

  @Test void changedProductBindingOrSentOldOrderCannotUseThePreview() {
    var input=confirmation(161);
    var changed=sale.state.deepCopy();
    ((ObjectNode)changed.at("/products/1")).put("jstSku","different-code");
    f.jdbc.update("UPDATE state SET payload=? WHERE id=1",f.db.encode(changed));
    assertEquals(409,assertThrows(ApiException.class,()->edits.submit(ID,input,creator)).status());
    f.jdbc.update("UPDATE state SET payload=? WHERE id=1",f.db.encode(sale.state));
    sale.old.put("send_date","2026-12-01 13:01:00");
    assertThrows(ApiException.class,()->edits.submit(ID,input,creator));
    assertFalse(shipment().has("amendment"));
    verify(f.client,never()).upload(any());
    verify(f.client,never()).mutate(any(),any(),any());
  }

  @Test void anotherEditStartsFromCurrentExecutionAndDoesNotRenumberTheSale() {
    var first = confirmation(161);
    var done = edits.submit(ID,first,creator);
    assertEquals("CONFIRMED",done.path("status").asText());
    var next = confirmation(170).put("requestId","confirm-credit-change-002");
    var updated = edits.submit(ID,next,creator);
    assertEquals("CONFIRMED",updated.path("status").asText(),updated.toString());
    assertEquals(done,edits.submit(ID,first,creator));
    var record = shipment();
    assertEquals(ID+"-R2",record.path("soId").asText());
    assertEquals("child",record.at("/amendment/before/items/0/product").asText());
    assertEquals(2,record.path("amendments").size());
    assertEquals(2,record.path("externalChanges").size());
    assertEquals(1,erp.values().stream().filter(row -> "WaitConfirm".equals(row.path("status").asText())).count());
    var state = f.db.state(false);
    assertEquals(10,state.path("revision").asInt());
    assertEquals(ID,OrderNumbers.display(state.at("/orders/0")));
    assertEquals(340,BusinessService.receiptExecutionView(f.db,state.at("/orders/0")).path("total").asInt());
    verify(f.client,times(1)).mutate(anyString(),anyString(),any());
    verify(f.client,times(2)).upload(any());
  }
}
