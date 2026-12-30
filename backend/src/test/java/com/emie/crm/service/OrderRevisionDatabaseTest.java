package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** All mutations are confined to an explicitly named, disposable MySQL database. */
@EnabledIfEnvironmentVariable(named="CRM_ORDER_REVISION_DB_TEST", matches="1")
@Timeout(45)
class OrderRevisionDatabaseTest {
  private static final String DATABASE = "emiecrm_order_revision_test";
  private static final String ID = "N2612110014";
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor writer = new Actor("sales", "销售", Set.of("business.read", "business.write", "data.backup"));
  private JdbcTemplate jdbc;
  private CrmRepository db;
  private DataSourceTransactionManager manager;
  private BusinessService business;
  private JushuitanService jst;
  private OrderRevisionService revisions;

  @BeforeEach void fixture() throws Exception {
    var source = new DriverManagerDataSource("jdbc:mysql://emiecrm-revision-fixture:3306/" + DATABASE
        + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000", "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals(DATABASE, jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : jdbc.queryForList("SHOW TABLES", String.class)) {
      assertTrue(table.matches("[a-z][a-z0-9_]*")); jdbc.update("DELETE FROM `" + table + "`");
    }
    manager = new DataSourceTransactionManager(source); db = new CrmRepository(jdbc, mapper);
    var state = FeishuApprovalFixtures.state();
    state.withArray("customers").addObject().put("id", "c2").put("name", "修订客户").put("balance", 0);
    var order = FeishuApprovalFixtures.order().put("id", ID).put("status", "草稿");
    order.putObject("approvalDraft").put("creditFulfillment", true).put("shopId", "1")
        .put("warehouseId", "5").put("warehouseName", "隔离仓库").put("recipientName", "收件人")
        .put("recipientPhone", "13800000000").put("recipientProvince", "广东省").put("recipientCity", "深圳市")
        .put("recipientDistrict", "南山区").put("recipientAddress", "隔离测试地址1号");
    state.withArray("orders").add(order);
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,?)", db.encode(state));
    jdbc.update("INSERT INTO roles(name,description,permissions) VALUES('销售','','[\"business.read\",\"business.write\"]')");
    jdbc.update("INSERT INTO users(name,salt,password,role) VALUES('sales','fixture','fixture','销售')");
    jdbc.update("INSERT INTO user_profiles(name,display_name,status) VALUES('sales','销售员','启用')");
    jdbc.update("INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed) VALUES('sales','ORDINARY','fixture','2026-12-11',14,?,?,TRUE)",ID,ID);
    var task = db.object().put("orderId", ID).put("soId", ID).put("oId", 573066).put("status", "ACCEPTED")
        .put("environment", "production").put("attempted", true).put("submissionId", "old-submission");
    task.set("orderSnapshot", order.deepCopy());
    var shipment = db.object().put("orderId", ID).put("soId", ID).put("oId", 573066)
        .put("environment", "production").put("status", "CANCELLED").put("nativeStatus", "Cancelled")
        .put("creditFulfillment", true).put("editVersion", "old-edit").put("upstreamAttempted", true);
    shipment.set("snapshot", order.deepCopy()); shipment.putObject("request").put("shop_id", 1).put("so_id", ID);
    shipment.putArray("shipments"); shipment.putObject("lastExternalObservation").putArray("outbounds");
    var approval = db.object().put("orderId", ID).put("status", "REJECTED").put("uuid", "old-approval")
        .put("instanceCode", "old-instance").put("openId", "ou_sales").put("creditPushPolicyVersion", 2);
    approval.set("orderSnapshot", order.deepCopy()); approval.set("creditPush", task.deepCopy());
    approval.putArray("form").addObject().put("private", "must-not-leak");
    jdbc.update("INSERT INTO feishu_order_approvals(order_id,status,instance_code,payload) VALUES(?,'REJECTED','old-instance',?)", ID, db.encode(approval));
    jdbc.update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES(?,?)", ID, db.encode(task));
    jdbc.update("INSERT INTO jst_shipments(order_id,payload) VALUES(?,?)", ID, db.encode(shipment));
    var assets = mock(AssetService.class);
    when(assets.backup(any())).thenReturn(Map.of()); when(assets.backup(any(), any(), any(), any())).thenReturn(Map.of());
    business = new BusinessService(db, assets); jst = mock(JushuitanService.class);
    revisions = new OrderRevisionService(db, business, jst, manager);
  }

  private ObjectNode request() { return db.object().put("revision", db.state(false).path("revision").asLong()); }
  private ObjectNode stateOrder() { return (ObjectNode) db.state(false).path("orders").get(0); }
  private ObjectNode document(String table) { return (ObjectNode) db.parse(jdbc.queryForObject("SELECT payload FROM " + table + " WHERE order_id=?", String.class, ID)); }
  private void update(String table, ObjectNode payload) {
    jdbc.update("UPDATE " + table + " SET payload=? WHERE order_id=?", db.encode(payload), ID);
  }
  private void saveOrder(ObjectNode order) { var state = (ObjectNode) db.state(false); state.withArray("orders").set(0, order); db.state(state); }
  private JsonNode archive() { return db.parse(jdbc.queryForObject("SELECT payload FROM order_revisions", String.class)); }
  private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }

  private void approvedCancellation() {
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('test-app','ou_sales','sales')");
    jst = spy(new JushuitanService(db, mock(JushuitanClient.class), mapper, manager, "production"));
    org.springframework.test.util.ReflectionTestUtils.setField(jst,"feishuAppId","test-app");
    doNothing().when(jst).verifyCancelledCreditRevision(any());
    revisions = new OrderRevisionService(db, business, jst, manager);
    saveOrder(stateOrder().put("status", "已批准").put("owner","另一个签单人"));
    update("feishu_order_approvals", document("feishu_order_approvals").put("status", "APPROVED"));
    jdbc.update("UPDATE feishu_order_approvals SET status='APPROVED' WHERE order_id=?", ID);
    update("jst_credit_pushes", document("jst_credit_pushes").put("approvalUuid", "old-approval"));
    update("jst_shipments", document("jst_shipments").put("externalReadVerified", true).put("submissionId","old-submission"));
  }

  private java.util.List<JsonNode> auditDetails(String type) {
    return mapper.valueToTree(business.orderHistory(ID, writer)).path("entries").findValues("details")
        .stream().filter(detail -> type.equals(detail.path("type").asText())).toList();
  }

  private Actor cancellationOperator(boolean admin) {
    var actor = new Actor(admin ? "manager" : "signer", admin ? "管理员" : "销售", Set.of("business.read", "business.write"));
    if (admin) jdbc.update("INSERT INTO roles(name,description,permissions) VALUES('管理员','',?)", db.encode(actor.permissions()));
    jdbc.update("INSERT INTO users(name,salt,password,role) VALUES(?,'fixture','fixture',?)", actor.name(), actor.role());
    jdbc.update("INSERT INTO user_profiles(name,display_name,status) VALUES(?,?,'启用')", actor.name(), admin ? "管理员甲" : "另一个签单人");
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('test-app',?,?)", "ou_" + actor.name(), actor.name());
    return actor;
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void submitterOrAdministratorCanVoidVerifiedDuplicateWithoutErasingApprovalOrShipment(boolean admin) {
    approvedCancellation();
    var operator = admin ? cancellationOperator(true) : writer;
    var signer = cancellationOperator(false);
    var input = request().put("reason", "重复开单");
    var original = document("feishu_order_approvals");
    var shipment = document("jst_shipments");
    assertThrows(ApiException.class, () -> revisions.cancelApproved(ID, input, new Actor("other", "管理员", writer.permissions())));
    assertEquals(403, assertThrows(ApiException.class, () -> revisions.cancelApproved(ID, input, signer)).status());
    assertThrows(ApiException.class, () -> revisions.cancelApproved(ID, request(), operator));
    assertEquals("已取消", revisions.cancelApproved(ID, input, operator).path("status").asText());
    assertEquals("已取消", stateOrder().path("status").asText());
    assertFalse(DashboardService.reportableSale(stateOrder()));
    assertFalse(CreditFulfillmentView.exception(stateOrder(), shipment, original));
    assertEquals(original, document("feishu_order_approvals"));
    assertEquals(shipment, document("jst_shipments"));
    assertThrows(ApiException.class, () -> revisions.cancelApproved(ID, input, operator));
    verify(jst).verifyCancelledCreditRevision(shipment);
    var entries = auditDetails("ORDER_CANCELED");
    assertEquals(1,entries.size());
    var audit = entries.getFirst();
    assertEquals(admin ? "ADMIN" : "ORDER_CREATOR",audit.path("confirmedAs").asText());
    assertEquals(operator.name(),audit.path("requestedBy").asText());
    assertEquals(operator.role(),audit.path("requestRole").asText());
    assertEquals(writer.name(),audit.path("submitterAccount").asText());
    assertEquals(writer.name(),OrderSubmitter.load(db,List.of(ID)).get(ID).account());
    assertEquals("销售员",audit.path("submitterName").asText());
    assertEquals("重复开单",audit.path("reason").asText());
    assertEquals("已批准",audit.at("/changes/0/before").asText());
    assertEquals("已取消",audit.at("/changes/0/after").asText());
    assertFalse(audit.toString().contains("13800000000"));
    assertFalse(audit.toString().contains("隔离测试地址"));
  }

  @ParameterizedTest @ValueSource(strings={"paid","shipped","outbounds","stale","pending","changed","bindingChanged","missingCreator","adminUnbound","adminMissingCreator","adminPaid"})
  void unsafeApprovedCancellationLeavesOrderUntouched(String scenario) {
    approvedCancellation();
    var operator = scenario.startsWith("admin") ? cancellationOperator(true) : writer;
    var input = request().put("reason", "重复开单");
    var shipment = document("jst_shipments");
    switch (scenario) {
      case "missingCreator", "adminMissingCreator" -> jdbc.update("DELETE FROM order_number_reservations");
      case "adminUnbound" -> jdbc.update("DELETE FROM feishu_identities WHERE user_name='manager'");
      case "bindingChanged" -> doAnswer(call -> {
        jdbc.update("DELETE FROM feishu_identities WHERE user_name='sales'"); return null;
      }).when(jst).verifyCancelledCreditRevision(any());
      case "paid", "adminPaid" -> saveOrder(stateOrder().put("paid", 1));
      case "shipped" -> update("jst_shipments", shipment.put("status","SHIPPED"));
      case "outbounds" -> {
        shipment.withObject("lastExternalObservation").withArray("outbounds").addObject();
        update("jst_shipments", shipment);
      }
      case "stale" -> input.put("revision",-1);
      case "pending" -> update("feishu_order_approvals", document("feishu_order_approvals").put("status","PENDING"));
      case "changed" -> doAnswer(call -> {
        update("jst_shipments", shipment.put("status","SHIPPED")); return null;
      }).when(jst).verifyCancelledCreditRevision(any());
    }
    assertThrows(ApiException.class, () -> revisions.cancelApproved(ID, input, operator));
    assertEquals("已批准", stateOrder().path("status").asText());
  }

  @ParameterizedTest @ValueSource(strings={"success","external","timeout","paid","archive","operator","rejected","delayed",
      "wrongShop","unconfirmed","missingCreator","pendingApproval","duplicate","admin","adminDelayed","adminCreatorChanged"})
  void linkedCancellationUsesOnlyTheApprovedOrderAndConfirmedErpResult(String scenario) throws Exception {
    saveOrder(stateOrder().put("status","已批准").put("owner","另一个签单人"));
    update("feishu_order_approvals",document("feishu_order_approvals").put("status","APPROVED"));
    jdbc.update("UPDATE feishu_order_approvals SET status='APPROVED' WHERE order_id=?", ID);
    update("jst_credit_pushes",document("jst_credit_pushes").put("approvalUuid","old-approval"));
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('test-app','ou_sales','sales')");
    boolean admin = scenario.startsWith("admin");
    var operator = admin ? cancellationOperator(true) : writer;
    boolean delayed = Set.of("delayed","adminDelayed","adminCreatorChanged").contains(scenario);
    if (scenario.equals("missingCreator"))
      jdbc.update("DELETE FROM order_number_reservations");
    var gateway = mock(JushuitanClient.class);
    when(gateway.configured()).thenReturn(true);
    when(gateway.cancellationEnabled()).thenReturn(true);
    var service = new JushuitanService(db, gateway, mapper, manager, "production");
    org.springframework.test.util.ReflectionTestUtils.setField(service,"feishuAppId","test-app");
    var fixture = new ShipmentChangeProposalTest();
    fixture.setup();
    var shipment = document("jst_shipments").put("status","ACCEPTED").put("nativeStatus","WaitConfirm");
    var request = ((ObjectNode)fixture.shipment.path("request")).put("so_id",ID);
    shipment.set("request",request);
    var remote = request.deepCopy().put("status","WaitConfirm").put("o_id",573066);
    shipment.put("externalReadVerified",true).put("submissionId","old-submission");
    var action = db.object().put("reason","客户取消").put("version","old-edit").put("confirmed",!scenario.equals("unconfirmed"));
    if (scenario.equals("pendingApproval")) shipment.putObject("externalApproval").put("status","PENDING");
    update("jst_shipments",shipment);
    when(gateway.query(eq("/open/orders/single/query"),any())).thenAnswer(call->{
      var response = db.object().put("code",0);
      response.putObject("data").putArray("orders").add(remote.deepCopy());
      return response;
    });
    when(gateway.query(eq("/open/orders/out/simple/query"),any())).thenAnswer(call->{
      var response = db.object().put("code",0);
      var rows = response.putObject("data").putArray("datas");
      if (scenario.equals("archive") && call.getArgument(1,JsonNode.class).path("archive").asBoolean()) rows.addObject().put("io_id",1);
      return response;
    });
    when(gateway.mutate(anyString(),eq("/open/jushuitan/orderbyoid/cancel"),any())).thenAnswer(call->{
      assertEquals(573066,call.getArgument(2,JsonNode.class).at("/o_ids/0").asLong());
      if (scenario.equals("rejected")) return db.object().put("code",123);
      if (!delayed) remote.put("status","Cancelled");
      if (scenario.equals("wrongShop")) remote.put("shop_id",2);
      if (scenario.equals("paid")) saveOrder(stateOrder().put("paid",1));
      if (scenario.equals("timeout")) throw new IllegalStateException("timeout");
      return db.object().put("code",0);
    });
    if (scenario.equals("external")) {
      remote.put("status","Cancelled");
      service.sync(ID);
      verify(gateway,never()).mutate(anyString(),anyString(),any());
    } else if (Set.of("operator","archive","missingCreator","unconfirmed","pendingApproval").contains(scenario)) {
      var actor = scenario.equals("operator") ? cancellationOperator(false) : writer;
      assertThrows(ApiException.class,()->service.cancelSale(ID,action,actor));
      verify(gateway,never()).mutate(anyString(),anyString(),any());
    } else {
      service.cancelSale(ID,action,operator);
      if (scenario.equals("duplicate")) assertThrows(ApiException.class,()->service.cancelSale(ID,action,writer));
      if (delayed) {
        assertEquals("已批准",stateOrder().path("status").asText());
        if (scenario.equals("adminCreatorChanged"))
          jdbc.update("UPDATE order_number_reservations SET actor_name='other' WHERE order_id=?",ID);
        remote.put("status","Cancelled");
      }
      service.sync(ID);
      service.sync(ID);
      verify(gateway,times(1)).mutate(anyString(),anyString(),any());
    }
    boolean cancelled = Set.of("success","delayed","duplicate","admin","adminDelayed").contains(scenario);
    assertEquals(cancelled?"已取消":"已批准",stateOrder().path("status").asText(),document("jst_shipments").at("/change/message").asText());
    assertEquals("APPROVED",document("feishu_order_approvals").path("status").asText());
    var log = auditDetails("JST_SHIPMENT_CHANGE");
    var voids = auditDetails("ORDER_CANCELED");
    assertEquals(cancelled ? 1 : 0,voids.size());
    if (cancelled) {
      assertEquals(2,log.size());
      assertEquals("EXECUTING",log.getFirst().path("stage").asText());
      assertEquals("CONFIRMED",log.getLast().path("stage").asText());
      assertEquals("CANCELLED",log.getLast().path("crmResult").asText());
      assertEquals(operator.name(),log.getLast().path("operator").asText());
      assertEquals(writer.name(),OrderSubmitter.load(db,List.of(ID)).get(ID).account());
      for (var detail : List.of(log.getFirst(),log.getLast(),voids.getFirst())) {
        assertEquals(admin ? "ADMIN" : "ORDER_CREATOR", detail.path("confirmedAs").asText());
        assertEquals(operator.name(), detail.path("requestedBy").asText());
        assertEquals(operator.role(), detail.path("requestRole").asText());
        assertEquals(writer.name(), detail.path("submitterAccount").asText());
      }
      assertEquals("客户取消",log.getLast().path("reason").asText());
      assertEquals(log.getLast().path("operationId"),voids.getFirst().path("shipmentChangeId"));
      assertFalse(log.toString().contains("receiver_mobile"));
    } else if (Set.of("timeout","paid","wrongShop","adminCreatorChanged").contains(scenario)) {
      assertEquals("REVIEW",log.getLast().path("crmResult").asText());
      if (scenario.equals("timeout")) assertEquals("UNKNOWN",log.get(1).path("stage").asText());
    } else if (scenario.equals("rejected")) assertEquals("REJECTED",log.getLast().path("stage").asText());
    else assertTrue(log.isEmpty());
  }

  private void unsent() {
    jdbc.update("DELETE FROM jst_shipments WHERE order_id=?", ID);
    var task = document("jst_credit_pushes"); task.remove("oId");
    task.put("status", "PAUSED").put("attempted", false).put("policyVersion", 2)
        .put("trigger", "ORDER_SUBMISSION").put("approvalUuid", "old-approval");
    update("jst_credit_pushes", task);
  }

  @ParameterizedTest @ValueSource(strings={"FAILED", "BLOCKED", "PAUSED"})
  void pollRecoversAttemptedTasksWithMissingShipmentEvenWhenTheirScheduleWasStopped(String status) {
    jdbc.update("DELETE FROM jst_shipments WHERE order_id=?", ID);
    var task = document("jst_credit_pushes"); task.remove("oId");
    task.put("status", status).put("attempted", true).put("nextAttemptAt", Long.MAX_VALUE)
        .put("policyVersion", 2).put("trigger", "ORDER_SUBMISSION")
        .put("submissionId", "00000000-0000-0000-0000-000000000001")
        .put("accountingMode", JushuitanCreditPushPolicy.ACCOUNTING_MODE).put("approvalUuid", "old-approval");
    update("jst_credit_pushes", task);
    assertPollQueriesOriginalIdentity();
    assertTrue(document("jst_credit_pushes").path("attempted").asBoolean());
    assertEquals(0, count("jst_shipments")); assertEquals(0, count("order_revisions"));
  }

  @Test void pollRecoversShipmentWriteEvidenceEvenWhenTheTaskFlagWasCleared() {
    var shipment = document("jst_shipments"); shipment.remove("oId");
    shipment.put("status", "UNKNOWN").put("upstreamAttempted", true).put("confirmedRejected", false);
    update("jst_shipments", shipment);
    var task = document("jst_credit_pushes"); task.remove("oId");
    task.put("status", "BLOCKED").put("attempted", false).put("nextAttemptAt", Long.MAX_VALUE)
        .put("policyVersion", 2).put("trigger", "ORDER_SUBMISSION")
        .put("submissionId", "00000000-0000-0000-0000-000000000001")
        .put("accountingMode", JushuitanCreditPushPolicy.ACCOUNTING_MODE).put("approvalUuid", "old-approval");
    update("jst_credit_pushes", task);
    assertPollQueriesOriginalIdentity();
    assertEquals(shipment, document("jst_shipments")); assertEquals(0, count("order_revisions"));
  }

  @SuppressWarnings("unchecked")
  private void assertPollQueriesOriginalIdentity() {
    ObjectProvider<JushuitanCreditPushService.Transport> provider = mock(ObjectProvider.class);
    var transport = mock(JushuitanCreditPushService.Transport.class);
    when(provider.getIfAvailable()).thenReturn(transport); when(transport.ready()).thenReturn(true);
    when(transport.reconcile(any())).thenAnswer(call -> {
      var submission = call.getArgument(0, JushuitanCreditPushService.Submission.class);
      assertEquals(ID, submission.orderId()); assertEquals(ID, submission.soId());
      assertEquals("00000000-0000-0000-0000-000000000001", submission.submissionId());
      assertEquals("production", submission.environment());
      return db.object().put("orderId", ID).put("soId", ID).put("status", "UNKNOWN")
          .put("upstreamAttempted", true).put("message", "隔离测试：继续核对原身份");
    });
    var service = new JushuitanCreditPushService(db, manager, provider, "production");
    service.poll();
    verify(transport, times(1)).reconcile(any()); verify(transport, never()).push(any());
    var current = document("jst_credit_pushes");
    assertEquals("UNKNOWN", current.path("status").asText());
    assertTrue(current.path("nextAttemptAt").asLong() < Long.MAX_VALUE);
    assertFalse(current.hasNonNull("attemptId")); assertFalse(current.hasNonNull("leaseUntil"));
  }

  @Test void rejectedNeverUploadedTaskIsArchivedAndItsContentsBecomeEditable() {
    unsent();
    var history = revisions.history(ID, writer);
    assertEquals("REVISION", history.path("editMode").asText());
    assertTrue(history.path("canReopen").asBoolean()); assertFalse(history.path("canEditCore").asBoolean());
    var response = revisions.reopen(ID, request(), writer);
    assertEquals("ACTIVE_REVISION", response.path("editMode").asText());
    assertEquals("UNSENT", archive().path("originType").asText());
    assertEquals(0, count("jst_credit_pushes")); assertEquals(0, count("jst_shipments"));
    assertFalse(document("feishu_order_approvals").has("creditPush"));
    var next = (ObjectNode) response.path("state").deepCopy();
    ((ObjectNode) next.path("orders").get(0)).put("customerId", "c2");
    var body = db.object().put("revision", next.path("revision").asLong()); body.set("data", next);
    new TransactionTemplate(manager).executeWithoutResult(s -> business.save(body, writer));
    var task = db.object().put("orderId", ID).put("soId", ID).put("policyVersion", 2).put("trigger", "ORDER_SUBMISSION")
        .put("submissionId", "replacement").put("approvalUuid", "replacement-approval");
    new TransactionTemplate(manager).executeWithoutResult(s -> { db.state(true); OrderRevisionService.registerTask(db, task, stateOrder()); });
    assertNotEquals(ID, task.path("soId").asText());
    assertNull(OrderRevisionService.executionOrigin(db, ID, task.path("soId").asText()));
    verifyNoInteractions(jst);
  }

  @Test void rejectedOrderWithoutAnyExecutionCanEditDirectlyWithoutCreatingARevision() {
    jdbc.update("DELETE FROM jst_shipments WHERE order_id=?", ID);
    jdbc.update("DELETE FROM jst_credit_pushes WHERE order_id=?", ID);
    var approval = document("feishu_order_approvals"); approval.remove("creditPush"); update("feishu_order_approvals", approval);
    var history = revisions.history(ID, writer);
    assertEquals("DIRECT", history.path("editMode").asText()); assertTrue(history.path("canEditCore").asBoolean());
    var response = revisions.reopen(ID, request(), writer);
    assertEquals("DIRECT", response.path("editMode").asText()); assertTrue(response.path("revision").isNull());
    assertEquals(0, count("order_revisions")); verifyNoInteractions(jst);
  }

  @Test void completedLocalValidationWithoutAnUpstreamWriteCanBeRetired() {
    var local = document("jst_shipments"); unsent();
    local.remove(List.of("oId", "nativeStatus")); local.put("status", "FAILED").put("upstreamAttempted", false).put("busy", false);
    jdbc.update("INSERT INTO jst_shipments(order_id,payload) VALUES(?,?)", ID, db.encode(local));
    revisions.reopen(ID, request(), writer);
    assertEquals(local, archive().path("oldShipment")); assertEquals(0, count("jst_shipments")); verifyNoInteractions(jst);
  }

  @ParameterizedTest @ValueSource(strings={"upstream-attempt", "busy", "missing-proof", "outbound", "sync-error"})
  void localExecutionEvidenceMustAlsoProveNoWriteAndNoActiveWorker(String kind) {
    var local = document("jst_shipments"); unsent();
    local.remove(List.of("oId", "nativeStatus")); local.put("status", "FAILED").put("upstreamAttempted", false).put("busy", false);
    switch (kind) {
      case "upstream-attempt" -> local.put("upstreamAttempted", true);
      case "busy" -> local.put("busy", true);
      case "missing-proof" -> local.remove("upstreamAttempted");
      case "outbound" -> local.withArray("shipments").addObject().put("id", "outbound");
      case "sync-error" -> local.put("syncError", "unknown-result");
    }
    jdbc.update("INSERT INTO jst_shipments(order_id,payload) VALUES(?,?)", ID, db.encode(local));
    assertFalse(revisions.history(ID, writer).path("canReopen").asBoolean());
    assertThrows(ApiException.class, () -> revisions.reopen(ID, request(), writer)); assertEquals(0, count("order_revisions"));
  }

  @ParameterizedTest @ValueSource(strings={"unknown", "attempted", "claim", "lease", "oid", "no-proof", "wrong-identity", "pending", "paid"})
  void neverUploadedRetirementRequiresPositiveProofAndNoLiveClaim(String kind) {
    unsent(); var task = document("jst_credit_pushes");
    switch (kind) {
      case "unknown" -> task.put("status", "UNKNOWN");
      case "attempted" -> task.put("attempted", true);
      case "claim" -> task.put("attemptId", "live-claim");
      case "lease" -> task.put("leaseUntil", System.currentTimeMillis() + 60_000);
      case "oid" -> task.put("oId", 1);
      case "no-proof" -> task.remove("attempted");
      case "wrong-identity" -> task.put("orderId", "different-order");
      case "pending" -> update("feishu_order_approvals", document("feishu_order_approvals").put("status", "PENDING"));
      case "paid" -> saveOrder(stateOrder().put("paid", 1));
    }
    update("jst_credit_pushes", task);
    assertEquals("BLOCKED", revisions.history(ID, writer).path("editMode").asText());
    assertThrows(ApiException.class, () -> revisions.reopen(ID, request(), writer));
    assertEquals(0, count("order_revisions")); assertEquals(1, count("jst_credit_pushes"));
  }

  @Test void unsentReplacementRetainsTheCancelledOriginalExecutionAsItsSafetyOrigin() {
    revisions.reopen(ID, request(), writer);
    var task = db.object().put("orderId", ID).put("soId", ID).put("policyVersion", 2).put("trigger", "ORDER_SUBMISSION")
        .put("submissionId", "second-submission").put("approvalUuid", "second-approval");
    new TransactionTemplate(manager).executeWithoutResult(s -> { db.state(true); OrderRevisionService.registerTask(db, task, stateOrder()); });
    assertEquals(ID + "-R1", task.path("soId").asText());
    var cancelled = OrderRevisionService.executionOrigin(db, ID, task.path("soId").asText());
    task.put("status", "PAUSED").put("attempted", false).put("environment", "production"); task.set("orderSnapshot", stateOrder());
    jdbc.update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES(?,?)", ID, db.encode(task));
    revisions.reopen(ID, request(), writer);
    var next = task.deepCopy().put("soId", ID).put("submissionId", "third-submission").put("approvalUuid", "third-approval");
    new TransactionTemplate(manager).executeWithoutResult(s -> { db.state(true); OrderRevisionService.registerTask(db, next, stateOrder()); });
    assertEquals(ID + "-R2", next.path("soId").asText());
    assertThrows(ApiException.class, () -> OrderRevisionService.executionOrigin(db, ID, ID + "-R1"));
    assertEquals(cancelled, OrderRevisionService.executionOrigin(db, ID, next.path("soId").asText()));
    assertEquals(2, count("order_revisions"));
  }

  @Test void archivedIdentityMustMatchTheRevisionAndPreUpgradeDraftKeepsItsFrozenId() {
    assertThrows(ApiException.class, () -> OrderRevisionService.executionOrigin(db, ID, ID + "-R1"));
    revisions.reopen(ID, request(), writer);
    var task = db.object().put("orderId", ID).put("soId", ID).put("policyVersion", 2).put("trigger", "ORDER_SUBMISSION")
        .put("submissionId", "second-submission").put("approvalUuid", "second-approval");
    for (String invalid : List.of(ID, ID + "-R2", "N2612110015-R1")) {
      var altered = ((ObjectNode) archive()).put("newSoId", invalid);
      jdbc.update("UPDATE order_revisions SET payload=?", db.encode(altered));
      assertThrows(ApiException.class, () -> new TransactionTemplate(manager).executeWithoutResult(tx -> {
        db.state(true); OrderRevisionService.registerTask(db, task, stateOrder());
      }));
    }
    String legacy = "CRM-" + "a".repeat(32);
    var frozen = ((ObjectNode) archive()).put("newSoId", legacy);
    jdbc.update("UPDATE order_revisions SET payload=?", db.encode(frozen));
    assertEquals(legacy, revisions.reopen(ID, request(), writer).path("revision").path("newSoId").asText());
    new TransactionTemplate(manager).executeWithoutResult(tx -> {
      db.state(true); OrderRevisionService.registerTask(db, task, stateOrder());
    });
    assertEquals(legacy, task.path("soId").asText());
    assertEquals(frozen.path("oldShipment"), OrderRevisionService.executionOrigin(db, ID, legacy));
  }

  @Test void reopensSameCrmIdentityArchivesCompleteExecutionAndReturnsOnlyPublicMetadata() {
    var oldTask = document("jst_credit_pushes"); var oldShipment = document("jst_shipments");
    var oldApproval = document("feishu_order_approvals"); var oldOrder = stateOrder();
    var response = revisions.reopen(ID, request(), writer);
    assertEquals(ID, response.path("state").path("orders").get(0).path("id").asText());
    assertEquals(2, response.path("state").path("revision").asInt());
    assertEquals(0, count("jst_credit_pushes")); assertEquals(0, count("jst_shipments"));
    assertEquals(oldTask, archive().path("oldTask")); assertEquals(oldShipment, archive().path("oldShipment"));
    assertEquals(oldApproval, archive().path("oldApproval")); assertEquals(oldOrder, archive().path("oldOrder"));
    assertFalse(document("feishu_order_approvals").has("creditPush"));
    assertFalse(document("feishu_order_approvals").has("creditPushPolicyVersion"));
    assertEquals(ID + "-R1", archive().path("newSoId").asText());
    assertFalse(BusinessService.canStopFinancially(db, stateOrder()));
    var history = revisions.history(ID, writer);
    assertTrue(history.path("canReopen").asBoolean()); assertEquals("DRAFT", history.path("activeRevision").path("status").asText());
    assertFalse(history.toString().contains("must-not-leak")); assertFalse(history.path("rows").get(0).has("oldShipment"));
    assertEquals("sales", history.path("rows").get(0).path("operator").asText());
    assertEquals("REJECTED", history.path("rows").get(0).path("approvalStatus").asText());
    verify(jst).verifyCancelledCreditRevision(oldShipment);
  }

  @Test void repeatedAndConcurrentReopeningReuseOneDurableRevisionAndErpIdentity() throws Exception {
    var input = request(); var pool = Executors.newFixedThreadPool(2);
    try {
      var calls = pool.invokeAll(List.<Callable<ObjectNode>>of(() -> revisions.reopen(ID, input, writer), () -> revisions.reopen(ID, input, writer)));
      var first = calls.get(0).get(20, TimeUnit.SECONDS); var second = calls.get(1).get(20, TimeUnit.SECONDS);
      assertEquals(first.path("revision").path("newSoId"), second.path("revision").path("newSoId"));
      assertEquals(1, count("order_revisions")); assertEquals(2, db.state(false).path("revision").asInt());
      assertEquals(first.path("revision").path("id"), revisions.reopen(ID, input, writer).path("revision").path("id"));
    } finally { pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
  }

  @ParameterizedTest @ValueSource(strings={"paid", "receipt", "receipt-approval", "pending-approval", "task-running", "task-shipped", "task-oid-mismatch", "task-oid-string", "erp-active", "outbound", "busy", "difference", "type", "tax", "credit-disabled"})
  void refusesUnsafeReopeningWithoutRemovingCurrentExecution(String scenario) {
    switch (scenario) {
      case "paid" -> saveOrder(stateOrder().put("paid", 1));
      case "receipt" -> jdbc.update("INSERT INTO receipts(id,payload) VALUES('r1',?)", db.encode(db.object().put("order", ID).put("amount", 1)));
      case "receipt-approval" -> {
        var payload = db.object().put("status", "PENDING"); payload.putArray("allocations").addObject().put("orderId", ID);
        jdbc.update("INSERT INTO feishu_receipt_approvals(id,status,payload) VALUES('r1','PENDING',?)", db.encode(payload));
      }
      case "pending-approval" -> update("feishu_order_approvals", document("feishu_order_approvals").put("status", "PENDING"));
      case "task-running" -> update("jst_credit_pushes", document("jst_credit_pushes").put("status", "SUBMITTING"));
      case "task-shipped" -> update("jst_credit_pushes", document("jst_credit_pushes").put("status", "SHIPPED"));
      case "task-oid-mismatch" -> update("jst_credit_pushes", document("jst_credit_pushes").put("oId", 573067));
      case "task-oid-string" -> update("jst_credit_pushes", document("jst_credit_pushes").put("oId", "573066"));
      case "erp-active" -> update("jst_shipments", document("jst_shipments").put("nativeStatus", "WaitConfirm"));
      case "outbound" -> { var shipment = document("jst_shipments"); shipment.withArray("shipments").addObject().put("id", "out1"); update("jst_shipments", shipment); }
      case "busy" -> update("jst_shipments", document("jst_shipments").put("busy", true));
      case "difference" -> { var shipment = document("jst_shipments"); shipment.putObject("externalDifference").put("id", "diff1"); update("jst_shipments", shipment); }
      case "type" -> saveOrder(stateOrder().put("type", "海外提货单"));
      case "tax" -> saveOrder(stateOrder().put("taxDeclaration", true));
      case "credit-disabled" -> { var order = stateOrder(); order.withObject("approvalDraft").put("creditFulfillment", false); saveOrder(order); }
    }
    assertThrows(ApiException.class, () -> revisions.reopen(ID, request(), writer));
    assertEquals(0, count("order_revisions")); assertEquals(1, count("jst_shipments")); assertEquals(1, count("jst_credit_pushes"));
    verify(jst, never()).verifyCancelledCreditRevision(any());
  }

  @Test void liveCancellationFailureCannotRetireOriginalExecution() {
    doThrow(new ApiException("旧单有出库记录")).when(jst).verifyCancelledCreditRevision(any());
    assertThrows(ApiException.class, () -> revisions.reopen(ID, request(), writer));
    assertEquals(0, count("order_revisions")); assertEquals(1, count("jst_shipments"));
  }

  @ParameterizedTest @ValueSource(strings={"CONTENT", "INVALID"})
  void cancelledContentDifferenceIsArchivedWithoutAdoptingIt(String kind) {
    var shipment = document("jst_shipments");
    shipment.put("externalReadVerified", true);
    shipment.putObject("externalDifference").put("kind", kind).put("id", "cancelled-difference");
    ((ObjectNode) shipment.path("lastExternalObservation")).putArray("orders").addObject()
        .put("so_id", ID).put("o_id", 573066).put("shop_id", 1).put("status", "Cancelled");
    update("jst_shipments", shipment);
    var oldOrder = stateOrder();
    assertTrue(revisions.history(ID, writer).path("canReopen").asBoolean());
    revisions.reopen(ID, request(), writer);
    assertEquals(shipment, archive().path("oldShipment"));
    assertEquals(oldOrder, stateOrder());
    assertEquals(0, count("jst_shipments"));
    verify(jst).verifyCancelledCreditRevision(shipment);
  }

  @Test void cancellationWrapperUsesLiveAndArchivedQueriesAndNeverWritesToErp() {
    var client = mock(JushuitanClient.class); when(client.configured()).thenReturn(true);
    var origin = document("jst_shipments");
    var emptyOrders = db.object().put("code", 0); emptyOrders.putObject("data").putArray("orders");
    var cancelled = db.object().put("code", 0); cancelled.putObject("data").putArray("orders").addObject()
        .put("so_id", ID).put("o_id", 573066).put("shop_id", 1).put("status", "Cancelled");
    when(client.query(eq("/open/orders/single/query"), any())).thenAnswer(call ->
        ((JsonNode) call.getArgument(1)).path("archive").asBoolean() ? cancelled : emptyOrders);
    var emptyOut = db.object().put("code", 0); emptyOut.putObject("data").putArray("datas");
    when(client.query(eq("/open/orders/out/simple/query"), any())).thenReturn(emptyOut);
    var realJst = new JushuitanService(db, client, mapper, manager, "production");
    realJst.verifyCancelledCreditRevision(origin);
    verify(client).query(eq("/open/orders/out/simple/query"), argThat(value -> value instanceof JsonNode node && node.path("archive").asBoolean()));
    var archivedOutbound = db.object().put("code", 0); archivedOutbound.putObject("data").putArray("datas").addObject().put("io_id", "old-out");
    when(client.query(eq("/open/orders/out/simple/query"), any())).thenAnswer(call ->
        ((JsonNode) call.getArgument(1)).path("archive").asBoolean() ? archivedOutbound : emptyOut);
    assertThrows(ApiException.class, () -> realJst.verifyCancelledCreditRevision(origin));
    verify(client, never()).upload(any()); verify(client, never()).mutate(anyString(), anyString(), any());
    assertEquals(1, count("jst_shipments")); assertEquals(0, count("order_revisions"));
  }

  @Test void stateAndPermissionsAreRecheckedAfterExternalVerification() {
    doAnswer(call -> { jdbc.update("UPDATE roles SET permissions='[\"business.read\"]' WHERE name='销售'"); return null; }).when(jst).verifyCancelledCreditRevision(any());
    assertThrows(ApiException.class, () -> revisions.reopen(ID, request(), writer));
    assertEquals(0, count("order_revisions")); assertEquals(1, count("jst_shipments"));
    jdbc.update("UPDATE roles SET permissions='[\"business.read\",\"business.write\"]' WHERE name='销售'");
    doAnswer(call -> { var shipment = document("jst_shipments"); shipment.put("editVersion", "changed"); update("jst_shipments", shipment); return null; }).when(jst).verifyCancelledCreditRevision(any());
    assertThrows(ApiException.class, () -> revisions.reopen(ID, request(), writer));
    assertEquals(0, count("order_revisions")); assertEquals(1, count("jst_credit_pushes"));
  }

  @Test void editedCoreCanBeSavedAndSubmittedTaskUsesReservedReplacementIdentity() {
    var response = revisions.reopen(ID, request(), writer);
    var next = (ObjectNode) response.path("state").deepCopy();
    var order = (ObjectNode) next.path("orders").get(0); order.put("customerId", "c2").put("total", 30);
    ((ObjectNode) order.path("items").get(0)).put("price", 15);
    var body = db.object().put("revision", next.path("revision").asLong()); body.set("data", next);
    new TransactionTemplate(manager).executeWithoutResult(s -> business.save(body, writer));
    assertEquals("c2", stateOrder().path("customerId").asText()); assertEquals(30, stateOrder().path("total").asInt());
    var task = db.object().put("orderId", ID).put("soId", ID).put("policyVersion", 2).put("trigger", "ORDER_SUBMISSION")
        .put("submissionId", UUID.randomUUID().toString()).put("approvalUuid", "new-approval").put("status", "QUEUED");
    new TransactionTemplate(manager).executeWithoutResult(s -> { db.state(true); OrderRevisionService.registerTask(db, task, stateOrder()); });
    assertEquals(response.path("revision").path("newSoId"), task.path("soId"));
    assertEquals(response.path("revision").path("id"), task.path("revisionId"));
    assertEquals("SUBMITTED", archive().path("status").asText());
    assertEquals(archive().path("oldShipment"), OrderRevisionService.executionOrigin(db, ID, task.path("soId").asText()));
    assertThrows(ApiException.class, () -> OrderRevisionService.executionOrigin(db, ID, ID));
    assertTrue(revisions.history(ID, writer).path("activeRevision").isNull());
  }

  @Test void draftRevisionsCannotChangeTypeLoseCreditOrBeDeletedAndArchivesCannotBeForgedByRestore() {
    revisions.reopen(ID, request(), writer);
    var valid = stateOrder();
    for (String kind : List.of("type", "credit", "tax", "delete", "paid")) {
      var changed = valid.deepCopy();
      switch (kind) {
        case "type" -> changed.put("type", "预收款订单");
        case "credit" -> changed.withObject("approvalDraft").put("creditFulfillment", false);
        case "tax" -> changed.put("taxDeclaration", true);
        case "delete" -> changed.put("deletedAt", "now");
        case "paid" -> changed.put("paid", 1);
      }
      assertThrows(ApiException.class, () -> OrderRevisionService.protectOrders(db, Map.of(ID, changed)));
    }
    assertThrows(ApiException.class, () -> OrderRevisionService.protectOrders(db, Map.of()));
    var backup = mapper.valueToTree(business.backup(writer));
    assertEquals(archive(), backup.path("orderRevisions").get(0));
    OrderRevisionService.protectRestore(db, backup.path("orderRevisions"), Map.of(ID, valid));
    assertThrows(ApiException.class, () -> OrderRevisionService.protectRestore(db, mapper.createArrayNode(), Map.of(ID, valid)));
    var forged = backup.path("orderRevisions").deepCopy(); ((ObjectNode) forged.get(0)).put("newSoId", "CRM-" + "a".repeat(32));
    assertThrows(ApiException.class, () -> OrderRevisionService.protectRestore(db, forged, Map.of(ID, valid)));
    var extra = backup.path("orderRevisions").deepCopy(); ((com.fasterxml.jackson.databind.node.ArrayNode) extra).add(((ObjectNode) archive().deepCopy()).put("id", "forged"));
    assertThrows(ApiException.class, () -> OrderRevisionService.protectRestore(db, extra, Map.of(ID, valid)));
  }

  @Test void fullBusinessBackupRestoreRetainsExactRevisionArchiveAndRejectsItsRemoval() {
    revisions.reopen(ID, request(), writer);
    var original = archive().deepCopy();
    ObjectNode backup = mapper.valueToTree(business.backup(writer));
    new TransactionTemplate(manager).executeWithoutResult(s -> business.restore(backup, writer));
    assertEquals(original, archive()); assertEquals(0, count("jst_shipments"));
    var invalid = backup.deepCopy(); invalid.remove("orderRevisions");
    assertThrows(ApiException.class, () -> new TransactionTemplate(manager).executeWithoutResult(s -> business.restore(invalid, writer)));
    assertEquals(original, archive());
  }
}
