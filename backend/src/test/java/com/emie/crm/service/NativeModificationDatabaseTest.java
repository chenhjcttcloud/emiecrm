package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

/** The only network connection is to the disposable approval fixture. Both external clients are mocks. */
@EnabledIfEnvironmentVariable(named = "CRM_EXTERNAL_APPROVAL_DB_TEST", matches = "1")
@Timeout(45)
class NativeModificationDatabaseTest {
  private static final String ADDRESS = "/open/jushuitan/orderaddress/update";
  private static final String REMARK = "/open/jushuitan/order/remark/upload";
  private static final String SANDBOX = "【CRM沙箱测试，禁止实际发货】";
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor actor = new Actor("sales", "销售员", Set.of("business.read", "business.write", "order.approve"));
  private final FeishuApprovalClient feishu = mock(FeishuApprovalClient.class);
  private final JushuitanClient gateway = mock(JushuitanClient.class);
  private final ArrayNode currentOuts = mapper.createArrayNode(), archivedOuts = mapper.createArrayNode();
  private JdbcTemplate jdbc;
  private CrmRepository db;
  private FeishuSalesApprovalService service;
  private ObjectNode upstream, edit, search;
  private ArrayNode modified;
  private boolean failExecutionAudit;

  @BeforeEach void setup() throws Exception {
    String options = "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000";
    var admin = new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://emiecrm-receipt-fixture:3306/mysql" + options, "root", "fixture-only"));
    admin.execute("CREATE DATABASE IF NOT EXISTS emiecrm_external_approval_test CHARACTER SET utf8mb4");
    var source = new DriverManagerDataSource("jdbc:mysql://emiecrm-receipt-fixture:3306/emiecrm_external_approval_test" + options, "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals("emiecrm_external_approval_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : jdbc.queryForList("SHOW TABLES", String.class)) {
      assertTrue(table.matches("[a-z][a-z0-9_]*"));
      jdbc.update("DELETE FROM `" + table + "`");
    }
    var manager = new DataSourceTransactionManager(source);
    db = new CrmRepository(jdbc, mapper) {
      @Override public void audit(String user, String action, JsonNode detail) {
        if (failExecutionAudit && "ORDER_EXECUTION_CHANGE".equals(detail.path("type").asText()))
          throw new IllegalStateException("fixture audit failure");
        super.audit(user, action, detail);
      }
    };
    var fixture = new ExternalCreditChangeTest();
    fixture.setup();
    var shipment = fixture.record;
    shipment.remove("externalDifference");
    shipment.put("approvalUuid", "original-uuid").put("nativeStatus", "WaitFConfirm").put("updatedAt", CrmRepository.now());
    upstream = shipment.withObject("request").put("remark", SANDBOX + "原备注").deepCopy()
        .put("o_id", 123).put("status", "WaitFConfirm");
    long start = System.currentTimeMillis() - 600_000;
    var original = db.object().put("orderId", "o1").put("orderType", "销售订单").put("status", "APPROVED")
        .put("instanceCode", "original").put("approvalCode", "sales").put("openId", "ou_sales")
        .put("uuid", "original-uuid").put("createdAt", Instant.ofEpochMilli(start).toString());
    original.set("orderSnapshot", fixture.order.deepCopy());
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,?)", db.encode(fixture.state));
    jdbc.update("INSERT INTO jst_shipments(order_id,payload) VALUES('o1',?)", db.encode(shipment));
    jdbc.update("INSERT INTO feishu_order_approvals(order_id,status,instance_code,payload) VALUES('o1','APPROVED','original',?)", db.encode(original));

    var form = NativeModificationFormTest.form(fixture.order, fixture.state.path("products"));
    modified = form.deepCopy();
    var instance = db.object().put("instance_code", "original").put("approval_code", "sales").put("open_id", "ou_sales")
        .put("uuid", "original-uuid").put("status", "APPROVED").put("serial_number", "202601010001")
        .put("start_time", start).put("end_time", start + 10_000).put("form", form.toString());
    edit = instance.deepCopy().put("instance_code", "edit").put("modified_instance_code", "original")
        .put("uuid", "").put("start_time", start + 20_000).put("end_time", start + 30_000);
    when(feishu.identityReady()).thenReturn(true);
    when(feishu.instance("original")).thenReturn(instance);
    when(feishu.instance("edit")).thenAnswer(call -> edit.deepCopy().put("form", modified.toString()));
    search = db.object().put("serial_id", "202601010001").put("status", "approved").put("code", "edit");
    when(feishu.searchInstances(eq("sales"), eq("ou_sales"), anyLong(), anyLong())).thenReturn(List.of(search));
    when(gateway.configured()).thenReturn(true);
    when(gateway.changesEnabled()).thenReturn(true);
    when(gateway.query(eq("/open/orders/single/query"), any())).thenAnswer(call ->
        response("orders", mapper.createArrayNode().add(upstream.deepCopy())));
    when(gateway.query(eq("/open/orders/out/simple/query"), any())).thenAnswer(call ->
        response("datas", call.getArgument(1, JsonNode.class).path("archive").asBoolean() ? archivedOuts : currentOuts));
    var jst = new JushuitanService(db, gateway, mapper, manager, "sandbox");
    service = new FeishuSalesApprovalService(db, feishu, mapper, manager,
        new BusinessService(db, mock(AssetService.class)), mock(AsyncTaskExecutor.class), jst);
  }

  private JsonNode response(String field, ArrayNode rows) {
    var result = db.object().put("code", 0);
    result.putObject("data").set(field, rows);
    return result;
  }

  private JsonNode shipment() {
    return db.parse(jdbc.queryForObject("SELECT payload FROM jst_shipments WHERE order_id='o1'", String.class));
  }

  private JsonNode approval() {
    return db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals WHERE order_id='o1'", String.class));
  }

  private ObjectNode field(String name) {
    for (var widget : modified) if (name.equals(widget.path("name").asText())) return (ObjectNode) widget;
    throw new AssertionError("Missing form field " + name);
  }

  private void updatePrice(int price) {
    for (String name : List.of("订单总金额", "应付金额")) field(name).put("value", price * 10);
    for (var cell : field("商品清单").at("/value/0")) {
      if ("单价".equals(cell.path("name").asText())) ((ObjectNode) cell).put("value", price);
      if ("小计".equals(cell.path("name").asText())) ((ObjectNode) cell).put("value", price * 10);
    }
    upstream.put("pay_amount", price * 10);
    ((ObjectNode) upstream.at("/items/0")).put("price", price).put("amount", price * 10);
  }

  private void assertAppliedOnce(int expected) {
    var state = db.state(false);
    var order = state.at("/orders/0");
    var shipment = shipment();
    var original = approval();
    assertEquals("APPROVED", original.path("status").asText());
    assertEquals("original", original.path("instanceCode").asText());
    assertEquals(1000, original.at("/orderSnapshot/total").asInt());
    assertEquals("APPLIED", original.at("/nativeModification/applicationStatus").asText(), original.path("nativeModification")::toString);
    assertEquals(8, state.path("revision").asInt());
    assertEquals(1000, order.path("total").asInt());
    assertEquals(0, order.path("paid").asInt());
    assertEquals("原备注", order.path("note").asText());
    assertEquals("测试路1号", order.at("/approvalDraft/recipientAddress").asText());
    assertEquals(expected, shipment.at("/effectiveOrder/total").asInt());
    assertEquals(expected, BusinessService.receiptExecutionView(db, order).path("total").asInt());
    assertEquals("FEISHU_NATIVE_MODIFICATION", shipment.at("/executionApproval/source").asText());
    assertEquals("edit", shipment.at("/executionApproval/instanceCode").asText());
    assertTrue(ApprovedCreditExecution.trusted(shipment, order));
    assertEquals(1, java.util.stream.StreamSupport.stream(shipment.path("externalChanges").spliterator(), false)
        .filter(entry -> "CONFIRMED".equals(entry.path("status").asText())).count());
    assertEquals(1, jdbc.queryForObject("""
        SELECT COUNT(*) FROM audit
        WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.details.type'))='ORDER_EXECUTION_CHANGE'
          AND JSON_UNQUOTE(JSON_EXTRACT(payload,'$.details.source'))='FEISHU_NATIVE_MODIFICATION'
        """, Integer.class));
    assertFalse(shipment.hasNonNull("externalDifference"));
    assertFalse(shipment.hasNonNull("externalApproval"));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    verify(gateway, never()).upload(any());
    verify(feishu, never()).create(any(), any(), any(), any());
  }

  @Test void pollDiscoversApprovedPriceChangeWithoutAnExistingDifferenceAndManualSyncIsIdempotent() {
    updatePrice(102);
    service.pollModifications();
    assertAppliedOnce(1020);
    assertEquals(102, shipment().at("/effectiveOrder/items/0/price").asInt());
    var marker = shipment().path("executionApproval");
    var synced = service.sync("o1", actor);
    assertEquals("APPLIED", synced.at("/nativeModification/applicationStatus").asText());
    assertEquals(marker, shipment().path("executionApproval"));
    assertAppliedOnce(1020);
    verify(gateway, never()).mutate(any(), any(), any());
  }

  @Test void pendingIsDisplayOnlyUntilTheSameInstanceIsConfirmedApproved() {
    updatePrice(102);
    var stateBefore = db.state(false);
    var shipmentBefore = shipment();
    long approved = edit.path("end_time").asLong();
    edit.put("status", "PENDING").remove("end_time");
    search.put("status", "pending");
    service.pollModifications();
    var saved = approval();
    var pending = saved.path("nativeModificationPending");
    assertEquals("PENDING", pending.path("status").asText());
    assertEquals("edit", pending.path("instanceCode").asText());
    assertEquals("APPROVED", saved.path("status").asText());
    assertFalse(saved.has("nativeModification"));
    assertEquals(pending, service.list(actor).getFirst().path("nativeModificationPending"));
    assertEquals(pending, service.sync("o1", actor).path("nativeModificationPending"));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit", Integer.class));
    assertEquals(stateBefore, db.state(false));
    assertEquals(shipmentBefore, shipment());
    verify(gateway, never()).query(any(), any());
    verify(gateway, never()).mutate(any(), any(), any());

    // The list can be stale or empty. Only the saved, independently verified instance can resolve it.
    when(feishu.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of());
    edit.put("status", "UNKNOWN");
    assertThrows(ApiException.class, () -> service.sync("o1", actor));
    assertEquals(saved, approval());
    edit.put("status", "APPROVED").put("end_time", approved);
    service.pollModifications();
    assertFalse(approval().has("nativeModificationPending"));
    assertAppliedOnce(1020);
  }

  @ParameterizedTest @ValueSource(strings = {"REJECTED", "CANCELED", "DELETED"})
  void stoppedSecondEditOnlyRemovesItsOwnNoticeAndNeverAppliesAnOlderChange(String status) {
    updatePrice(102);
    if ("REJECTED".equals(status)) {
      // A pending second edit must not implicitly apply a previously unprocessed approval.
      service.sync("o1", new Actor("reader", "只读", Set.of("business.read")));
      assertEquals("REVIEW", approval().at("/nativeModification/applicationStatus").asText());
    } else {
      service.sync("o1", actor);
      assertAppliedOnce(1020);
    }
    var previous = approval().path("nativeModification");
    var stateBefore = db.state(false);
    var shipmentBefore = shipment();
    var newer = edit.deepCopy().put("instance_code", "next").put("modified_instance_code", "edit")
        .put("status", "PENDING").put("start_time", edit.path("end_time").asLong() + 10_000).put("end_time", 0);
    when(feishu.instance("next")).thenReturn(newer);
    var next = search.deepCopy().put("code", "next").put("status", "pending");
    when(feishu.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(search, next));
    clearInvocations(gateway);
    var result = service.sync("o1", actor);
    assertEquals("next", result.at("/nativeModificationPending/instanceCode").asText());
    assertEquals(previous, result.path("nativeModification"));
    assertEquals(stateBefore, db.state(false));
    assertEquals(shipmentBefore, shipment());

    // Discovery is disabled, but the bounded pending queue still has to observe the terminal result.
    ReflectionTestUtils.setField(service, "jstReadOnly", true);
    when(feishu.searchInstances(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(search));
    service.pollModifications();
    assertEquals("next", approval().at("/nativeModificationPending/instanceCode").asText());
    newer.put("status", status).put("end_time", newer.path("start_time").asLong() + 1_000);
    service.pollModifications();
    assertFalse(approval().has("nativeModificationPending"));
    assertEquals("APPROVED", approval().path("status").asText());
    assertEquals(previous, approval().path("nativeModification"));
    assertEquals(stateBefore, db.state(false));
    assertEquals(shipmentBefore, shipment());
    verify(gateway, never()).query(any(), any());
    verify(gateway, never()).mutate(any(), any(), any());
  }

  @Test void knownPendingWithoutAShipmentIsPolledOnlyInItsOwnEnvironment() {
    jdbc.update("DELETE FROM jst_shipments WHERE order_id='o1'");
    var saved = (ObjectNode) approval();
    saved.put("creditPushEnvironment", "sandbox");
    jdbc.update("UPDATE feishu_order_approvals SET payload=? WHERE order_id='o1'", db.encode(saved));
    search.put("status", "pending");
    edit.put("status", "PENDING").put("end_time", 0);
    service.sync("o1", actor);
    assertTrue(approval().has("nativeModificationPending"));
    edit.put("status", "REJECTED").put("end_time", edit.path("start_time").asLong() + 1000);
    ReflectionTestUtils.setField(service, "jstEnvironment", "production");
    service.pollModifications();
    assertTrue(approval().has("nativeModificationPending"));
    ReflectionTestUtils.setField(service, "jstEnvironment", "sandbox");
    service.pollModifications();
    assertFalse(approval().has("nativeModificationPending"));
    assertFalse(approval().has("nativeModification"));
    verify(gateway, never()).query(any(), any());
  }

  @Test void changedPriceWaitsForErpAndConvergesWithoutCancellingOrCreatingAnotherOrder() {
    var unchanged = upstream.deepCopy();
    updatePrice(102);
    var matching = upstream;
    upstream = unchanged;
    var first = service.sync("o1", actor);
    assertEquals("REVIEW", first.at("/nativeModification/applicationStatus").asText(), first::toString);
    assertFalse(shipment().hasNonNull("effectiveOrder"));
    assertEquals(7, db.state(false).path("revision").asInt());
    upstream = matching;
    service.sync("o1", actor);
    assertAppliedOnce(1020);
    verify(gateway, never()).mutate(any(), any(), any());
  }

  @Test void freightMustBeItemizedByErpAndNeverBecomesCashOrMerchandise() {
    field("订单总金额").put("value", 1020);
    field("应付金额").put("value", 1020);
    var first = service.sync("o1", actor);
    assertEquals("REVIEW", first.at("/nativeModification/applicationStatus").asText());
    assertFalse(shipment().hasNonNull("effectiveOrder"));
    upstream.put("pay_amount", 1020).put("freight", 30).put("free_amount", 10);
    var ambiguous = service.sync("o1", actor);
    assertEquals("REVIEW", ambiguous.at("/nativeModification/applicationStatus").asText());
    upstream.put("freight", 20).put("free_amount", 0);
    service.pollModifications();
    assertAppliedOnce(1020);
    assertEquals(2, shipment().path("externalChanges").size());
    assertEquals("SUPERSEDED", shipment().at("/externalChanges/0/status").asText());
    assertEquals(shipment().at("/externalChanges/1/id"), shipment().at("/externalChanges/0/supersededBy"));
    assertEquals(20, shipment().at("/effectiveOrder/freight").asInt());
    assertEquals(100, shipment().at("/effectiveOrder/items/0/price").asInt());
    assertEquals(1, shipment().at("/effectiveOrder/items").size());
    verify(gateway, never()).mutate(any(), any(), any());
  }

  @Test void aPartialPaymentRemainsUnchangedAndTheNewTotalIsCollectible() {
    updatePrice(102);
    var state = (ObjectNode) db.state(false);
    ((ObjectNode) state.at("/orders/0")).put("paid", 300);
    db.state(state);
    jdbc.update("INSERT INTO receipts(id,payload) VALUES ('r1',?)",
        db.encode(db.object().put("orderId", "o1").put("amount", 300).put("id", "r1")));
    service.sync("o1", actor);
    var order = db.state(false).at("/orders/0");
    var view = BusinessService.receiptExecutionView(db, order);
    assertEquals(300, view.path("paid").asInt());
    assertEquals(720, view.path("total").asInt() - view.path("paid").asInt());
    assertEquals(1020, ApprovedCreditExecution.receiptTotals(db, java.util.Map.of("o1", order)).get("o1").intValueExact());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    assertEquals(300, jdbc.queryForObject("SELECT JSON_EXTRACT(payload,'$.amount') FROM receipts WHERE id='r1'", Integer.class));
  }

  @Test void concurrentDeliveryAndSubsequentPollingCommitExactlyOneReceivable() throws Exception {
    updatePrice(102);
    var start = new CountDownLatch(1);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var one = threads.submit(() -> { start.await(); return service.sync("o1", actor); });
      var two = threads.submit(() -> { start.await(); return service.sync("o1", actor); });
      start.countDown();
      one.get(15, TimeUnit.SECONDS);
      two.get(15, TimeUnit.SECONDS);
    }
    service.pollModifications();
    assertAppliedOnce(1020);
    var saved = (ObjectNode) shipment();
    var order = db.state(false).at("/orders/0");
    for (String reason : List.of("total", "freight", "approval", "items", "duplicate")) {
      var invalid = saved.deepCopy();
      var change = (ObjectNode) invalid.at("/externalChanges/0");
      switch (reason) {
        case "total" -> {
          invalid.withObject("executionApproval").put("total", 1200);
          change.withObject("approval").put("total", 1200);
        }
        case "freight" -> change.withObject("after").put("freight", "1");
        case "approval" -> change.withObject("approval").put("serialNumber", "different");
        case "items" -> ((ObjectNode) invalid.at("/effectiveOrder/items/0")).put("price", 100);
        case "duplicate" -> invalid.withArray("externalChanges").add(change.deepCopy());
      }
      assertFalse(ApprovedCreditExecution.trusted(invalid, order), reason);
    }
  }

  @ParameterizedTest @ValueSource(strings = {"reader", "readonly", "inactive", "invalid", "externalApproval",
      "gatewayDisabled", "masked", "remarkMissing", "addressAndRemark", "oldWarehouseNote"})
  void noUnapprovedOrAmbiguousWarehouseMutation(String reason) {
    field("收货地址").put("value", "北京市朝阳区测试路2号");
    var record = (ObjectNode) shipment();
    switch (reason) {
      case "readonly" -> ReflectionTestUtils.setField(service, "jstReadOnly", true);
      case "inactive" -> ReflectionTestUtils.setField(service, "nativeSyncSince", Instant.now().toString());
      case "invalid" -> ReflectionTestUtils.setField(service, "nativeSyncSince", "unconfigured");
      case "externalApproval" -> record.putObject("externalApproval").put("status", "PENDING");
      case "gatewayDisabled" -> when(gateway.changesEnabled()).thenReturn(false);
      case "masked" -> upstream.put("receiver_mobile", "138****0000");
      case "remarkMissing" -> upstream.remove("remark");
      case "addressAndRemark" -> field("备注").put("value", field("备注").path("value").asText() + "第二处修改");
      case "oldWarehouseNote" -> {
        upstream.put("remark", "仓库单独修改");
        record.withObject("request").put("remark", "仓库单独修改");
      }
    }
    jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(record));
    var reader = new Actor("reader", "查看人", Set.of("business.read"));
    service.sync("o1", reason.equals("reader") ? reader : actor);
    assertEquals("REVIEW", approval().at("/nativeModification/applicationStatus").asText());
    assertEquals(7, db.state(false).path("revision").asInt());
    assertFalse(shipment().hasNonNull("effectiveOrder"));
    verify(gateway, never()).mutate(any(), any(), any());
    verify(gateway, never()).upload(any());
  }

  @Test void cancelledOrderAfterTimeoutLeavesSyncingAndNeedsReview() {
    field("收货地址").put("value", "北京市朝阳区测试路2号");
    when(gateway.mutate(anyString(), eq(ADDRESS), any())).thenAnswer(call -> {
      upstream.put("status", "Cancelled");
      throw new ApiException(503, "fixture timeout");
    });
    for (int i = 0; i < 2; i++) {
      var result = service.sync("o1", actor);
      assertEquals("REVIEW", result.at("/nativeModification/applicationStatus").asText());
      assertTrue(result.at("/nativeModification/message").asText().contains("取消"));
      assertFalse(shipment().hasNonNull("effectiveOrder"));
    }
    verify(gateway, times(1)).mutate(any(), any(), any());
  }

  @Test void failedExecutionAuditRollsBackTheApprovalAndReceivableTogether() {
    updatePrice(102);
    failExecutionAudit = true;
    var before = db.state(false);
    var failure = assertThrows(IllegalStateException.class, () -> service.sync("o1", actor));
    assertEquals("fixture audit failure", failure.getMessage());
    assertEquals(before, db.state(false));
    assertNotEquals("APPLIED", approval().at("/nativeModification/applicationStatus").asText());
    assertFalse(shipment().hasNonNull("executionApproval"));
    assertFalse(shipment().hasNonNull("effectiveOrder"));
    assertEquals(0, shipment().path("externalChanges").size());
    failExecutionAudit = false;
    service.sync("o1", actor);
    assertAppliedOnce(1020);
  }

  @ParameterizedTest
  @ValueSource(strings = {"differentLines", "outbound", "archivedOutbound", "refund", "pendingReceipt", "wrongApproval"})
  void ambiguousOrBlockedEditCannotChangeTheExecutionOrSendAnErpWrite(String reason) {
    updatePrice(102);
    switch (reason) {
      case "differentLines" -> ((ObjectNode) upstream.at("/items/0")).put("price", 204).put("qty", 5);
      case "outbound", "archivedOutbound" -> (reason.equals("outbound") ? currentOuts : archivedOuts)
          .addObject().put("o_id", 123).put("io_id", 777).put("status", "Confirmed");
      case "refund" -> {
        updatePrice(98);
        var state = (ObjectNode) db.state(false);
        ((ObjectNode) state.at("/orders/0")).put("paid", 1000);
        db.state(state);
      }
      case "pendingReceipt" -> {
        var receipt = db.object().put("id", "pending").put("status", "PENDING");
        receipt.putArray("allocations").addObject().put("orderId", "o1").put("amount", 100);
        jdbc.update("INSERT INTO feishu_receipt_approvals(id,status,payload) VALUES('pending','PENDING',?)", db.encode(receipt));
      }
      case "wrongApproval" -> {
        var record = (ObjectNode) shipment();
        record.put("approvalUuid", "another-approval");
        jdbc.update("UPDATE jst_shipments SET payload=? WHERE order_id='o1'", db.encode(record));
      }
    }
    var before = db.state(false);
    var result = service.sync("o1", actor);
    assertEquals("REVIEW", result.at("/nativeModification/applicationStatus").asText(), result::toString);
    assertEquals(before, db.state(false));
    assertFalse(shipment().hasNonNull("effectiveOrder"));
    assertFalse(shipment().hasNonNull("executionApproval"));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM receipts", Integer.class));
    verify(gateway, never()).mutate(any(), any(), any());
    verify(gateway, never()).upload(any());
  }

  @ParameterizedTest @ValueSource(strings = {ADDRESS, REMARK})
  void singleFulfillmentEditUpdatesOnlyTheApprovedFieldsAndWaitsForReadback(String endpoint) {
    boolean address = ADDRESS.equals(endpoint);
    if (address) field("收货地址").put("value", "北京市朝阳区测试路2号");
    else field("备注").put("value", field("备注").path("value").asText().replace("原备注", "新备注"));
    when(gateway.mutate(anyString(), anyString(), any())).thenAnswer(call -> {
      assertEquals(endpoint, call.getArgument(1));
      var target = call.getArgument(2, ObjectNode.class);
      assertEquals(123, target.path("o_id").asLong());
      if (address) {
        assertEquals(1, target.path("shop_id").asLong());
        assertEquals("测试路2号", target.path("receiver_address").asText());
        assertFalse(target.has("remark"));
      } else {
        assertEquals(2, target.size());
        assertEquals(SANDBOX + "新备注", target.path("remark").asText());
      }
      assertFalse(shipment().hasNonNull("effectiveOrder"));
      upstream.setAll(target);
      return db.object().put("code", 0).put("issuccess", true);
    });
    service.sync("o1", actor);
    assertAppliedOnce(1000);
    var expected = address ? "测试路2号" : SANDBOX + "新备注";
    assertEquals(expected, shipment().path("request").path(address ? "receiver_address" : "remark").asText());
    service.sync("o1", actor);
    assertAppliedOnce(1000);
    verify(gateway, times(1)).mutate(any(), any(), any());
  }

  @Test void unknownAddressWriteCannotBeReissuedAndOnlyMatchingErpReadbackCompletesIt() {
    field("收货地址").put("value", "北京市朝阳区测试路2号");
    when(gateway.mutate(anyString(), eq(ADDRESS), any())).thenThrow(new ApiException(503, "fixture timeout"));
    for (int i = 0; i < 2; i++) {
      var result = service.sync("o1", actor);
      assertTrue(Set.of("SYNCING", "REVIEW").contains(result.at("/nativeModification/applicationStatus").asText()), result::toString);
      assertFalse(shipment().hasNonNull("effectiveOrder"));
      assertEquals(7, db.state(false).path("revision").asInt());
    }
    verify(gateway, times(1)).mutate(any(), any(), any());
    upstream.put("receiver_address", "测试路2号");
    service.sync("o1", actor);
    assertAppliedOnce(1000);
    verify(gateway, times(1)).mutate(any(), any(), any());
  }
}
