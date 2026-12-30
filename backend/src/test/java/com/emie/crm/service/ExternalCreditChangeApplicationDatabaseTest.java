package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.FeishuApprovalClient;
import com.emie.crm.security.ShopScope;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.Map;
import java.util.Set;
import org.springframework.core.task.AsyncTaskExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

/** Real commit/rollback and row-lock checks, using a hardcoded disposable fixture host only. */
@EnabledIfEnvironmentVariable(named = "CRM_EXTERNAL_APPROVAL_DB_TEST", matches = "1")
class ExternalCreditChangeApplicationDatabaseTest {
  final ObjectMapper mapper = new ObjectMapper();
  JdbcTemplate jdbc; CrmRepository db; DataSourceTransactionManager manager;
  JushuitanClient client; JushuitanService service; ObjectNode original, approval;
  boolean failAudit;

  @BeforeEach void setup() throws Exception {
    String options = "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000";
    var admin = new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://emiecrm-receipt-fixture:3306/mysql" + options, "root", "fixture-only"));
    admin.execute("CREATE DATABASE IF NOT EXISTS emiecrm_external_approval_test CHARACTER SET utf8mb4");
    var source = new DriverManagerDataSource("jdbc:mysql://emiecrm-receipt-fixture:3306/emiecrm_external_approval_test" + options, "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals("emiecrm_external_approval_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : jdbc.queryForList("SHOW TABLES", String.class)) {
      assertTrue(table.matches("[a-z][a-z0-9_]*")); jdbc.update("DELETE FROM `" + table + "`");
    }
    manager = new DataSourceTransactionManager(source);
    db = new CrmRepository(jdbc, mapper) {
      @Override public void audit(String user, String action, JsonNode detail) {
        if (failAudit && action.startsWith("账期订单变更审批通过")) throw new IllegalStateException("fixture audit failure");
        super.audit(user, action, detail);
      }
    };
    var fixture = new ExternalCreditChangeTest(); fixture.setup(); original = fixture.state.deepCopy();
    var shipment = fixture.record.deepCopy(); var order = (ObjectNode) original.path("orders").get(0);
    var baseApproval = mapper.createObjectNode().put("orderId", "o1").put("status", "APPROVED")
        .put("instanceCode", "original-instance").put("uuid", "original-uuid");
    approval = mapper.createObjectNode().put("id", "EXA-fixture").put("orderId", "o1").put("changeId", "EXT-fixture")
        .put("fingerprint", "fixture-fingerprint").put("status", "APPROVED").put("instanceCode", "change-instance")
        .put("uuid", "change-uuid").put("formVerified", true).put("applicationStatus", "PENDING")
        .put("requestedBy", "sales").put("reason", "客户承担20元运费");
    approval.set("originalOrderSnapshot", order.deepCopy()); approval.set("paidSnapshot", order.path("paid"));
    approval.set("originalApprovalSnapshot", baseApproval); approval.set("effectiveOrder", fixture.candidate());
    shipment.set("externalApproval", approval);
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,?)", db.encode(original));
    jdbc.update("INSERT INTO jst_shipments(order_id,payload) VALUES('o1',?)", db.encode(shipment));
    jdbc.update("INSERT INTO feishu_order_approvals(order_id,status,instance_code,payload) VALUES('o1','APPROVED','original-instance',?)", db.encode(baseApproval));
    client = mock(JushuitanClient.class); service = new JushuitanService(db, client, mapper, manager, "sandbox");
  }

  JsonNode apply(JushuitanService target) {
    return new TransactionTemplate(manager).execute(s -> target.applyApprovedExternalChange("o1", approval));
  }
  JsonNode shipment() { return db.parse(jdbc.queryForObject("SELECT payload FROM jst_shipments WHERE order_id='o1'", String.class)); }

  @Test void nativeApprovalAppliesFreightAndReceiverWithoutCashOrChangingTheOriginalContract() {
    var originalApproval = jdbc.queryForObject("SELECT payload FROM feishu_order_approvals WHERE order_id='o1'", String.class);
    var result = apply(service); var state = db.state(false); var order = state.path("orders").get(0);
    assertEquals(1000, order.path("total").asInt()); assertEquals(0, order.path("paid").asInt());
    assertEquals(8, state.path("revision").asInt()); assertEquals(1020, result.path("effectiveOrder").path("total").asInt());
    assertEquals(20, result.path("effectiveOrder").path("freight").asInt());
    assertEquals("新收货人", result.path("effectiveOrder").path("approvalDraft").path("recipientName").asText());
    assertEquals("新收货人", result.path("request").path("receiver_name").asText());
    var general = db.documents("audit",true,500);
    assertFalse(general.isEmpty());
    assertFalse(general.toString().contains("新收货人"));
    assertFalse(general.toString().contains("receiver_mobile"));
    assertFalse(general.toString().contains("baselineBefore"));
    assertFalse(result.has("externalDifference")); assertEquals("APPLIED", result.path("externalApproval").path("applicationStatus").asText());
    assertTrue(ApprovedCreditExecution.trusted(shipment(), order));
    assertEquals(1020, BusinessService.receiptExecutionView(db, order).path("total").asInt());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    assertEquals(originalApproval, jdbc.queryForObject("SELECT payload FROM feishu_order_approvals WHERE order_id='o1'", String.class));
    assertFalse(result.path("externalApproval").has("uuid")); assertFalse(result.path("externalApproval").has("originalOrderSnapshot"));
    apply(service); assertEquals(8, db.state(false).path("revision").asInt());
    assertEquals(1, shipment().path("externalChanges").size()); verifyNoInteractions(client);
  }

  @Test void auditFailureRollsBackExecutionRevisionAndHistoryTogether() {
    var before = shipment(); failAudit = true;
    assertThrows(IllegalStateException.class, () -> apply(service));
    assertEquals(original, db.state(false)); assertEquals(before, shipment());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
    failAudit = false; apply(service); assertEquals("APPLIED", shipment().path("externalApproval").path("applicationStatus").asText());
  }

  @Test void pendingReceiptChangedErpOrUnverifiedFormNeverApplyTheOldApproval() {
    var receipt = mapper.createObjectNode().put("id", "pending-receipt").put("status", "PENDING");
    receipt.putArray("allocations").addObject().put("orderId", "o1").put("amount", 1000);
    jdbc.update("INSERT INTO feishu_receipt_approvals(id,status,payload) VALUES('pending-receipt','PENDING',?)", db.encode(receipt));
    assertThrows(ApiException.class, () -> apply(service)); jdbc.update("DELETE FROM feishu_receipt_approvals");
    var changed = (ObjectNode) shipment(); changed.withObject("externalDifference").put("fingerprint", "new-erp-version");
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(changed));
    assertThrows(ApiException.class, () -> apply(service));
    changed.withObject("externalDifference").put("fingerprint", "fixture-fingerprint");
    changed.withObject("externalApproval").put("formVerified", false);
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(changed));
    assertThrows(ApiException.class, () -> apply(service));
    assertEquals(original, db.state(false)); assertFalse(shipment().has("effectiveOrder"));
  }

  @Test void independentServiceInstancesApplyExactlyOnceUnderTheStateAndShipmentLocks() throws Exception {
    var second = new JushuitanService(db, client, mapper, manager, "sandbox"); var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var jobs = List.of(service, second).stream().map(s -> pool.submit(() -> { gate.await(); return apply(s); })).toList();
      gate.countDown(); for (var job : jobs) assertEquals("APPLIED", job.get(15, TimeUnit.SECONDS).path("externalApproval").path("applicationStatus").asText());
    }
    assertEquals(8, db.state(false).path("revision").asInt()); assertEquals(1, shipment().path("externalChanges").size());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
  }

  private ObjectNode observed(boolean financial) {
    var record = (ObjectNode)shipment();
    record.put("status",financial ? "PARTIAL" : "SHIPPED");
    var remote = ((ObjectNode)record.path("request")).deepCopy().put("o_id",123).put("status", "Sent");
    if (financial) {
      remote.put("pay_amount",200);
      ((ObjectNode) remote.at("/items/0")).put("qty",2).put("amount",200);
      ((ObjectNode)original.at("/orders/0")).put("paid",1000);
      jdbc.update("UPDATE state SET payload=? WHERE id=1",db.encode(original));
      approval.set("originalOrderSnapshot",original.at("/orders/0").deepCopy());
      approval.put("paidSnapshot",1000);
    } else remote.put("remark", "仅变更发货备注");
    var observation = record.putObject("lastExternalObservation");
    observation.putArray("outbounds").addObject().put("io_id",999);
    var orders = observation.putArray("orders").add(remote);
    var diff = JushuitanOrderDifference.detect(mapper,record,orders,original.path("products"),"sandbox");
    diff.put("id","EXT-fixture").put("fingerprint","fixture-fingerprint");
    record.set("externalDifference",diff);
    var proposal = ExternalCreditChange.proposal(mapper,record,original,"sandbox");
    approval.put("approvalMode",proposal.mode()).set("effectiveOrder",proposal.effective());
    record.set("externalApproval",approval);
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'",db.encode(record));
    return (ObjectNode)shipment();
  }

  @Test void shippedRemarkIsTheOnlyUpdatedFieldAndIsArchivedExactlyOnce() {
    var before = observed(false);
    var result = apply(service); apply(service);
    assertEquals("APPLIED",result.at("/externalApproval/applicationStatus").asText());
    assertEquals("REMARK_ONLY",result.at("/externalApproval/approvalMode").asText());
    assertEquals("CONFIRMED",db.documents("audit",true,500).getFirst().at("/details/stage").asText());
    assertEquals(before.path("request").<ObjectNode>deepCopy().put("remark","仅变更发货备注"),result.path("request"));
    assertEquals(before.path("snapshot"),shipment().path("snapshot"));
    assertFalse(shipment().has("externalDifference"));assertFalse(shipment().has("effectiveOrder"));
    assertEquals(1,shipment().path("externalChanges").size());
    assertEquals("change-instance",shipment().at("/externalChanges/0/approval/instanceCode").asText());
    assertEquals(original,db.state(false)); verifyNoInteractions(client);
  }

  @Test void shippedReductionPreservesReceiptsOriginalAndEvidenceWithoutAuthorizingCollection() {
    var before = observed(true);
    var result = apply(service); apply(service);
    assertEquals("REVIEWED",result.at("/externalApproval/applicationStatus").asText());
    var review = db.documents("audit",true,500).getFirst().path("details");
    assertEquals("APPLICATION",review.path("stage").asText());
    assertEquals("REVIEWED",review.path("applicationStatus").asText());
    assertFalse(review.has("after"));
    assertEquals(before.path("externalDifference"),shipment().path("externalDifference"));
    assertEquals(before.path("request"),shipment().path("request"));
    assertEquals(before.path("lastExternalObservation"),shipment().path("lastExternalObservation"));
    assertEquals(1,shipment().path("externalTimeline").size());
    assertFalse(shipment().has("effectiveOrder")); assertFalse(shipment().has("executionApproval"));
    assertEquals(original,db.state(false));
    assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class)); verifyNoInteractions(client);
  }

  @Test void unshippedApprovalCannotBeReusedAfterWarehouseDispatched() {
    var before = observed(true);
    before.withObject("externalApproval").put("approvalMode","EXECUTION");
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'",db.encode(before));
    assertThrows(ApiException.class,()->apply(service));
    assertEquals(original,db.state(false)); assertFalse(shipment().has("effectiveOrder"));
  }

  @Test void creatorAndAdministratorShareOrderActionsWithoutConfusingTheirIdentities() {
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('','ou_author','author')");
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('author','原发起人')");
    var originalApproval = (ObjectNode)approval.path("originalApprovalSnapshot");
    originalApproval.put("openId","ou_author");
    jdbc.update("UPDATE feishu_order_approvals SET payload=? WHERE order_id='o1'",db.encode(originalApproval));
    var rights = Set.of("business.read","business.write","order.approve");
    var author = service.list(new Actor("author","销售",rights)).getFirst().path("externalDifference");
    assertEquals("原发起人",author.path("originalApplicantName").asText());
    assertFalse(author.path("canSubmitForOrder").asBoolean());
    var admin = new Actor("admin", "管理员", Set.of("business.read","business.write","order.approve","system.manage"));
    assertFalse(service.list(admin).getFirst().path("canEditOrder").asBoolean());
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('admin','管理员')");
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('','ou_admin','admin')");
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('sales','销售员')");
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('','ou_sales','sales')");
    var actor = new Actor("sales","销售",Set.of("business.read","business.write"));
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('creator','建单员')");
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('','ou_creator','creator')");
    jdbc.update("INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed) VALUES('creator','ORDINARY','test-creator','2026-12-16',8,'N2612160008','o1',TRUE)");
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('namesake','creator')");
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('','ou_namesake','namesake')");
    var builder = new Actor("creator","销售",rights);
    var namesakeView = service.list(new Actor("namesake","销售",rights)).getFirst();
    assertFalse(namesakeView.path("canEditOrder").asBoolean());
    var namesake = namesakeView.path("externalDifference");
    assertFalse(namesake.path("isOrderSubmitter").asBoolean());
    assertFalse(namesake.path("canSubmitForOrder").asBoolean());
    assertEquals("ou_creator", OrderSubmitter.requireOpenId(db, "", "o1", builder));
    assertEquals("ou_admin", OrderSubmitter.requireOpenId(db, "", "o1", admin));
    var builderView = service.list(builder).getFirst();
    assertTrue(builderView.at("/externalDifference/isOrderSubmitter").asBoolean());
    assertTrue(builderView.at("/externalDifference/canSubmitForOrder").asBoolean());
    assertTrue(builderView.path("canSubmitForOrder").asBoolean());
    assertTrue(builderView.path("canEditOrder").asBoolean());
    assertEquals("建单员",builderView.at("/externalDifference/submitterName").asText());
    assertFalse(builderView.toString().contains("ou_creator"));
    var readOnly = service.list(new Actor("creator","销售",Set.of("business.read"))).getFirst();
    assertFalse(readOnly.at("/externalDifference/canSubmitForOrder").asBoolean());
    assertFalse(readOnly.path("canEditOrder").asBoolean());
    var adminView = service.list(admin).getFirst();
    assertTrue(adminView.path("canEditOrder").asBoolean());
    assertTrue(service.shipmentResponse(adminView, admin).path("canEditOrder").asBoolean());
    assertTrue(adminView.path("canSubmitForOrder").asBoolean());
    assertTrue(adminView.at("/externalDifference/canSubmitForOrder").asBoolean());
    assertFalse(adminView.at("/externalDifference/isOrderSubmitter").asBoolean());
    assertEquals("建单员",adminView.path("submitterName").asText());
    assertFalse(adminView.toString().contains("ou_admin"));
    var request = confirmation(adminView).put("confirmed", true).put("reason", "权限检查").put("version", "v1");
    when(changeClient.identityReady()).thenReturn(true);
    when(changeClient.appId()).thenReturn("");
    var changes = new FeishuExternalChangeApprovalService(db, service, changeClient, mapper, manager,
        mock(AsyncTaskExecutor.class), "sandbox", mock(AuthService.class), mock(OrderScopeService.class));
    assertEquals(403, assertThrows(ApiException.class, () -> changes.submit("o1", request, actor)).status());
    assertEquals(403, assertThrows(ApiException.class, () ->
        changes.submitShipment("o1", request.deepCopy().put("kind", "CANCEL"), actor)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.cancelSale("o1", request, actor)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.confirmExternal("o1", confirmation(adminView), actor)).status());
    verify(changeClient, never()).create(anyString(), anyString(), anyString(), any());
    verifyNoInteractions(client);
    var view = service.list(actor).getFirst();
    assertFalse(view.path("canSubmitForOrder").asBoolean());
    assertFalse(view.path("canEditOrder").asBoolean());
    assertFalse(view.at("/externalDifference/canSubmitForOrder").asBoolean());
    assertEquals("建单员",view.path("submitterName").asText());
    jdbc.update("UPDATE user_profiles SET status='停用' WHERE name='creator'");
    assertFalse(service.list(builder).getFirst().at("/externalDifference/canSubmitForOrder").asBoolean());
    assertFalse(service.list(builder).getFirst().path("canEditOrder").asBoolean());
    jdbc.update("UPDATE user_profiles SET status='启用' WHERE name='creator'");
    jdbc.update("UPDATE order_number_reservations SET scope='MIGRATED' WHERE order_id='o1'");
    assertFalse(service.list(builder).getFirst().has("submitterName"));
    assertFalse(service.list(admin).getFirst().path("canSubmitForOrder").asBoolean());
    assertFalse(service.list(admin).getFirst().at("/externalDifference/canSubmitForOrder").asBoolean());
    assertEquals(403, assertThrows(ApiException.class, () -> service.cancelSale("o1", request, admin)).status());
    assertEquals("销售员",view.at("/externalDifference/signerName").asText());
    assertFalse(service.shipmentResponse(view,actor).path("canSubmitForOrder").asBoolean());
    assertFalse(service.list(builder).getFirst().path("canEditOrder").asBoolean());
    assertFalse(service.list(new Actor("sales","销售",Set.of("business.read"))).getFirst().path("canSubmitForOrder").asBoolean());
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('duplicate','销售员')");
    assertFalse(service.list(actor).getFirst().path("canSubmitForOrder").asBoolean());
    assertFalse(service.list(new Actor("销售员","财务",rights)).getFirst().at("/externalDifference/canSubmitForOrder").asBoolean());
    assertFalse(author.toString().contains("ou_author"));
  }

  private FeishuExternalChangeApprovalService prepareChangeApproval(ShipmentChangeProposalTest fixture,
      Actor requester, FeishuApprovalClient feishu, ArrayNode outbounds) throws Exception {
    var shipment = fixture.shipment.put("approvalUuid", "original-uuid");
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(shipment));
    jdbc.update("INSERT INTO users(name,role,salt,password) VALUES(?,?,'','')", requester.name(), requester.role());
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES(?,?)", requester.name(),
        "sales".equals(requester.name()) ? "销售员" : "管理员甲");
    when(feishu.appId()).thenReturn(""); when(feishu.identityReady()).thenReturn(true);
    when(feishu.ready("销售订单")).thenReturn(true); when(feishu.approvalCode("销售订单")).thenReturn("sales-template");
    when(feishu.definition("sales-template")).thenReturn(FeishuApprovalFixtures.definition());
    when(feishu.create(eq("sales-template"), eq("ou_" + requester.name()), anyString(), any(ArrayNode.class))).thenReturn("edit-instance");
    var auth = mock(AuthService.class); when(auth.permissions(requester.role())).thenReturn(requester.permissions());
    var scopes = mock(OrderScopeService.class);
    when(scopes.resolve(requester.name(), requester.role(), "")).thenReturn(ShopScope.unrestricted());
    var edits = new FeishuExternalChangeApprovalService(db, service, feishu, mapper, manager,
        mock(AsyncTaskExecutor.class), "sandbox", auth, scopes);
    var orders = db.object().put("code", 0);
    orders.putObject("data").putArray("orders").add(fixture.observed);
    when(client.query(eq("/open/orders/single/query"), any())).thenReturn(orders);
    var outs = db.object().put("code", 0);
    outs.putObject("data").set("datas", outbounds);
    when(client.query(eq("/open/orders/out/simple/query"), any())).thenReturn(outs);
    return edits;
  }

  private void decidePending(FeishuApprovalClient feishu, Actor requester, String decision) {
    var pending = shipment().path("externalApproval");
    assertEquals("PENDING", pending.path("status").asText(), pending.toString());
    var instance = db.object().put("instance_code", "edit-instance").put("uuid", pending.path("uuid").asText())
        .put("approval_code", "sales-template").put("open_id", "ou_" + requester.name()).put("status", decision)
        .put("form", pending.path("form").toString());
    when(feishu.instance("edit-instance")).thenReturn(instance);
  }

  private final Actor creator = new Actor("sales", "销售", Set.of("business.read", "business.write"));
  private final FeishuApprovalClient changeClient = mock(FeishuApprovalClient.class);
  private FeishuExternalChangeApprovalService approvalPoller;

  private ShipmentChangeProposalTest reportedChange(ArrayNode outbounds) throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    approvalPoller = prepareChangeApproval(fixture, creator, changeClient, outbounds);
    registerCreator();
    return fixture;
  }

  private void registerCreator() {
    registerCreator("sales");
  }

  private void registerCreator(String account) {
    jdbc.update("""
        INSERT INTO order_number_reservations(actor_name,scope,request_id,number_day,sequence_no,order_number,order_id,consumed)
        VALUES(?,'ORDINARY','test-replacement','2026-12-22',1,'N2612220001','o1',TRUE)
        """, account);
  }

  private void assertNoExternalWrites() {
    assertFalse(shipment().has("externalApproval"));
    assertNoNewApprovalOrErpWrite();
  }

  private void assertNoNewApprovalOrErpWrite() {
    assertEquals(approval.path("originalApprovalSnapshot"),
        db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals WHERE order_id='o1'", String.class)));
    approvalPoller.poll();
    verify(changeClient, only()).identityReady();
    verify(client, never()).upload(any());
    verify(client, never()).mutate(anyString(), anyString(), any());
  }

  private ObjectNode confirmation(JsonNode synced) {
    return db.object().put("id", synced.at("/externalDifference/id").asText())
        .put("fingerprint", synced.at("/externalDifference/fingerprint").asText())
        .put("version", synced.path("editVersion").asText());
  }

  private JsonNode confirmedExecution(JsonNode input) {
    return confirmedExecution(input, creator);
  }

  private JsonNode confirmedExecution(JsonNode input, Actor operator) {
    var saved = shipment();
    assertFalse(saved.has("externalDifference"));
    assertEquals("JUSHUITAN_CONFIRMED", saved.at("/executionApproval/source").asText());
    assertEquals("CONFIRMED", saved.at("/executionApproval/status").asText());
    assertEquals(input.path("id"), saved.at("/executionApproval/changeId"));
    assertEquals(1, saved.path("externalChanges").size());
    assertEquals(input.path("id"), saved.at("/externalChanges/0/id"));
    assertEquals("CONFIRMED", saved.at("/externalChanges/0/status").asText());
    assertEquals(operator.name(), saved.at("/externalChanges/0/confirmedBy").asText());
    var state = db.state(false);
    assertEquals(8, state.path("revision").asInt());
    var order = state.at("/orders/0");
    assertEquals(original.at("/orders/0/items"), order.path("items"));
    assertEquals(original.at("/orders/0/total"), order.path("total"));
    assertEquals(original.at("/orders/0/paid"), order.path("paid"));
    assertTrue(ApprovedCreditExecution.trusted(saved, order));
    var execution = BusinessService.receiptExecutionView(db, order);
    assertEquals(saved.path("executionApproval"), execution.path("executionApproval"));
    assertEquals(0, execution.path("total").decimalValue()
        .compareTo(ApprovedCreditExecution.receiptTotals(db, Map.of("o1", order)).get("o1")));
    assertNoExternalWrites();
    return execution;
  }

  private ArrayNode pendingOutbound(String sku, int qty) {
    var outbounds = mapper.createArrayNode();
    outbounds.addObject().put("io_id", 456).put("o_id", 123).put("status", "OuterConfirming")
        .putArray("items").addObject().put("sku_id", sku).put("qty", qty);
    return outbounds;
  }

  private ShipmentChangeProposalTest replacement(ArrayNode outbounds) throws Exception {
    var fixture = reportedChange(outbounds);
    original.withArray("products").add(original.at("/products/0").<ObjectNode>deepCopy()
        .put("id", "p2").put("jstSku", "SKU-2").put("model", "蓝色"));
    db.state(original);
    fixture.observed.put("status", "Delivering");
    var oldLine = (ObjectNode) fixture.observed.at("/items/0");
    var newLine = oldLine.deepCopy().put("oi_id", 1002).put("sku_id", "SKU-2").put("item_status", "Normal");
    oldLine.put("oi_id", 1001).put("item_status", "Replaced").put("sku_type", "normal").put("qty", 0).put("amount", 0);
    fixture.observed.withArray("items").add(newLine);
    return fixture;
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void creatorConfirmsSamePriceReplacementOnceWithNoOrMatchingPendingOutbound(boolean hasOutbound) throws Exception {
    var outbounds = hasOutbound ? pendingOutbound("SKU-2", 10) : mapper.createArrayNode();
    var fixture = replacement(outbounds);
    var synced = service.sync("o1", creator);
    assertEquals("ACCEPTED", synced.path("status").asText());
    assertTrue(synced.path("shipments").isEmpty());
    assertEquals(outbounds, synced.at("/lastExternalObservation/outbounds"));
    var diff = synced.path("externalDifference");
    assertEquals("CONTENT", diff.path("kind").asText(), diff.toString());
    assertTrue(diff.path("coreChanged").asBoolean());
    assertEquals("0", diff.path("difference").asText());
    assertEquals("SKU-1", diff.at("/before/items/0/sku_id").asText());
    assertEquals(1, diff.at("/after/items").size());
    assertEquals("SKU-2", diff.at("/after/items/0/sku_id").asText());
    assertTrue(diff.path("canSubmitForOrder").asBoolean());
    assertEquals("JST_CONFIRM", diff.path("approvalMode").asText(), diff.path("creditApprovalMessage").asText());
    assertFalse(synced.has("effectiveOrder"));
    assertEquals(original, db.state(false));

    var input = confirmation(synced);
    service.confirmExternal("o1", input, creator);
    var first = shipment().path("executionApproval");
    service.confirmExternal("o1", input, creator);
    var checked = service.sync("o1");
    assertTrue(checked.path("externalReadVerified").asBoolean(), checked.path("syncError").asText());
    assertEquals("ACCEPTED", checked.path("status").asText());
    var saved = shipment();
    assertEquals(first, saved.path("executionApproval"));
    assertEquals(fixture.observed.path("items"), saved.at("/externalTimeline/0/observation/orders/0/items"));
    assertEquals(outbounds, saved.at("/lastExternalObservation/outbounds"));
    assertEquals(fixture.shipment.path("snapshot"), saved.path("snapshot"));
    assertEquals(1, saved.at("/request/items").size());
    assertEquals("SKU-2", saved.at("/request/items/0/sku_id").asText());
    var execution = confirmedExecution(input);
    assertEquals(1, execution.path("items").size());
    assertEquals("p2", execution.at("/items/0/product").asText());
    assertEquals(10, execution.at("/items/0/qty").asInt());
    assertEquals(100, execution.at("/items/0/price").asInt());
    assertEquals(1000, execution.path("total").asInt());
    assertEquals(0, execution.path("paid").asInt());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
  }

  @Test void refreshReplacesAnOldInvalidObservationWithSixteenActiveLinesAndNoFalseShipment() throws Exception {
    var outs = pendingOutbound("SKU-2", 8);
    var fixture = replacement(outs);
    var order = (ObjectNode) original.at("/orders/0");
    var request = (ObjectNode) fixture.shipment.path("request");
    order.put("total", 12473);
    request.put("pay_amount", 12473);
    fixture.observed.put("pay_amount", 12473);
    ((ObjectNode) order.at("/items/0")).put("qty", 8).put("price", 239);
    ((ObjectNode) request.at("/items/0")).put("qty", 8).put("price", 239).put("amount", 1912);
    ((ObjectNode) fixture.observed.at("/items/0")).put("price", 239);
    ((ObjectNode) fixture.observed.at("/items/1")).put("qty", 8).put("price", 239).put("amount", 1912);
    for (int i = 0; i < 15; i++) {
      String sku = "SAME-" + i;
      int price = i == 0 ? 761 : 700;
      original.withArray("products").add(original.at("/products/0").<ObjectNode>deepCopy()
          .put("id", "product-" + i).put("jstSku", sku));
      order.withArray("items").addObject().put("product", "product-" + i).put("qty", 1).put("price", price);
      var line = request.withArray("items").addObject().put("sku_id", sku).put("qty", 1).put("price", price).put("amount", price);
      fixture.observed.withArray("items").add(line.deepCopy());
      ((ArrayNode) outs.at("/0/items")).add(line.deepCopy());
    }
    db.state(original);
    fixture.shipment.set("snapshot", order.deepCopy());
    fixture.shipment.putObject("externalDifference").put("id", "old").put("fingerprint", "invalid")
        .put("kind", "INVALID").put("status", "BLOCKED");
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(fixture.shipment));
    var old = service.list(creator).getFirst().path("externalDifference");
    assertEquals("JST_REVIEW", old.path("approvalMode").asText());
    assertFalse(old.path("canSubmitForOrder").asBoolean());
    var view = service.sync("o1", creator);
    assertEquals("SUPERSEDED", view.at("/externalChanges/0/status").asText());
    assertEquals("JST_CONFIRM", view.at("/externalDifference/approvalMode").asText());
    assertEquals(17, view.at("/lastExternalObservation/orders/0/items").size());
    assertEquals(16, view.at("/externalDifference/after/items").size());
    assertEquals("0", view.at("/externalDifference/difference").asText());
    var confirmed = service.confirmExternal("o1", confirmation(view), creator);
    assertEquals("CONFIRMED", confirmed.at("/externalChanges/1/status").asText());
    assertEquals("ACCEPTED", confirmed.path("status").asText());
    assertEquals("Delivering", confirmed.path("nativeStatus").asText());
    assertEquals(16, confirmed.at("/effectiveOrder/items").size());
    assertEquals(12473, confirmed.at("/effectiveOrder/total").asInt());
    assertFalse(service.sync("o1", creator).has("externalDifference"));
    assertTrue(ApprovedCreditExecution.trusted(shipment(), db.state(false).at("/orders/0")));
    assertNoExternalWrites();
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void creatorCannotConfirmReplacementWithDifferentOutboundSkuOrQuantity(boolean wrongSku) throws Exception {
    replacement(wrongSku ? pendingOutbound("SKU-1", 10) : pendingOutbound("SKU-2", 9));
    var synced = service.sync("o1", creator);
    assertNotEquals("JST_CONFIRM", synced.at("/externalDifference/approvalMode").asText());
    assertThrows(ApiException.class, () -> service.confirmExternal("o1", confirmation(synced), creator));
    assertEquals(original, db.state(false));
    assertTrue(shipment().has("externalDifference"));
    assertFalse(shipment().has("effectiveOrder"));
    assertNoExternalWrites();
  }

  private JsonNode existingReceipt(int amount) {
    ((ObjectNode) original.at("/orders/0")).put("paid", amount);
    db.state(original);
    var receipt = db.object().put("id", "prior-receipt").put("order", "o1").put("customerId", "c1").put("amount", amount);
    db.receipt(receipt);
    return receipt;
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void creatorOrAdminCanConfirmUpdatedPricesQuantityFreightAndDiscountWithoutChangingReceipts(boolean asAdmin) throws Exception {
    var fixture = reportedChange(mapper.createArrayNode());
    var receipt = existingReceipt(200);
    ((ObjectNode) fixture.observed.at("/items/0")).put("qty", 12).put("price", 90.50).put("amount", 1086);
    fixture.observed.put("freight", 20).put("free_amount", 5).put("pay_amount", 1101);
    var synced = service.sync("o1", creator);
    assertEquals("JST_CONFIRM", synced.at("/externalDifference/approvalMode").asText());
    assertTrue(synced.at("/externalDifference/canSubmitForOrder").asBoolean());
    var input = confirmation(synced);
    var operator = asAdmin ? new Actor("admin", "管理员", creator.permissions()) : creator;
    var finance = new Actor("finance", "财务", Set.of("business.read","business.write","order.approve","payment.write","system.manage"));
    assertFalse(service.list(finance).getFirst().at("/externalDifference/canSubmitForOrder").asBoolean());
    assertEquals(403, assertThrows(ApiException.class, () -> service.confirmExternal("o1", input, finance)).status());
    assertEquals(original, db.state(false));
    assertFalse(shipment().has("effectiveOrder"));
    var difference = service.list(operator).getFirst().path("externalDifference");
    assertTrue(difference.path("canSubmitForOrder").asBoolean());
    assertEquals(!asAdmin, difference.path("isOrderSubmitter").asBoolean());
    service.confirmExternal("o1", input, operator);
    service.confirmExternal("o1", input, operator);
    var execution = confirmedExecution(input, operator);
    var audits = db.documents("audit",true,500).stream().map(row -> row.path("details"))
        .filter(detail -> "ORDER_EXECUTION_CHANGE".equals(detail.path("type").asText())).toList();
    assertEquals(1, audits.size());
    var audit = audits.getFirst();
    assertEquals(operator.name(), audit.path("operator").asText());
    assertEquals(asAdmin ? "ADMIN" : "ORDER_CREATOR", audit.path("confirmedAs").asText());
    assertEquals(creator.name(), audit.path("submitterAccount").asText());
    assertEquals(creator.name(), OrderSubmitter.load(db, List.of("o1")).get("o1").account());
    assertEquals(12, execution.at("/items/0/qty").asInt());
    assertEquals(90.50, execution.at("/items/0/price").asDouble());
    assertEquals(20, execution.path("freight").asInt());
    assertEquals(5, execution.path("freeAmount").asInt());
    assertEquals(1101, execution.path("total").asInt());
    assertEquals(200, execution.path("paid").asInt());
    assertEquals(List.of(receipt), db.documents("receipts", false, 0));
    var order = db.state(false).at("/orders/0");
    var forged = (ObjectNode) shipment();
    forged.withObject("executionApproval").put("changeId", "EXT-unrelated");
    assertFalse(ApprovedCreditExecution.trusted(forged, order));
    forged = (ObjectNode) shipment();
    forged.withObject("effectiveOrder").put("total", 1200);
    assertFalse(ApprovedCreditExecution.trusted(forged, order));
    forged = (ObjectNode) shipment();
    forged.remove("externalChanges");
    assertFalse(ApprovedCreditExecution.trusted(forged, order));
  }

  @Test void amountBelowCollectedRequiresFinanceAndCannotOverwriteCashOrExecution() throws Exception {
    var fixture = reportedChange(mapper.createArrayNode());
    var receipt = existingReceipt(950);
    ((ObjectNode) fixture.observed.at("/items/0")).put("qty", 9).put("amount", 900);
    fixture.observed.put("pay_amount", 900);
    var synced = service.sync("o1", creator);
    var diff = synced.path("externalDifference");
    assertEquals("JST_REVIEW", diff.path("approvalMode").asText(), diff.toString());
    assertTrue(diff.path("financeReview").asBoolean());
    assertTrue(diff.path("creditApprovalMessage").asText().contains("超收 ¥50"));
    assertTrue(diff.path("creditApprovalMessage").asText().contains("财务"));
    assertThrows(ApiException.class, () -> service.confirmExternal("o1", confirmation(synced), creator));
    assertEquals(original, db.state(false));
    assertEquals(List.of(receipt), db.documents("receipts", false, 0));
    assertFalse(shipment().has("effectiveOrder"));
    assertFalse(shipment().has("executionApproval"));
    assertTrue(shipment().has("externalDifference"));
    assertNoExternalWrites();
  }

  @Test void anotherErpEditWithSameTotalInvalidatesTheCreatorsOldConfirmation() throws Exception {
    var fixture = reportedChange(mapper.createArrayNode());
    var line = (ObjectNode) fixture.observed.at("/items/0");
    line.put("price", 110).put("amount", 1100);
    fixture.observed.put("pay_amount", 1100);
    var initial = service.sync("o1", creator);
    assertEquals("JST_CONFIRM", initial.at("/externalDifference/approvalMode").asText());
    var stale = confirmation(initial);
    line.put("qty", 11).put("price", 100);
    assertThrows(ApiException.class, () -> service.confirmExternal("o1", stale, creator));
    assertEquals(original, db.state(false));
    assertFalse(shipment().has("effectiveOrder"));
    var current = service.sync("o1", creator);
    var fresh = confirmation(current);
    assertNotEquals(stale.path("fingerprint"), fresh.path("fingerprint"));
    assertNotEquals(stale.path("id"), fresh.path("id"));
    service.confirmExternal("o1", fresh, creator);
    var saved = shipment();
    assertEquals(fresh.path("id"), saved.at("/executionApproval/changeId"));
    assertEquals(11, saved.at("/effectiveOrder/items/0/qty").asInt());
    assertEquals(100, saved.at("/effectiveOrder/items/0/price").asInt());
    assertTrue(ApprovedCreditExecution.trusted(saved, db.state(false).at("/orders/0")));
    assertEquals(8, db.state(false).path("revision").asInt());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    assertNoExternalWrites();
  }

  @Test void freightConfirmationKeepsEarlierFeishuExecutionAndUsesTheNewReceivable() throws Exception {
    apply(service);
    var prior = (ObjectNode) shipment();
    var order = db.state(false).at("/orders/0");
    assertEquals("FEISHU_EXTERNAL_CHANGE", prior.at("/executionApproval/source").asText());
    assertTrue(ApprovedCreditExecution.trusted(prior, order));
    assertEquals(1020, BusinessService.receiptExecutionView(db, order).path("total").asInt());

    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    fixture.shipment = prior.deepCopy();
    fixture.observed.setAll((ObjectNode) prior.path("request"));
    fixture.observed.put("freight", 35).put("pay_amount", 1035);
    approvalPoller = prepareChangeApproval(fixture, creator, changeClient, mapper.createArrayNode());
    registerCreator();
    var synced = service.sync("o1", creator);
    assertEquals("JST_CONFIRM", synced.at("/externalDifference/approvalMode").asText());
    assertEquals("15", synced.at("/externalDifference/difference").asText());
    var input = confirmation(synced);
    service.confirmExternal("o1", input, creator);
    var saved = shipment();
    assertFalse(saved.has("externalDifference"));
    assertEquals(2, saved.path("externalChanges").size());
    assertEquals(prior.at("/externalChanges/0"), saved.at("/externalChanges/0"));
    assertEquals(input.path("id"), saved.at("/externalChanges/1/id"));
    assertEquals("JUSHUITAN_CONFIRMED", saved.at("/executionApproval/source").asText());
    assertTrue(ApprovedCreditExecution.trusted(saved, order));
    assertEquals(1035, BusinessService.receiptExecutionView(db, order).path("total").asInt());
    assertEquals(9, db.state(false).path("revision").asInt());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    assertNoNewApprovalOrErpWrite();
  }

  @Test void fullyPaidOrderUsesActualAdditionalReceiptAndSupportsAnotherErpChange() throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    var originalOrder = (ObjectNode) original.at("/orders/0");
    originalOrder.remove("approvalDraft");
    var firstReceipt = existingReceipt(1000);
    fixture.shipment.remove("creditFulfillment");
    fixture.shipment.set("snapshot", originalOrder.deepCopy());
    approvalPoller = prepareChangeApproval(fixture, creator, changeClient, mapper.createArrayNode());
    registerCreator();
    var line = (ObjectNode) fixture.observed.at("/items/0");
    line.put("price", 110).put("amount", 1100);
    fixture.observed.put("pay_amount", 1100);
    var first = service.sync("o1", creator);
    assertEquals("JST_CONFIRM", first.at("/externalDifference/approvalMode").asText());
    assertTrue(first.at("/externalDifference/canSubmitForOrder").asBoolean());
    service.confirmExternal("o1", confirmation(first), creator);
    var state = (ObjectNode) db.state(false);
    var order = (ObjectNode) state.at("/orders/0");
    var prior = (ObjectNode) shipment();
    assertTrue(ApprovedCreditExecution.trusted(prior, order));
    assertThrows(ApiException.class, () -> ShipmentChangeProposal.currentOrder(state, prior));
    var execution = BusinessService.receiptExecutionView(db, order);
    assertEquals(1100, execution.path("total").asInt());
    assertEquals(1000, execution.path("paid").asInt());
    assertEquals(List.of(firstReceipt), db.documents("receipts", false, 0));

    // Simulate the subsequent approved receipt, leaving the frozen execution unchanged.
    var supplement = db.object().put("id", "later-payment").put("order", "o1").put("customerId", "c1").put("amount", 100);
    db.receipt(supplement);
    order.put("paid", 1100);
    state.put("revision", state.path("revision").asInt() + 1);
    db.state(state);
    execution = BusinessService.receiptExecutionView(db, db.state(false).at("/orders/0"));
    assertEquals(1100, execution.path("paid").asInt());
    assertEquals(1100, execution.path("total").asInt());
    assertEquals(prior.path("executionApproval"), execution.path("executionApproval"));
    assertEquals(1100, ShipmentChangeProposal.currentOrder(state, prior).path("paid").asInt());

    line.put("price", 120).put("amount", 1200);
    fixture.observed.put("pay_amount", 1200);
    var next = service.sync("o1", creator);
    assertEquals("JST_CONFIRM", next.at("/externalDifference/approvalMode").asText(),
        next.at("/externalDifference/creditApprovalMessage").asText());
    assertEquals("100", next.at("/externalDifference/difference").asText());
    service.confirmExternal("o1", confirmation(next), creator);
    var saved = shipment();
    var current = db.state(false).at("/orders/0");
    assertTrue(ApprovedCreditExecution.trusted(saved, current));
    assertEquals(2, saved.path("externalChanges").size());
    assertEquals(prior.at("/externalChanges/0"), saved.at("/externalChanges/0"));
    assertEquals(next.at("/externalDifference/id"), saved.at("/executionApproval/changeId"));
    assertEquals(1000, current.path("total").asInt());
    assertEquals(1100, current.path("paid").asInt());
    execution = BusinessService.receiptExecutionView(db, current);
    assertEquals(1200, execution.path("total").asInt());
    assertEquals(1100, execution.path("paid").asInt());
    assertEquals(List.of(firstReceipt, supplement), db.documents("receipts", false, 0));
    assertNoExternalWrites();
  }

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void pendingReceiptOrExistingChangeApprovalBlocksAnAlreadyPreviewedConfirmation(boolean receipt) throws Exception {
    var fixture = reportedChange(mapper.createArrayNode());
    fixture.observed.put("freight", 20).put("pay_amount", 1020);
    var preview = service.sync("o1", creator);
    assertEquals("JST_CONFIRM", preview.at("/externalDifference/approvalMode").asText());
    var input = confirmation(preview);
    var pending = db.object().put("id", "pending").put("status", "PENDING");
    if (receipt) {
      pending.putArray("allocations").addObject().put("orderId", "o1").put("amount", 100);
      jdbc.update("INSERT INTO feishu_receipt_approvals(id,status,payload) VALUES('pending','PENDING',?)", db.encode(pending));
    } else {
      var saved = (ObjectNode) shipment();
      pending.put("orderId", "o1").put("instanceCode", "in-flight").put("applicationStatus", "PENDING")
          .put("approvalMode", "EXECUTION").put("changeId", input.path("id").asText())
          .put("fingerprint", input.path("fingerprint").asText());
      saved.set("externalApproval", pending);
      jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(saved));
    }
    assertThrows(ApiException.class, () -> service.confirmExternal("o1", input, creator));
    var blocked = shipment();
    assertEquals(original, db.state(false));
    assertEquals(fixture.shipment.path("request"), blocked.path("request"));
    assertEquals(input.path("id"), blocked.at("/externalDifference/id"));
    assertFalse(blocked.has("effectiveOrder"));
    assertFalse(blocked.has("executionApproval"));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    if (receipt) assertEquals(pending,
        db.parse(jdbc.queryForObject("SELECT payload FROM feishu_receipt_approvals WHERE id='pending'", String.class)));
    else assertEquals(pending, blocked.path("externalApproval"));
    verifyNoInteractions(changeClient);
    verify(client, never()).upload(any());
    verify(client, never()).mutate(anyString(), anyString(), any());
  }

  private void assertCreditEditHistory(Actor requester, boolean applied) {
    var business = new BusinessService(db, mock(AssetService.class));
    var reader = new Actor("reader", "销售", Set.of("business.read"));
    var entries = (List<?>) business.orderHistory("o1", reader).get("entries");
    int requests = 0, executions = 0;
    for (var entry : entries) {
      var detail = ((JsonNode) entry).path("details");
      for (String sensitive : List.of("openId","open_id","form","formOptions","baselineBefore","observation","receiver_mobile","recipientPhone"))
        assertNull(detail.findValue(sensitive), "unexpected private field " + sensitive);
      assertFalse(detail.toString().contains("ou_" + requester.name()));
      var stage = detail.path("stage").asText();
      var type = detail.path("type").asText();
      if ("REQUESTED".equals(stage)) {
        assertEquals("JST_EXTERNAL_CHANGE_APPROVAL", type);
        requests++;
      } else if ("ORDER_EXECUTION_CHANGE".equals(type) || "CONFIRMED".equals(stage)) {
        assertEquals("ORDER_EXECUTION_CHANGE", type);
        assertEquals("CONFIRMED", stage);
        assertEquals(1, requests);
        executions++;
      } else continue;
      assertEquals("o1", detail.path("orderId").asText());
      assertEquals(requester.name(), detail.path("requestedBy").asText());
      assertEquals("管理员".equals(requester.role()) ? "ADMIN" : "ORDER_CREATOR", detail.path("confirmedAs").asText());
      assertEquals("sales", detail.path("submitterAccount").asText());
      assertEquals("客户加购", detail.path("reason").asText());
      assertTrue(detail.path("changes").isArray());
      JsonNode items = null;
      for (var change : detail.path("changes")) if ("items".equals(change.path("field").asText())) {
        assertNull(items, "duplicate items change for " + stage);
        items = change;
      }
      assertNotNull(items, "missing items change for " + stage);
      assertEquals(10, items.at("/before/0/qty").asInt());
      assertEquals(12, items.at("/after/0/qty").asInt());
    }
    assertEquals(1, requests);
    assertEquals(applied ? 1 : 0, executions);
  }

  private FeishuExternalChangeApprovalService queueCreditEdit(ShipmentChangeProposalTest fixture, Actor requester,
      FeishuApprovalClient feishu) throws Exception {
    var edits = prepareChangeApproval(fixture, requester, feishu, mapper.createArrayNode());
    registerCreator();
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('',?,?)", "ou_" + requester.name(), requester.name());
    var input = db.object().put("version", "version-1").put("confirmed", true).put("reason", "客户加购").put("freight", 20);
    input.putArray("items").addObject().put("product", "p1").put("qty", 12).put("price", "90.50");
    var queued = edits.submitOrderEdit("o1", input, requester).path("externalApproval");
    assertEquals("QUEUED", queued.path("status").asText());
    assertEquals(requester.name(), shipment().at("/externalApproval/requestedBy").asText());
    assertEquals("管理员".equals(requester.role()) ? "ADMIN" : "ORDER_CREATOR", shipment().at("/externalApproval/confirmedAs").asText());
    assertEquals("ou_" + requester.name(), shipment().at("/externalApproval/openId").asText());
    assertEquals("sales", OrderSubmitter.load(db,List.of("o1")).get("o1").account());
    assertEquals(1000, queued.at("/beforeOrder/total").asInt());
    assertEquals(1106, queued.at("/proposedOrder/total").asInt());
    assertFalse(queued.has("action")); assertFalse(queued.has("uuid"));
    assertEquals(queued.path("id"), edits.submitOrderEdit("o1", input, requester).at("/externalApproval/id"));
    assertCreditEditHistory(requester, false);
    edits.sendQueued("o1");
    return edits;
  }

  @Test void rejectedAdminEditDoesNotRecordAnExecutionOnRepeatedSync() throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    var requester = new Actor("admin","管理员",Set.of("business.read","business.write","system.manage"));
    var edits = queueCreditEdit(fixture, requester, changeClient);
    decidePending(changeClient, requester, "REJECTED");
    assertEquals("REJECTED", edits.sync("o1", requester).at("/externalApproval/status").asText());
    edits.sync("o1", requester);
    assertCreditEditHistory(requester, false);
    assertEquals(original, db.state(false));
    assertFalse(shipment().has("effectiveOrder"));
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void crmCreditEditWaitsForMatchingErpTermsThenAppliesOnceWithoutReupload(boolean admin) throws Exception {
    var fixture = new ShipmentChangeProposalTest(); fixture.setup();
    var requester = admin ? new Actor("admin","管理员",Set.of("business.read","business.write","system.manage")) : creator;
    var feishu = mock(FeishuApprovalClient.class);
    String originalApproval = jdbc.queryForObject("SELECT payload FROM feishu_order_approvals", String.class);
    var edits = queueCreditEdit(fixture, requester, feishu);
    decidePending(feishu, requester, "APPROVED");
    var waiting = edits.sync("o1", requester).path("externalApproval");
    assertEquals("APPLY_BLOCKED", waiting.path("applicationStatus").asText(), waiting.toString());
    assertTrue(waiting.path("applicationMessage").asText().contains("聚水潭"));
    assertEquals(original, db.state(false)); assertFalse(shipment().has("effectiveOrder"));
    // Same total, wrong lines. The original approval must not authorize them or an unreviewed recipient edit.
    fixture.observed.put("pay_amount", 1106).put("freight", 20);
    var line = (ObjectNode) fixture.observed.at("/items/0");
    line.put("qty", 6).put("price", 181).put("amount", 1086);
    assertEquals("APPLY_BLOCKED", edits.sync("o1", requester).at("/externalApproval/applicationStatus").asText());
    line.put("qty", 12).put("price", 90.5);
    fixture.observed.put("receiver_name", "其他人");
    assertEquals("APPLY_BLOCKED", edits.sync("o1", requester).at("/externalApproval/applicationStatus").asText());
    assertCreditEditHistory(requester, false);
    assertEquals(original, db.state(false)); assertFalse(shipment().has("effectiveOrder"));
    fixture.observed.put("receiver_name", "原收货人");
    var applied = edits.sync("o1", requester);
    assertEquals("APPLIED", applied.at("/externalApproval/applicationStatus").asText(), applied.path("externalApproval").toString());
    var logs = db.documents("audit",true,500);
    for (String stage : List.of("DECISION","APPLICATION","CONFIRMED"))
      assertEquals(1,logs.stream().filter(e -> stage.equals(e.at("/details/stage").asText())).count(),stage);
    assertCreditEditHistory(requester, true);
    edits.sync("o1", requester);
    assertCreditEditHistory(requester, true);
    var state = db.state(false); var order = state.at("/orders/0");
    assertEquals(8, state.path("revision").asInt());
    assertEquals(1000, order.path("total").asInt()); assertEquals(0, order.path("paid").asInt());
    assertEquals(originalApproval, jdbc.queryForObject("SELECT payload FROM feishu_order_approvals", String.class));
    assertTrue(ApprovedCreditExecution.trusted(shipment(), order));
    assertEquals(1106, BusinessService.receiptExecutionView(db, order).path("total").asInt());
    assertEquals(12, applied.at("/effectiveOrder/items/0/qty").asInt());
    assertEquals(20, applied.at("/effectiveOrder/freight").asInt());
    assertEquals("ACCEPTED", service.sync("o1").path("status").asText(), "未出库，变更后的数量不能作为零处理");
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    assertFalse(shipment().has("externalDifference"));
    verify(feishu, times(1)).create(anyString(), anyString(), anyString(), any());
    verify(client, never()).upload(any());
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void crmNotesAndTermsApplyIndependentlyWithoutChangingPaymentOrOriginalApproval(boolean credit) throws Exception {
    var state = FeishuApprovalFixtures.state();
    ((ObjectNode)state.at("/products/0")).put("jstEnvironment","sandbox");
    var order = FeishuApprovalFixtures.order().put("status","已批准").put("paid",7);
    if (credit) order.set("approvalDraft", new JushuitanCreditPushPolicyTest().order().path("approvalDraft"));
    state.withArray("orders").add(order);
    jdbc.update("DELETE FROM jst_shipments");
    jdbc.update("UPDATE state SET payload=? WHERE id=1",db.encode(state));
    jdbc.update("INSERT INTO users(name,role,salt,password) VALUES('author','销售','','')");
    registerCreator("author");
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('author','销售员')");
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('app','ou_author','author')");
    var originalApproval = (ObjectNode)approval.path("originalApprovalSnapshot");
    originalApproval.put("openId","ou_original").set("orderSnapshot",order.deepCopy().put("status","审批中"));
    if (credit) {
      JushuitanCreditPushPolicy.markSubmission(originalApproval,order,state.path("products"),"sandbox");
      var task = JushuitanCreditPushPolicy.intentForSubmission(originalApproval,originalApproval.path("orderSnapshot"),
          originalApproval.path("creditPushProducts"),"sandbox");
      jdbc.update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES('o1',?)",db.encode(task));
    }
    jdbc.update("UPDATE feishu_order_approvals SET payload=? WHERE order_id='o1'",db.encode(originalApproval));
    var sales = new Actor("author","销售",Set.of("business.read","business.write"));
    var feishu = mock(FeishuApprovalClient.class);
    when(feishu.appId()).thenReturn("app"); when(feishu.identityReady()).thenReturn(true);
    when(feishu.ready("销售订单")).thenReturn(true); when(feishu.approvalCode("销售订单")).thenReturn("sales-template");
    when(feishu.definition("sales-template")).thenReturn(FeishuApprovalFixtures.definition());
    when(feishu.create(eq("sales-template"),eq("ou_author"),anyString(),any(ArrayNode.class))).thenReturn("notes-instance");
    var business = new BusinessService(db,mock(AssetService.class));
    var auth = mock(AuthService.class); when(auth.permissions("销售")).thenReturn(sales.permissions());
    var scope = mock(OrderScopeService.class); when(scope.resolve(anyString(),anyString(),anyString())).thenReturn(ShopScope.unrestricted());
    var editor = new OrderEditorService(db,business,mock(FeishuSalesApprovalService.class),service,manager);
    var notes = new FeishuOrderNotesApprovalService(db,editor,business,auth,scope,feishu,mapper,manager,mock(AsyncTaskExecutor.class));
    var request = db.object().put("confirmed",true).put("requestId","notes-fixture-12345").put("reason","客户要求补充").put("note","确认的新备注")
        .put("baseOrderEtag",editor.notesContext(order,false).etag());
    request.putArray("attachments");
    var queued = notes.submit("o1",request,sales);
    assertEquals("QUEUED",queued.path("status").asText());
    assertEquals(queued.path("id"),notes.submit("o1",request,sales).path("id"));
    notes.sendQueued("o1"); notes.sendQueued("o1");
    var current = db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_notes_approvals",String.class));
    assertEquals("PENDING",current.path("status").asText(),current.path("message").asText());
    var instance = db.object().put("instance_code","notes-instance").put("uuid",current.path("uuid").asText())
        .put("approval_code","sales-template").put("open_id","ou_author").put("status","PENDING")
        .put("form",current.path("form").toString());
    instance.putArray("task_list").addObject().put("id","task").put("node_id","node").put("node_name","经理")
        .put("open_id","ou_manager").put("status","PENDING");
    when(feishu.instance("notes-instance")).thenReturn(instance);
    when(feishu.userNames(anySet())).thenReturn(Map.of("ou_manager","审批人"));
    assertEquals("审批人",notes.flow("o1",sales).at("/nodes/0/tasks/0/name").asText());
    assertEquals(state,db.state(false));
    instance.put("status","APPROVED");
    assertEquals("APPLIED",notes.sync("o1",sales).path("applicationStatus").asText());
    notes.sync("o1",sales);
    var applied=db.state(false);
    assertEquals(2,applied.path("revision").asInt());assertEquals("确认的新备注",applied.at("/orders/0/note").asText());
    assertEquals(7,applied.at("/orders/0/paid").asInt());assertEquals(24,applied.at("/orders/0/total").asInt());
    assertEquals(originalApproval,db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals",String.class)));
    assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
    verify(feishu,times(1)).create(anyString(),anyString(),anyString(),any());verifyNoInteractions(client);

    // The two types share a queue, but have independent status, snapshots and history.
    when(feishu.create(eq("sales-template"),eq("ou_author"),anyString(),any(ArrayNode.class))).thenReturn("edit-instance");
    var edit = db.object().put("confirmed",true).put("requestId","edit-fixture-12345").put("reason","追加商品")
        .put("baseOrderEtag",editor.changeContext(applied.at("/orders/0"),false,true).etag()).put("freight",2);
    edit.putArray("items").addObject().put("product","p1").put("qty",3).put("price","12.555");
    var editId = notes.submitEdit("o1",edit,sales).path("id");
    assertEquals(editId,notes.submitEdit("o1",edit,sales).path("id"));
    assertFalse(notes.get("o1",sales).path("canSubmit").asBoolean());
    assertEquals("notes-instance",notes.get("o1",sales).path("instanceCode").asText());
    notes.sendQueued("o1");
    var pending = db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_notes_approvals WHERE id=?",String.class,editId.asText()));
    when(feishu.instance("edit-instance")).thenReturn(instance.deepCopy().put("instance_code","edit-instance")
        .put("uuid",pending.path("uuid").asText()).put("form",pending.path("form").toString()));
    assertEquals(applied,db.state(false));
    notes.pollPending();
    assertEquals("APPLIED",notes.syncEdit("o1",sales).path("applicationStatus").asText());
    assertTrue(notes.get("o1",sales).path("hasOrderEdits").asBoolean());
    var page = new OrderListService(db,business,service).list(1,20,
        new OrderListService.Filters("","销售订单","","","","","",""),sales);
    assertEquals("订单修改已生效",page.at("/rows/0/editApproval").asText());
    assertEquals("备注变更已生效",page.at("/rows/0/notesApproval").asText());
    assertEquals(3,db.state(false).path("revision").asInt());
    assertEquals(39.67,db.state(false).at("/orders/0/total").asDouble());
    assertEquals(7,db.state(false).at("/orders/0/paid").asInt());
    assertEquals("确认的新备注",db.state(false).at("/orders/0/note").asText());
    assertEquals(originalApproval,db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals",String.class)));
    assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM receipts",Integer.class));
    if (credit) {
      var task = db.parse(jdbc.queryForObject("SELECT payload FROM jst_credit_pushes WHERE order_id='o1'",String.class));
      assertEquals(39.67,task.at("/orderSnapshot/total").asDouble());
      assertEquals("订单备注",task.at("/orderSnapshot/note").asText());
      assertEquals(editId,task.path("orderEditApprovalId"));
      assertTrue(notes.getEdit("o1",sales).path("canSubmit").asBoolean());
    }
    verify(feishu,times(2)).create(anyString(),anyString(),anyString(),any());verifyNoInteractions(client);
  }

  @ParameterizedTest @CsvSource({"false,false","false,true","true,false","true,true"})
  void directConfirmationCommitsTermsAndOriginalUnsentTaskExactlyOnce(boolean credit, boolean byAdmin) throws Exception {
    var state = FeishuApprovalFixtures.state();
    ((ObjectNode) state.at("/products/0")).put("jstEnvironment", "sandbox");
    var order = FeishuApprovalFixtures.order().put("status", "已批准").put("paid", 7);
    if (credit) order.set("approvalDraft", new JushuitanCreditPushPolicyTest().order().path("approvalDraft"));
    state.withArray("orders").add(order);
    jdbc.update("DELETE FROM jst_shipments");
    jdbc.update("UPDATE state SET payload=? WHERE id=1", db.encode(state));
    registerCreator("author");
    var originalApproval = (ObjectNode) approval.path("originalApprovalSnapshot");
    originalApproval.set("orderSnapshot", order.deepCopy().put("status", "审批中"));
    if (credit) {
      JushuitanCreditPushPolicy.markSubmission(originalApproval, order, state.path("products"), "sandbox");
      var task = JushuitanCreditPushPolicy.intentForSubmission(originalApproval, originalApproval.path("orderSnapshot"),
          originalApproval.path("creditPushProducts"), "sandbox");
      task.put("status", "BLOCKED").put("nextAttemptAt", Long.MAX_VALUE);
      jdbc.update("INSERT INTO jst_credit_pushes(order_id,payload) VALUES('o1',?)", db.encode(task));
    }
    jdbc.update("UPDATE feishu_order_approvals SET payload=? WHERE order_id='o1'", db.encode(originalApproval));
    var author = new Actor("author", "销售", Set.of("business.read", "business.write"));
    var feishu = mock(FeishuApprovalClient.class);
    var business = new BusinessService(db, mock(AssetService.class));
    var editor = new OrderEditorService(db, business, mock(FeishuSalesApprovalService.class), service, manager);
    var notes = new FeishuOrderNotesApprovalService(db, editor, business, mock(AuthService.class),
        mock(OrderScopeService.class), feishu, mapper, manager, mock(AsyncTaskExecutor.class));
    var edits = new OrderEditConfirmationService(db, editor, notes, service, mapper, manager, "sandbox");
    var admin = new Actor("admin", "管理员", author.permissions());
    var actor = byAdmin ? admin : author;
    var other = new Actor(order.path("owner").asText(), "销售", actor.permissions());
    var initial = edits.get("o1", author);
    assertTrue(initial.path("canConfirm").asBoolean());
    assertEquals(credit, initial.path("willPush").asBoolean());
    var adminView = edits.get("o1", admin);
    assertTrue(adminView.path("canSubmit").asBoolean());
    assertTrue(adminView.path("canConfirm").asBoolean());
    assertEquals("UNSENT", adminView.path("mode").asText());
    assertEquals(403, assertThrows(ApiException.class, () -> edits.get("o1", other)).status());
    var draft = OrderEditorService.project(adminView, List.of("baseOrderEtag", "version"))
        .put("confirmed", true).put("requestId", "admin-draft-123456")
        .put("intent", "DRAFT").put("reason", "客户变更数量").put("freight", 2);
    draft.putArray("items").addObject().put("product", "p1").put("qty", 3).put("price", "12.555");
    var direct = draft.deepCopy().put("intent", "CONFIRM").put("requestId", "order-confirmation-12345");
    assertEquals(403, assertThrows(ApiException.class, () -> edits.submit("o1", draft, author)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> edits.submit("o1", direct, other)).status());
    assertThrows(ApiException.class, () -> edits.submit("o1", direct.deepCopy().put("intent","OTHER"), admin));
    assertEquals("DRAFT", edits.submit("o1", draft, admin).path("status").asText());
    assertEquals("DRAFT", edits.submit("o1", draft, admin).path("status").asText());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM order_edit_confirmations WHERE status='DRAFT'", Integer.class));
    assertEquals(state, db.state(false));
    assertEquals(409, assertThrows(ApiException.class, () -> edits.submit("o1", direct, actor)).status());
    var current = edits.get("o1", actor);
    assertEquals("admin", current.path("requestedBy").asText());
    assertFalse(current.path("proposalId").asText().isBlank());
    assertEquals(39.67, current.at("/proposedOrder/total").asDouble());
    ObjectNode request = direct.deepCopy().setAll(OrderEditorService.project(current, List.of("version", "proposalId")));
    assertThrows(ApiException.class, () -> edits.submit("o1", request.deepCopy().put("confirmed", false), actor));
    assertThrows(ApiException.class, () -> edits.submit("o1", request.deepCopy().put("paid", 0), actor));
    new TransactionTemplate(manager).executeWithoutResult(s -> {
      edits.submit("o1", request, actor);
      s.setRollbackOnly();
    });
    assertEquals(state, db.state(false));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM order_edit_confirmations WHERE status='DRAFT'", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM feishu_order_notes_approvals", Integer.class));
    var gate = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var jobs = List.of(edits, edits).stream().map(n -> pool.submit(() -> {
        gate.await();
        return n.submit("o1", request, actor);
      })).toList();
      gate.countDown();
      for (var job : jobs) assertEquals("CONFIRMED", job.get(15, TimeUnit.SECONDS).path("status").asText());
    }
    assertEquals("CONFIRMED", edits.submit("o1", request, actor).path("status").asText());
    assertEquals(409, assertThrows(ApiException.class, () -> edits.submit("o1", request.deepCopy().put("freight", 8), actor)).status());
    assertFalse(edits.get("o1", actor).has("proposalId"));
    notes.pollPending();
    var result = notes.getEdit("o1", actor);
    assertEquals("CONFIRMED", result.path("status").asText());
    assertEquals(byAdmin ? "ADMIN" : "ORDER_CREATOR", result.path("confirmedAs").asText());
    assertTrue(result.path("canConfirm").asBoolean(), result.toString());
    assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM order_edit_confirmations WHERE status='SUPERSEDED' AND actor_name='admin'", Integer.class));
    var ledger = db.parse(jdbc.queryForObject("SELECT payload FROM order_edit_confirmations WHERE status='CONFIRMED' AND actor_name=?", String.class, actor.name()));
    assertEquals("author", ledger.path("submitterAccount").asText());
    assertEquals(actor.role(), ledger.path("operatorRole").asText());
    assertEquals(actor.name(), ledger.path("operator").asText());
    assertEquals(result.path("confirmedAs"), ledger.path("confirmedAs"));
    assertEquals(current.path("proposalId"), ledger.path("proposalId"));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM feishu_order_notes_approvals WHERE status='CONFIRMED' AND instance_code IS NULL", Integer.class));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    assertEquals(originalApproval, db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals", String.class)));
    assertEquals(2, db.state(false).path("revision").asInt());
    assertEquals(39.67, db.state(false).at("/orders/0/total").asDouble());
    assertEquals(7, db.state(false).at("/orders/0/paid").asInt());
    if (credit) {
      var task = db.parse(jdbc.queryForObject("SELECT payload FROM jst_credit_pushes WHERE order_id='o1'", String.class));
      var previous = db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_notes_approvals", String.class))
          .path("previousCreditPush");
      assertEquals("BLOCKED", previous.path("status").asText());
      assertEquals(previous.path("soId"), task.path("soId"));
      assertEquals(previous.path("submissionId"), task.path("submissionId"));
      assertEquals(39.67, task.at("/orderSnapshot/total").asDouble());
      assertEquals("QUEUED", task.path("status").asText());
      assertEquals(0, task.path("nextAttemptAt").asLong());
    } else assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM jst_credit_pushes", Integer.class));
    verifyNoInteractions(feishu, client);
  }
}
