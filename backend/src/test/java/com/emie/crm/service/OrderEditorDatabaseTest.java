package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfEnvironmentVariable(named="CRM_ORDER_EDITOR_DB_TEST", matches="1")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(60)
class OrderEditorDatabaseTest {
  private static final String DATABASE = "emiecrm_order_editor_test";
  private static final String URL = "jdbc:mysql://emiecrm-order-editor-fixture:3306/" + DATABASE
      + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000";
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor writer = new Actor("sales", "销售", Set.of("business.read", "business.write", "order.approve", "payment.write"));
  private final Actor overseas = new Actor(writer.name(), writer.role(), writer.permissions(), true);
  private final Queue<Runnable> workers = new ConcurrentLinkedQueue<>();
  private final AtomicInteger lockingReads = new AtomicInteger();
  private JdbcTemplate jdbc;
  private DriverManagerDataSource source;
  private CrmRepository db;
  private BusinessService business;
  private DataSourceTransactionManager manager;
  private FeishuApprovalClient client;
  private FeishuSalesApprovalService approval;
  private AsyncTaskExecutor executor;
  private OrderEditorService editor;

  @BeforeEach void fixture() throws Exception {
    source = new DriverManagerDataSource(URL, "root", "fixture-only"); jdbc = new JdbcTemplate(source);
    assertEquals(DATABASE, jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : jdbc.queryForList("SHOW TABLES", String.class)) {
      assertTrue(table.matches("[a-z][a-z0-9_]*")); jdbc.update("DELETE FROM `" + table + "`");
    }
    manager = new DataSourceTransactionManager(source); db = spy(new CrmRepository(jdbc, mapper));
    doAnswer(call -> { if (call.getArgument(0, Boolean.class)) lockingReads.incrementAndGet(); return call.callRealMethod(); }).when(db).state(anyBoolean());
    business = new BusinessService(db, mock(AssetService.class));
    client = mock(FeishuApprovalClient.class); when(client.identityReady()).thenReturn(true);
    when(client.ready(anyString())).thenReturn(true); when(client.enabled(anyString())).thenReturn(true);
    when(client.appId()).thenReturn("fixture-app"); when(client.approvalCode(anyString())).thenReturn("fixture-template");
    when(client.definition(anyString())).thenReturn(FeishuApprovalFixtures.definition());
    when(client.create(anyString(), anyString(), anyString(), any(ArrayNode.class))).thenReturn("fixture-instance");
    executor = mock(AsyncTaskExecutor.class);
    doAnswer(call -> { workers.add(call.getArgument(0)); return null; }).when(executor).execute(any(Runnable.class));
    approval = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, null, mock(OverseasTaxTransferService.class));
    var jst = new JushuitanService(db, mock(JushuitanClient.class), mapper, manager, "sandbox");
    editor = new OrderEditorService(db, business, approval, jst, manager);
    var state = FeishuApprovalFixtures.state();
    ((ObjectNode) state.path("customers").get(0)).put("contact", "测试联系人").put("phone", "00000000000");
    ((ObjectNode) state.path("products").get(0)).put("price", 12).put("jstEnvironment", "sandbox");
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,?)", db.encode(state));
    jdbc.update("INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES('fixture-app','ou_sales','sales')");
    jdbc.update("INSERT INTO payment_methods(id,name,status) VALUES('fixture-bank','银行转账','启用')");
    workers.clear(); lockingReads.set(0);
  }

  private ObjectNode state() { return (ObjectNode) db.state(false); }
  private ObjectNode persisted(String id) { for (var order : state().path("orders")) if (id.equals(order.path("id").asText())) return (ObjectNode) order; throw new AssertionError(); }
  private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
  private String number(String request) { return new OrderNumberService(db, manager).reserve(request, writer).path("orderNumber").asText(); }
  private ObjectNode input(String id, String request, String type) throws Exception {
    var context = editor.context(state().path("orders").findValuesAsText("id").contains(id) ? id : null, writer);
    var order = context.path("order").isObject() ? (ObjectNode) context.path("order").deepCopy() : FeishuApprovalFixtures.order();
    order.put("id", id).put("type", type).put("status", "草稿");
    for (String field : List.of("approvalRequestId", "updated", "created", "paid", "source", "legacySource", "settlement")) order.remove(field);
    var body = mapper.createObjectNode().put("requestId", request); body.set("order", order);
    body.set("baseOrderEtag", context.path("orderEtag").deepCopy());
    var refs = body.putObject("references");
    refs.putObject("customer").put("id", "c1").put("etag", context.path("referenceEtags").path("customers").path("c1").asText());
    var products = refs.putArray("products");
    var ids = new HashSet<String>(); order.path("items").forEach(line -> ids.add(line.path("product").asText()));
    for (String product : ids) products.addObject().put("id", product).put("etag", context.path("referenceEtags").path("products").path(product).asText());
    return body;
  }

  private void modify(java.util.function.Consumer<ObjectNode> change) {
    new TransactionTemplate(manager).executeWithoutResult(s -> { var current = (ObjectNode) db.state(true); change.accept(current);
      current.put("revision", current.path("revision").asLong() + 1); db.state(current); });
  }

  @Test void firstSaveFixesTheCreatorEvenWhenSomeoneElseEditsTheDraft() throws Exception {
    String id = number("creator-number-00001");
    var draft = input(id, "creator-first-save-01", "销售订单");
    draft.withObject("order").put("owner", "销售甲");
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('sales','建单乙')");
    assertTrue(OrderSubmitter.load(db, List.of(id)).isEmpty());
    editor.draft(id, draft, writer);
    var colleague = new Actor("colleague", "销售", writer.permissions());
    var update = input(id, "creator-next-save-01", "销售订单");
    update.withObject("order").put("note", "另一人维护").put("submitterName", "代交丙");
    assertThrows(ApiException.class, () -> editor.draft(id, update, colleague));
    update.withObject("order").remove("submitterName");
    editor.draft(id, update, colleague);
    var ctx = editor.context(id, colleague);
    assertEquals("建单乙", ctx.path("submitterName").asText());
    assertFalse(ctx.path("order").has("submitterName"));
    assertEquals("销售甲", persisted(id).path("owner").asText());
    var list = new OrderListService(db, business, mock(JushuitanService.class));
    var page = list.list(1, 15, new OrderListService.Filters(id, "销售订单", "", "", "", "", "", "desc"), colleague);
    assertEquals("建单乙", page.at("/rows/0/submitterName").asText());
  }

  @Test void schemaRepeatPreservesTheLedgerAndBusinessDocument() throws Exception {
    String id = number("editor-number-schema-01"); var body = input(id, "editor-schema-draft-01", "销售订单"); editor.draft(id, body, writer);
    String before = db.encode(state()); new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    assertEquals(before, db.encode(state())); assertEquals(1, count("order_editor_requests"));
    assertEquals("ascii_bin", jdbc.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='order_editor_requests' AND COLUMN_NAME='request_id'", String.class));
  }

  @Test void contextNeverReturnsHistoryOrVolatileReferenceFields() throws Exception {
    modify(s -> { var old = FeishuApprovalFixturesOrder(); old.put("id", "old"); s.withArray("orders").add(old); });
    var context = editor.context("old", writer);
    assertTrue(context.path("editorContext").asBoolean()); assertTrue(context.path("displayOnly").asBoolean());
    assertFalse(context.has("orders")); assertFalse(context.path("customers").get(0).has("balance"));
    assertFalse(context.path("products").get(0).has("syncedAt")); assertTrue(context.path("referenceEtags").path("products").has("p1"));
    assertEquals("old", context.path("order").path("id").asText());
  }

  @Test void unchangedReferenceCatalogCanBeOmittedButAnUpdatedOrderAndProductAreReadFresh() throws Exception {
    modify(s -> s.withArray("orders").add(FeishuApprovalFixturesOrder().put("id","old").put("status","草稿")));
    var initial = editor.context("old",writer);
    String etag = initial.path("referencesEtag").asText();
    assertFalse(etag.isBlank());
    modify(s -> ((ObjectNode)s.path("orders").get(0)).put("note","latest note"));
    var compact = editor.context("old",etag,writer);
    assertTrue(compact.path("referencesUnchanged").asBoolean());
    assertEquals(etag,compact.path("referencesEtag").asText());
    for(String key:List.of("customers","products","referenceEtags"))assertFalse(compact.has(key));
    assertEquals("latest note",compact.at("/order/note").asText());
    assertNotEquals(initial.path("orderEtag"),compact.path("orderEtag"));
    modify(s -> ((ObjectNode)s.path("products").get(0)).put("price","18.25"));
    var updated = editor.context("old",etag,writer);
    assertFalse(updated.path("referencesUnchanged").asBoolean());
    assertNotEquals(etag,updated.path("referencesEtag").asText());
    assertNotEquals(initial.at("/referenceEtags/products/p1"),updated.at("/referenceEtags/products/p1"));
  }

  private ObjectNode FeishuApprovalFixturesOrder() { try { return FeishuApprovalFixtures.order(); } catch (Exception impossible) { throw new AssertionError(impossible); } }

  @Test void oneLockedReadAndUnrelatedChangesPreserveLatestData() throws Exception {
    String id = number("editor-number-unrelated"); var body = input(id, "editor-unrelated-draft", "销售订单");
    modify(s -> { ((ObjectNode) s.path("products").get(0)).put("stock", 99).put("syncedAt", "later");
      s.withArray("customers").addObject().put("id", "c2").put("name", "另一个客户").put("balance", 0);
      s.withArray("orders").add(FeishuApprovalFixturesOrder().put("id", "unrelated").put("status", "草稿")); });
    lockingReads.set(0); var result = editor.draft(id, body, writer);
    assertEquals(1, lockingReads.get()); assertTrue(result.path("compact").asBoolean()); assertFalse(result.has("state"));
    assertFalse(result.has("customers")); assertEquals(2, state().path("orders").size());
    assertEquals(99, state().path("products").get(0).path("stock").asInt()); assertEquals(2, state().path("customers").size());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.details.type'))='CUSTOMER_CHANGE'", Integer.class));
  }

  @Test void committedReplayBeforeOldTokensReturnsCurrentViewWithoutWritingAgain() throws Exception {
    String id = number("editor-number-replay01"); var body = input(id, "editor-draft-replay01", "销售订单"); editor.draft(id, body, writer);
    modify(s -> ((ObjectNode) s.path("orders").get(0)).put("note", "后续已经修改"));
    long revision = state().path("revision").asLong(); int audits = count("audit");
    var result = editor.draft(id, body, writer);
    assertEquals("后续已经修改", result.path("order").path("note").asText());
    assertEquals(revision, state().path("revision").asLong()); assertEquals(audits, count("audit")); assertEquals(1, count("order_editor_requests"));
    assertTrue(editor.request(id, body.path("requestId").asText(), writer).path("found").asBoolean());
    body.withObject("order").put("note", "different request under same id");
    assertEquals(409, assertThrows(ApiException.class, () -> editor.draft(id, body, writer)).status());
    assertEquals(revision, state().path("revision").asLong());
  }

  @Test void relatedReferencesAndTargetChangesFailClosedWithoutConsumingTheReservation() throws Exception {
    for (String field : List.of("contact", "enabled", "price", "jstSku")) {
      String id = number("number-ref-change-" + field); var body = input(id, "request-ref-change-" + field, "销售订单");
      modify(s -> { var row = (ObjectNode) s.path(field.equals("contact") ? "customers" : "products").get(0);
        if (field.equals("enabled")) row.put(field, !row.path(field).asBoolean()); else row.put(field, field.equals("price") ? "13.00" : "changed"); });
      long revision = state().path("revision").asLong();
      assertEquals(409, assertThrows(ApiException.class, () -> editor.draft(id, body, writer)).status());
      assertEquals(revision, state().path("revision").asLong()); assertEquals(0, count("order_editor_requests"));
      assertFalse(jdbc.queryForObject("SELECT consumed FROM order_number_reservations WHERE order_number=?", Boolean.class, id));
    }
  }

  @Test void parallelSameDraftAppliesOnceAndDifferentOperationCannotReuseItsId() throws Exception {
    String id = number("editor-concurrent-number"); var body = input(id, "editor-concurrent-draft", "销售订单");
    var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
    try {
      var a = pool.submit(() -> { start.await(); return editor.draft(id, body, writer); });
      var b = pool.submit(() -> { start.await(); return editor.draft(id, body, writer); }); start.countDown();
      assertEquals(a.get(20, TimeUnit.SECONDS).path("order").path("id"), b.get(20, TimeUnit.SECONDS).path("order").path("id"));
    } finally { pool.shutdownNow(); }
    assertEquals(1, count("order_editor_requests")); assertEquals(1, state().path("orders").size()); assertEquals(2, state().path("revision").asInt());
    assertEquals(409, assertThrows(ApiException.class, () -> editor.submit(id, body, writer)).status());
    verify(client, never()).definition(anyString());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"SEPARATE", "PRODUCT", "ALLOCATED"})
  void shippingSurvivesDraftReloadApprovalAndThePersistedErpRequest(String mode) throws Exception {
    modify(state -> state.withArray("products").addObject().put("id", "freight-product").put("name", "运费链接-")
        .put("source", "jushuitan").put("enabled", true).put("jstSku", FreightMode.SKU).put("jstEnvironment", "sandbox"));
    var directory = mock(JushuitanService.class);
    when(directory.warehouses()).thenReturn(mapper.readTree("[{\"id\":5,\"name\":\"测试仓\"}]"));
    var approvals = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, directory);
    var editorWithWarehouse = new OrderEditorService(db, business, approvals, directory, manager);
    String id = number("editor-number-freight01");
    var draft = input(id, "editor-freight-draft01", "销售订单");
    draft.withObject("order").put("freight", 3.25).put("total", 27.25).put("freightMode", mode);
    editorWithWarehouse.draft(id, draft, writer);
    var body = input(id, "editor-freight-submit01", "销售订单");
    assertEquals(new BigDecimal("3.25"), body.at("/order/freight").decimalValue());
    assertEquals(mode, body.at("/order/freightMode").asText());
    var shipping = body.withObject("order").putObject("approvalDraft").put("creditFulfillment", true)
        .put("shopId", "15").put("shopName", "测试店铺").put("warehouseId", "5").put("warehouseName", "测试仓")
        .put("recipientName", "测试收件人").put("recipientPhone", "00000000000").put("recipientAddress", "广东省深圳市龙岗区测试路10号");
    body.set("approval", shipping.deepCopy());
    editorWithWarehouse.submit(id, body, writer);
    editorWithWarehouse.submit(id, body, writer);
    assertEquals(1, count("feishu_order_approvals")); assertEquals(1, count("jst_credit_pushes"));
    var approval = db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals", String.class));
    var task = db.parse(jdbc.queryForObject("SELECT payload FROM jst_credit_pushes", String.class));
    assertEquals("QUEUED", task.path("status").asText(), task.path("message").asText());
    assertEquals(new BigDecimal("3.25"), approval.at("/orderSnapshot/freight").decimalValue());
    assertEquals(mode, approval.at("/orderSnapshot/freightMode").asText());
    assertEquals(mode, task.at("/orderSnapshot/freightMode").asText());
    assertTrue(approval.path("form").toString().contains("运费：3.25"));
    var payload = JushuitanOrderMapper.buildSubmittedCredit(mapper, task.path("orderSnapshot"), task.path("products"),
        task.path("input"), task.path("soId").asText(), true);
    assertEquals("SEPARATE".equals(mode) ? 3.25 : 0, payload.path("freight").asDouble());
    assertEquals(new BigDecimal("27.25"), payload.path("pay_amount").decimalValue());
    assertEquals("ALLOCATED".equals(mode) ? 27.25 : 24, payload.at("/items/0/amount").asDouble());
    if ("PRODUCT".equals(mode)) {
      assertEquals(FreightMode.SKU, payload.at("/items/1/sku_id").asText());
      assertEquals(3.25, payload.at("/items/1/amount").asDouble());
    }
    assertEquals(0, persisted(id).path("paid").asInt()); assertEquals(0, count("receipts"));
    var changedMode = body.deepCopy(); changedMode.withObject("order").put("freightMode", "PRODUCT".equals(mode) ? "ALLOCATED" : "PRODUCT");
    assertEquals(409, assertThrows(ApiException.class, () -> editorWithWarehouse.submit(id, changedMode, writer)).status());
    var changed = body.deepCopy(); changed.withObject("order").put("freight", 0).put("total", 24);
    assertEquals(409, assertThrows(ApiException.class, () -> editorWithWarehouse.submit(id, changed, writer)).status());
  }

  @Test void shippingCanBeClearedOrRemovedWhenTheDraftChangesType() throws Exception {
    String id = number("editor-number-freight02");
    var draft = input(id, "editor-freight-draft02", "销售订单");
    draft.withObject("order").put("freight", 8).put("total", 32);
    editor.draft(id, draft, writer);
    var clear = input(id, "editor-freight-clear02", "销售订单");
    clear.withObject("order").put("freight", 0).put("total", 24);
    editor.draft(id, clear, writer);
    assertEquals(0, persisted(id).path("freight").asInt(-1));
    var again = input(id, "editor-freight-again02", "销售订单");
    again.withObject("order").put("freight", 7).put("total", 31);
    editor.draft(id, again, writer);
    var other = input(id, "editor-freight-other02", "海外提货单");
    other.withObject("order").put("total", 24).remove("freight");
    editor.draft(id, other, writer);
    assertFalse(persisted(id).has("freight"));
  }

  @Test void submissionDispatchRunsAfterTheTrueOutermostLedgerAndIntentCommit() throws Exception {
    String id = number("editor-number-submit01"); var body = input(id, "editor-submit-credit01", "销售订单");
    body.withObject("order").putObject("approvalDraft").put("creditFulfillment", true).put("shopId", "15").put("shopName", "测试店铺")
        .put("recipientName", "测试收件人").put("recipientPhone", "00000000000").put("recipientAddress", "广东省深圳市龙岗区测试路10号");
    body.putObject("approval");
    doAnswer(call -> {
      var independent = new JdbcTemplate(new DriverManagerDataSource(URL, "root", "fixture-only"));
      assertEquals(1, independent.queryForObject("SELECT COUNT(*) FROM order_editor_requests", Integer.class));
      assertEquals(1, independent.queryForObject("SELECT COUNT(*) FROM feishu_order_approvals", Integer.class));
      assertEquals(1, independent.queryForObject("SELECT COUNT(*) FROM jst_credit_pushes", Integer.class));
      assertEquals(2, independent.queryForObject("SELECT CAST(revision_value AS UNSIGNED) FROM state WHERE id=1", Integer.class));
      workers.add(call.getArgument(0)); return null;
    }).when(executor).execute(any(Runnable.class));
    lockingReads.set(0);
    new TransactionTemplate(manager).executeWithoutResult(s -> {
      var result = editor.submit(id, body, writer); assertEquals("QUEUED", result.path("approval").path("status").asText());
      assertEquals(0, workers.size()); verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
    });
    assertEquals(1, lockingReads.get()); assertEquals(1, workers.size());
    String uuid = jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.uuid')) FROM feishu_order_approvals", String.class);
    workers.remove().run(); verify(client).create(eq("fixture-template"), eq("ou_sales"), eq(uuid), any(ArrayNode.class));
    var repeated = editor.submit(id, body, writer); assertEquals("PENDING", repeated.path("approval").path("status").asText());
    assertEquals(1, count("order_editor_requests")); assertEquals(1, count("jst_credit_pushes"));
    verify(client, times(1)).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void failingLedgerInsertRollsBackOrderReservationAuditApprovalAndCreditIntent() throws Exception {
    String id = number("editor-number-rollback"); var body = input(id, "editor-submit-rollback", "销售订单");
    body.withObject("order").putObject("approvalDraft").put("creditFulfillment", true).put("shopId", "15")
        .put("recipientName", "测试收件人").put("recipientPhone", "00000000000").put("recipientAddress", "广东省深圳市龙岗区测试路10号");
    body.putObject("approval");
    jdbc.execute("CREATE TRIGGER fixture_editor_failure BEFORE INSERT ON order_editor_requests FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture rollback'");
    try { assertThrows(RuntimeException.class, () -> editor.submit(id, body, writer)); }
    finally { jdbc.execute("DROP TRIGGER fixture_editor_failure"); }
    assertEquals(1, state().path("revision").asInt()); assertEquals(0, state().path("orders").size());
    for (String table : List.of("order_editor_requests", "audit", "feishu_order_approvals", "jst_credit_pushes", "receipts")) assertEquals(0, count(table));
    assertFalse(jdbc.queryForObject("SELECT consumed FROM order_number_reservations WHERE order_number=?", Boolean.class, id));
    assertTrue(workers.isEmpty()); verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void outerRollbackNeverDispatchesAndExecutorRejectionLeavesDurableQueue() throws Exception {
    String id = number("editor-number-outer01"); var body = input(id, "editor-submit-outer01", "销售订单"); body.putObject("approval");
    new TransactionTemplate(manager).executeWithoutResult(s -> { editor.submit(id, body, writer); s.setRollbackOnly(); });
    assertTrue(workers.isEmpty()); assertEquals(0, count("order_editor_requests")); assertEquals(0, count("feishu_order_approvals"));
    doThrow(new org.springframework.core.task.TaskRejectedException("fixture executor unavailable")).when(executor).execute(any(Runnable.class));
    editor.submit(id, body, writer); assertEquals(1, count("order_editor_requests"));
    assertEquals("QUEUED", jdbc.queryForObject("SELECT status FROM feishu_order_approvals", String.class));
    verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void prepaymentAndSixDecimalItemsKeepOriginalValidationAndNeverPostCash() throws Exception {
    String id = number("editor-number-precision"); var body = input(id, "editor-draft-precision", "销售订单");
    ((ObjectNode) body.path("order").path("items").get(0)).put("qty", "1.234567").put("price", "8.765432");
    body.withObject("order").put("total", new BigDecimal("1.234567").multiply(new BigDecimal("8.765432")).setScale(2, java.math.RoundingMode.HALF_UP));
    editor.draft(id, body, writer); assertEquals("1.234567", persisted(id).path("items").get(0).path("qty").asText());
    String deposit = number("editor-number-prepay01"); var prepay = input(deposit, "editor-submit-prepay01", "预收款订单");
    prepay.withObject("order").put("method", "银行转账"); prepay.putObject("approval");
    editor.submit(deposit, prepay, writer); assertEquals(0, count("receipts"));
    assertEquals(0, persisted(deposit).path("paid").asInt()); assertEquals(0, state().path("customers").get(0).path("balance").asInt());
  }

  @Test void directTaxSubmissionUsesTheVerifiedCustomerNameForOrderAndApproval() throws Exception {
    String id = number("editor-tax-direct-number");
    var body = input(id, "editor-tax-direct-submit", "销售订单");
    body.withObject("order").put("customer", "客户端旧名称").put("taxDeclaration", true);
    body.withObject("order").putObject("approvalDraft").put("warehouseId", "15136229").put("warehouseName", "旧仓库");
    body.putObject("approval").put("warehouseId", "5");
    var expected = state().path("customers").get(0).path("name").asText();
    editor.submit(id, body, overseas);
    assertEquals(expected, persisted(id).path("customer").asText());
    assertEquals(expected, jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(payload,'$.orderSnapshot.customer')) FROM feishu_order_approvals WHERE order_id=?", String.class, id));
    assertEquals("16181624", persisted(id).at("/approvalDraft/warehouseId").asText());
    assertEquals("亿觅国际贸易有限公司", persisted(id).at("/approvalDraft/warehouseName").asText());
    assertEquals("16181624", editor.submit(id, body, overseas).at("/order/approvalDraft/warehouseId").asText());
    assertEquals(1, count("feishu_order_approvals"));
    assertEquals(0, count("jst_credit_pushes"));
  }

  @Test void switchingAPrepaymentDraftToSalesDropsOnlyObsoletePaymentDetails() throws Exception {
    String id = number("editor-switch-type-number");
    var deposit = input(id, "editor-switch-type-deposit", "预收款订单");
    var order = deposit.withObject("order").put("method", "银行转账");
    order.putObject("approvalDraft").put("receiptDate", "2026-11-25");
    order.putArray("paymentDetails").addObject().put("lineNo", 1).put("method", "银行转账").put("amount", 24).put("receiptDate", "2026-11-25");
    editor.draft(id, deposit, writer);
    assertEquals(1, persisted(id).path("paymentDetails").size());
    var sale = input(id, "editor-switch-type-sale", "销售订单");
    sale.withObject("order").remove("paymentDetails");
    editor.draft(id, sale, writer);
    assertFalse(persisted(id).has("paymentDetails"));
    assertEquals("销售订单", persisted(id).path("type").asText());
    assertEquals(24, persisted(id).path("total").asInt());
    assertEquals(0, count("receipts"));
  }

  @Test void permissionsTaxVisibilityAndPaidProtectionAreNotBypassed() throws Exception {
    String id = number("editor-number-security"); var body = input(id, "editor-draft-security", "销售订单");
    body.withObject("order").put("paid", 1);
    assertEquals(400, assertThrows(ApiException.class, () -> editor.draft(id, body, writer)).status()); body.withObject("order").remove("paid");
    body.withObject("order").put("taxDeclaration", true);
    assertEquals(403, assertThrows(ApiException.class, () -> editor.draft(id, body, writer)).status());
    editor.draft(id, body, overseas);
    assertEquals(404, assertThrows(ApiException.class, () -> editor.context(id, writer)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> editor.request(id, body.path("requestId").asText(), writer)).status());
    var noWrite = new Actor(writer.name(), writer.role(), Set.of("business.read"), true);
    assertEquals(403, assertThrows(ApiException.class, () -> editor.draft(id, body, noWrite)).status());
    var another = new Actor("other", "销售", writer.permissions(), true);
    assertFalse(editor.request(id, body.path("requestId").asText(), another).path("found").asBoolean());
  }

  @Test void narrowNotesKeepMissingHistoricalReferencesAndAllServerOwnedFields() {
    var old = FeishuApprovalFixturesOrder().put("id", "missing-reference-history").put("customerId", "")
        .put("customer", "未关联历史客户").put("status", "草稿").put("serverExtension", "keep-latest");
    old.withArray("items").removeAll().addObject().put("product", "missing-product").put("qty", 1).put("price", 24);
    modify(s -> s.withArray("orders").add(old));
    var context = editor.context(old.path("id").asText(), writer);
    var body = mapper.createObjectNode().put("requestId", "editor-missing-notes-01");
    body.putObject("order").put("id", old.path("id").asText()).put("note", "补充历史备注").putArray("attachments");
    body.set("baseOrderEtag", context.path("orderEtag")); var refs = body.putObject("references"); refs.putNull("customer"); refs.putArray("products");
    editor.draft(old.path("id").asText(), body, writer);
    var saved = persisted(old.path("id").asText());
    assertEquals("补充历史备注", saved.path("note").asText()); assertEquals("keep-latest", saved.path("serverExtension").asText());
    assertEquals("", saved.path("customerId").asText()); assertEquals(old.path("items"), saved.path("items"));
    assertEquals(old.path("paid"), saved.path("paid")); assertEquals(old.path("status"), saved.path("status"));
    body.put("requestId", "editor-missing-core-01").set("baseOrderEtag", editor.context(old.path("id").asText(), writer).path("orderEtag"));
    body.withObject("order").put("total", 25);
    assertEquals(409, assertThrows(ApiException.class, () -> editor.draft(old.path("id").asText(), body, writer)).status());
  }

  @Test void nestedWholeDocumentsFailBeforeAnyBusinessOrLedgerMutation() throws Exception {
    String id = number("editor-nested-number01");
    for (String key : List.of("data", "state", "orders", "customers", "products")) {
      var body = input(id, "editor-nested-request-" + key, "预收款订单");
      body.withObject("order").putArray("items"); body.withObject("references").putArray("products");
      body.withObject("order").putObject("approvalDraft").putObject(key).put("large", "whole document");
      assertEquals(400, assertThrows(ApiException.class, () -> editor.draft(id, body, writer)).status());
    }
    var itemBody = input(id, "editor-nested-item-data", "销售订单");
    ((ObjectNode) itemBody.path("order").path("items").get(0)).putObject("state").putArray("orders");
    assertEquals(400, assertThrows(ApiException.class, () -> editor.draft(id, itemBody, writer)).status());
    var refsBody = input(id, "editor-nested-refs-data", "销售订单"); refsBody.withObject("references").putObject("data");
    assertEquals(400, assertThrows(ApiException.class, () -> editor.draft(id, refsBody, writer)).status());
    assertEquals(0, count("order_editor_requests")); assertEquals(0, count("audit")); assertEquals(0, state().path("orders").size());
    assertFalse(jdbc.queryForObject("SELECT consumed FROM order_number_reservations WHERE order_number=?", Boolean.class, id));
  }

  @Test void legacySubmissionWithoutLedgerCannotReplayDifferentDraftOrApprovalDetails() throws Exception {
    String id = number("editor-legacy-reuse-num"); var original = input(id, "editor-legacy-reuse-id", "销售订单");
    original.withObject("order").putObject("approvalDraft").put("recipientName", "原收件人"); original.putObject("approval");
    editor.submit(id, original, writer); jdbc.update("DELETE FROM order_editor_requests");
    long revision = state().path("revision").asLong();
    var changed = original.deepCopy(); changed.withObject("order").withObject("approvalDraft").put("recipientName", "不同收件人");
    assertEquals(409, assertThrows(ApiException.class, () -> editor.submit(id, changed, writer)).status());
    var changedApproval = original.deepCopy(); changedApproval.withObject("approval").put("recipientName", "不同审批收件人");
    assertEquals(409, assertThrows(ApiException.class, () -> editor.submit(id, changedApproval, writer)).status());
    assertEquals(0, count("order_editor_requests")); assertEquals(revision, state().path("revision").asLong()); assertEquals(1, workers.size());
    editor.submit(id, original, writer); assertEquals(1, count("order_editor_requests")); assertEquals(revision, state().path("revision").asLong());
    assertEquals(1, workers.size()); verify(client, never()).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void twoConcurrentSubmissionsCommitOneIdentityAndOneNativeApproval() throws Exception {
    String id = number("editor-concurrent-submitnum"); var body = input(id, "editor-concurrent-submitid", "销售订单"); body.putObject("approval");
    var prepared = new CountDownLatch(2); var release = new CountDownLatch(1);
    when(client.definition(anyString())).thenAnswer(call -> { prepared.countDown(); assertTrue(release.await(15, TimeUnit.SECONDS)); return FeishuApprovalFixtures.definition(); });
    var pool = Executors.newFixedThreadPool(2);
    try {
      var a = pool.submit(() -> editor.submit(id, body, writer)); var b = pool.submit(() -> editor.submit(id, body, writer));
      assertTrue(prepared.await(15, TimeUnit.SECONDS)); release.countDown(); a.get(20, TimeUnit.SECONDS); b.get(20, TimeUnit.SECONDS);
    } finally { release.countDown(); pool.shutdownNow(); }
    assertEquals(1, count("order_editor_requests")); assertEquals(1, count("feishu_order_approvals")); assertEquals(2, state().path("revision").asInt());
    assertEquals(1, workers.size()); workers.remove().run(); verify(client, times(1)).create(anyString(), anyString(), anyString(), any(ArrayNode.class));
  }

  @Test void differentConcurrentEditsUseTargetCasAndKeepTheWinningOrder() throws Exception {
    String id = number("editor-cas-number001"); editor.draft(id, input(id, "editor-cas-initial001", "销售订单"), writer);
    var first = input(id, "editor-cas-first001", "销售订单"); var second = input(id, "editor-cas-second001", "销售订单");
    first.withObject("order").put("note", "first"); second.withObject("order").put("note", "second");
    var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
    try {
      var a = pool.submit(() -> { start.await(); try { editor.draft(id, first, writer); return "ok"; } catch (ApiException e) { return Integer.toString(e.status()); } });
      var b = pool.submit(() -> { start.await(); try { editor.draft(id, second, writer); return "ok"; } catch (ApiException e) { return Integer.toString(e.status()); } });
      start.countDown(); assertEquals(Set.of("ok", "409"), Set.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS)));
    } finally { pool.shutdownNow(); }
    assertEquals(3, state().path("revision").asInt()); assertEquals(2, count("order_editor_requests"));
    assertTrue(Set.of("first", "second").contains(persisted(id).path("note").asText()));
  }

  @Test void draftTransitionsNotesAndDisabledApprovalKeepTheExistingRules() throws Exception {
    String id = number("editor-existing-statusnum"); editor.draft(id, input(id, "editor-existing-initial", "销售订单"), writer);
    modify(s -> ((ObjectNode) s.path("orders").get(0)).put("status", "审批中"));
    var body = input(id, "editor-existing-draft01", "销售订单"); editor.draft(id, body, writer); assertEquals("草稿", persisted(id).path("status").asText());
    var submit = input(id, "editor-disabled-submit", "销售订单"); submit.putObject("approval"); when(client.ready(anyString())).thenReturn(false);
    assertEquals(400, assertThrows(ApiException.class, () -> editor.submit(id, submit, writer)).status());
    assertEquals(0, count("feishu_order_approvals")); assertEquals(2, count("order_editor_requests"));
    modify(s -> ((ObjectNode) s.path("orders").get(0)).put("status", "已批准").put("source", "authoritative-source"));
    var context = editor.context(id, writer); var notes = mapper.createObjectNode().put("requestId", "editor-approved-notes");
    notes.putObject("order").put("id", id).put("note", "备注更新"); notes.set("baseOrderEtag", context.path("orderEtag"));
    var refs = notes.putObject("references"); refs.putNull("customer"); refs.putArray("products");
    assertTrue(assertThrows(ApiException.class, () -> editor.draft(id, notes, writer)).getMessage().contains("飞书变更审批"));
    assertNotEquals("备注更新", persisted(id).path("note").asText());
    assertEquals("已批准", persisted(id).path("status").asText()); assertEquals("authoritative-source", persisted(id).path("source").asText());
  }

  @Test void ordinaryDraftCanBeEditedWhileItsOldTaxApprovalStaysPrivate() throws Exception {
    var converted = FeishuApprovalFixturesOrder().put("id", "converted-tax-order").put("status", "草稿").put("taxDeclaration", false);
    modify(s -> s.withArray("orders").add(converted));
    var oldApproval = mapper.createObjectNode().put("orderId", "converted-tax-order").put("status", "REJECTED")
        .put("uuid", "private-tax-approval-uuid").put("openId", "ou_sales").put("message", "private-tax-approval-message");
    oldApproval.set("orderSnapshot", converted.deepCopy().put("taxDeclaration", true));
    jdbc.update("INSERT INTO feishu_order_approvals(order_id,status,payload) VALUES(?,?,?)", "converted-tax-order", "REJECTED", db.encode(oldApproval));
    var context = editor.context("converted-tax-order", writer);
    assertFalse(context.has("approval")); assertFalse(db.encode(context).contains("private-tax-approval"));
    var body = input("converted-tax-order", "editor-converted-tax-notes", "销售订单"); body.withObject("order").put("note", "普通草稿的新备注");
    var result = editor.draft("converted-tax-order", body, writer);
    assertEquals("普通草稿的新备注", result.path("order").path("note").asText()); assertFalse(result.has("approval"));
    assertFalse(db.encode(result).contains("private-tax-approval"));
    var submit = input("converted-tax-order", "editor-converted-tax-submit", "销售订单"); submit.putObject("approval");
    assertEquals(404, assertThrows(ApiException.class, () -> editor.submit("converted-tax-order", submit, writer)).status());
    assertEquals(1, count("order_editor_requests"));
  }
}
