package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

/** Uses only the named disposable fixture, never either local business database. */
@EnabledIfEnvironmentVariable(named="CRM_ORDER_APPROVAL_DB_TEST", matches="1")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(45)
class OverseasTaxTransferDatabaseTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor writer = new Actor("sales", "销售", Set.of("business.read", "business.write"), true);
  private CrmRepository db;
  private JdbcTemplate jdbc;
  private OverseasTaxTransferService service;
  private BusinessService business;
  private DataSourceTransactionManager manager;
  private HttpServer server;
  private final String secret = "fixture-tax-sync-key-32-characters-only";

  @BeforeEach void fixture() throws Exception {
    var source = new DriverManagerDataSource("jdbc:mysql://emiecrm-order-approval-fixture:3306/emiecrm_order_approval_test"
        + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000", "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals("emiecrm_order_approval_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : jdbc.queryForList("SHOW TABLES", String.class)) {
      assertTrue(table.matches("[a-z][a-z0-9_]*")); jdbc.update("DELETE FROM `" + table + "`");
    }
    db = new CrmRepository(jdbc, mapper); manager = new DataSourceTransactionManager(source);
    var assets = new AssetService(db); business = new BusinessService(db, assets);
    service = new OverseasTaxTransferService(db, business, assets, manager);
    ReflectionTestUtils.setField(service, "overseasUrl", "http://127.0.0.1:1");
    ReflectionTestUtils.setField(service, "syncKey", secret);
    var state = mapper.createObjectNode().put("revision", 1);
    state.putArray("orders");
    state.putArray("customers").addObject().put("id", "c1").put("name", "国内客户").put("balance", 0);
    state.putArray("products").addObject().put("id", "p1").put("name", "聚水潭商品").put("source", "jushuitan")
        .put("enabled", true).put("jstSku", "SKU-1").put("jstEnvironment", "sandbox");
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,?)", db.encode(state));
  }

  @AfterEach void stop() { if (server != null) server.stop(0); service.close(); }

  private ObjectNode proposal() {
    var state = (ObjectNode) db.state(false);
    var order = state.withArray("orders").addObject().put("id", "S-tax-fixture").put("type", "销售订单")
        .put("status", "审批中").put("taxDeclaration", true).put("approvalRequestId", "tax-fixture-request-1")
        .put("customerId", "c1").put("customer", "国内客户").put("owner", "销售人员")
        .put("total", 10).put("paid", 0).put("created", "2026-12-03 12:00:00").put("updated", "2026-12-03 12:00:00");
    order.putArray("items").addObject().put("product", "p1").put("qty", 1).put("price", 10).put("approvalDiscount", 0);
    order.putObject("approvalDraft").put("recipientName", "收件人").put("recipientPhone", "13800000000")
        .put("recipientAddress", "上海市测试地址");
    var input = mapper.createObjectNode().put("revision", state.path("revision").asLong()).put("requestId", "tax-fixture-request-1");
    input.set("data", state); return input;
  }

  private ObjectNode approved() {
    return new TransactionTemplate(manager).execute(transaction -> {
      var state = (ObjectNode) db.state(true);
      if (state.path("orders").isEmpty()) {
        state = (ObjectNode) proposal().path("data"); state.put("revision", 2);
      }
      var order = (ObjectNode) state.path("orders").get(0); order.put("status", "已批准");
      var original = order.deepCopy().put("status", "审批中");
      var approval = mapper.createObjectNode().put("orderId", order.path("id").asText()).put("status", "APPROVED")
          .put("uuid", "tax-domestic-approved-uuid-1").put("submittedBy", "sales").put("openId", "domestic-initiator")
          .put("instanceCode", "domestic-approved-instance");
      approval.set("orderSnapshot", original);
      db.state(state);
      jdbc.update("INSERT INTO feishu_order_approvals(order_id,status,instance_code,payload) VALUES(?,?,?,?)"
          + " ON DUPLICATE KEY UPDATE status=VALUES(status),payload=VALUES(payload)", order.path("id").asText(), "APPROVED",
          approval.path("instanceCode").asText(), db.encode(approval));
      service.enqueueApproved(state, order, approval);
      return service.list(writer).getFirst();
    });
  }

  private ObjectNode transfer() { return (ObjectNode) db.parse(jdbc.queryForObject("SELECT payload FROM overseas_tax_transfers", String.class)); }
  private void due() {
    var task = transfer(); task.put("nextAttemptAt", 0);
    jdbc.update("UPDATE overseas_tax_transfers SET payload=?", db.encode(task));
  }
  private void pollDue() {
    assertEquals(1, jdbc.update("UPDATE overseas_tax_polls SET next_attempt_at=0 WHERE order_id='S-tax-fixture'"));
  }
  private Map<String, Object> transferVersion() {
    return jdbc.queryForMap("SELECT status,SHA2(payload,256) AS payload_hash,updated_at FROM overseas_tax_transfers WHERE order_id='S-tax-fixture'");
  }
  private void startReceiver(HttpHandler handler) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/integrations/domestic-tax/orders", handler);
    server.setExecutor(command -> Thread.startVirtualThread(command));
    server.start();
    ReflectionTestUtils.setField(service, "overseasUrl", "http://127.0.0.1:" + server.getAddress().getPort());
  }
  private void acknowledge(HttpExchange exchange, String approval) throws IOException {
    exchange.getRequestBody().readAllBytes();
    var response = mapper.createObjectNode().put("received", true).put("sourceOrderId", "S-tax-fixture")
        .put("orderId", "DT-receiver-fixture").put("status", "已批准").put("approvalStatus", approval)
        .put("domesticApprovalStatus", "APPROVED");
    byte[] bytes = mapper.writeValueAsBytes(response);
    exchange.sendResponseHeaders(200, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
  }
  private void assertDomesticExecutionEmpty() {
    for (String table : new String[]{"feishu_receipt_approvals", "jst_credit_pushes", "jst_shipments", "receipts"})
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
  }

  @Test void nativeDomesticApprovalCreatesExactlyOneImmutableOutboxWithoutDomesticFulfillment() {
    var result = approved();
    assertEquals("QUEUED", result.path("status").asText());
    assertEquals("已批准", db.state(false).at("/orders/0/status").asText());
    assertEquals(result, approved());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_transfers", Integer.class));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM feishu_order_approvals", Integer.class));
    assertEquals(2, db.state(false).path("revision").asInt());
    assertEquals("sales", transfer().path("actor").asText());
    assertEquals("APPROVED", transfer().at("/envelope/domesticApproval/status").asText());
    assertEquals("已批准", transfer().at("/envelope/order/status").asText());
    assertFalse(result.has("envelope")); assertFalse(result.has("orderSnapshot"));
    assertDomesticExecutionEmpty();
  }

  @Test void formerDirectTransferEndpointCannotCreateAnOrderOrBypassDomesticApproval() {
    assertEquals(409, assertThrows(ApiException.class, () -> service.submit("S-tax-fixture", proposal(), writer)).status());
    assertTrue(db.state(false).path("orders").isEmpty());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_transfers", Integer.class));
    ReflectionTestUtils.setField(service, "syncKey", "");
    var order = proposal().at("/data/orders/0");
    service.validateSubmission(proposal().path("data"), order, writer.name());
    assertEquals("QUEUED", approved().path("status").asText(), "Missing overseas connection never rolls back domestic approval");
    service.dispatch();
    assertEquals(0, transfer().path("attempts").asInt());
    assertDomesticExecutionEmpty();
  }

  @Test void losingDepartmentAccessHidesPriorTransfersAndPreventsRetryEvenByTheirInitiator() {
    var original = approved();
    var sameAccount = new Actor(writer.name(), "管理员", writer.permissions());
    assertEquals(false, service.config(sameAccount).get("enabled"));
    assertTrue(service.list(sameAccount).isEmpty());
    assertEquals(403, assertThrows(ApiException.class,
        () -> service.submit("new-order", mapper.createObjectNode(), sameAccount)).status());
    assertEquals(404, assertThrows(ApiException.class,
        () -> service.submit("S-tax-fixture", mapper.createObjectNode(), sameAccount)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.retry("S-tax-fixture", sameAccount)).status());
    assertEquals(original, service.list(writer).getFirst());
  }

  @Test void pendingOrRejectedDomesticApprovalCannotCreateAnOutboxAndQueueRollsBackAtomically() {
    for (String status : new String[]{"PENDING", "REJECTED", "CANCELED"}) {
      assertThrows(ApiException.class, () -> new TransactionTemplate(manager).execute(transaction -> {
        var state = (ObjectNode) proposal().path("data"); var order = (ObjectNode) state.path("orders").get(0);
        var approval = mapper.createObjectNode().put("orderId", "S-tax-fixture").put("status", status)
            .put("uuid", "tax-domestic-approved-uuid-1"); approval.set("orderSnapshot", order.deepCopy());
        db.state(state); service.enqueueApproved(state, order, approval); return null;
      }));
      assertTrue(db.state(false).path("orders").isEmpty());
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_transfers", Integer.class));
    }
    assertDomesticExecutionEmpty();
  }

  @Test void statusListsAndSourceFreezeChecksDoNotLoadLargeEnvelopeBodies() {
    var submitted = approved();
    var task = transfer();
    ((ObjectNode) task.path("envelope")).put("fixtureLargeAttachment", "A".repeat(2 * 1024 * 1024));
    jdbc.update("UPDATE overseas_tax_transfers SET payload=?", db.encode(task));
    assertTrue(jdbc.queryForObject("SELECT OCTET_LENGTH(payload) FROM overseas_tax_transfers", Long.class) > 2 * 1024 * 1024);

    var measuredDb = spy(new CrmRepository(jdbc, mapper));
    var returnedSizes = new ArrayList<Integer>();
    doAnswer(call -> {
      Object rows = call.callRealMethod();
      if (call.<String>getArgument(0).contains("FROM overseas_tax_transfers")) returnedSizes.add(rows.toString().length());
      return rows;
    }).when(measuredDb).rows(anyString());
    var measuredAssets = new AssetService(measuredDb);
    var measuredBusiness = new BusinessService(measuredDb, measuredAssets);
    var measuredService = new OverseasTaxTransferService(measuredDb, measuredBusiness, measuredAssets, manager);
    try {
      var status = measuredService.list(writer);
      assertEquals(1, status.size());
      assertEquals(submitted, status.getFirst(), "Public status fields and their JSON types/omissions must stay unchanged");
      var before = measuredBusiness.state();
      var body = mapper.createObjectNode().put("revision", before.path("revision").asLong()); body.set("data", before.deepCopy());
      measuredBusiness.save(body, writer);
      assertEquals(before.path("orders"), measuredBusiness.state().path("orders"), "The transferred source order remains frozen");
      assertEquals(2, returnedSizes.size(), "Both the status list and freeze check must use bounded projections");
      assertTrue(returnedSizes.stream().allMatch(size -> size < 10_000), "Neither query may return the 2 MiB attachment envelope");
      var changed = (ObjectNode) measuredBusiness.state();
      ((ObjectNode) changed.at("/orders/0")).put("note", "不能修改");
      var modifiedBody = mapper.createObjectNode().put("revision", changed.path("revision").asLong()); modifiedBody.set("data", changed);
      assertThrows(ApiException.class, () -> measuredBusiness.save(modifiedBody, writer));
    } finally { measuredService.close(); }
  }

  @Test void failedAndLostResponsesRetryTheSameEnvelopeAndPollingNeverMutatesDomesticApproval() throws Exception {
    var posts = new AtomicInteger(); var gets = new AtomicInteger(); var logicalImports = new AtomicInteger();
    var original = new String[1];
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/integrations/domestic-tax/orders", exchange -> {
      assertEquals(secret, exchange.getRequestHeaders().getFirst("X-CRM-Sync-Key"));
      boolean poll = "GET".equals(exchange.getRequestMethod());
      if (poll) gets.incrementAndGet();
      else {
        String envelope = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (original[0] == null) { original[0] = envelope; logicalImports.incrementAndGet(); }
        else assertEquals(original[0], envelope);
        assertFalse(mapper.readTree(envelope).at("/customer").has("balance"));
        if (posts.incrementAndGet() == 1) { exchange.close(); return; } // Receiver committed; acknowledgement was lost.
      }
      String json = "{\"received\":true,\"sourceOrderId\":\"S-tax-fixture\",\"orderId\":\"DT-receiver-fixture\","
          + "\"status\":\"已批准\",\"approvalStatus\":\"\",\"domesticApprovalStatus\":\"APPROVED\"}";
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes); exchange.close();
    }); server.start();
    ReflectionTestUtils.setField(service, "overseasUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    approved(); service.dispatch();
    assertEquals("FAILED", transfer().path("status").asText());
    service.retry("S-tax-fixture", writer); service.dispatch();
    assertEquals("SYNCED", transfer().path("status").asText());
    assertEquals("DT-receiver-fixture", transfer().path("targetOrderId").asText());
    assertEquals(1, logicalImports.get());
    due(); service.dispatch();
    assertEquals(1, gets.get()); assertEquals("", transfer().path("approvalStatus").asText());
    assertEquals("APPROVED", transfer().path("domesticApprovalStatus").asText());
    assertEquals("APPROVED", service.list(writer).getFirst().path("domesticApprovalStatus").asText());
    assertEquals("已批准", db.state(false).at("/orders/0/status").asText());
    assertDomesticExecutionEmpty();
  }

  @Test void unchangedPollsOnlyRescheduleAndApprovalChangesPersistWithTheOriginalEnvelope() throws Exception {
    var gets = new AtomicInteger();
    startReceiver(exchange -> {
      if ("GET".equals(exchange.getRequestMethod())) gets.incrementAndGet();
      acknowledge(exchange, gets.get() >= 3 ? "APPROVED" : "PENDING");
    });
    approved(); service.dispatch();
    assertEquals("SYNCED", transfer().path("status").asText());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_polls", Integer.class));
    service.dispatch();
    assertEquals(0, gets.get(), "The first GET must respect the original POST's nextAttemptAt");

    var task = transfer().put("nextAttemptAt", 0);
    ((ObjectNode) task.path("envelope")).put("fixtureLargeAttachment", "A".repeat(2 * 1024 * 1024));
    jdbc.update("UPDATE overseas_tax_transfers SET payload=?,updated_at='2020-01-01 00:00:00'", db.encode(task));
    var before = transferVersion();
    service.dispatch(); service.dispatch();
    assertEquals(1, gets.get(), "The new schedule overrides the due timestamp in the unchanged snapshot");
    assertEquals(before, transferVersion());
    pollDue(); service.dispatch();
    assertEquals(2, gets.get());
    assertEquals(before, transferVersion());
    pollDue(); service.dispatch();
    assertEquals(3, gets.get());
    assertEquals("APPROVED", transfer().path("approvalStatus").asText());
    assertEquals(task.path("envelope"), transfer().path("envelope"));
    assertEquals("APPROVED", service.list(writer).getFirst().path("approvalStatus").asText());
  }

  @Test void repeatedLegacyPollFailuresKeepTheFirstReviewResultAndOnlyAdvanceTheSchedule() throws Exception {
    var gets = new AtomicInteger();
    startReceiver(exchange -> {
      if ("GET".equals(exchange.getRequestMethod())) gets.incrementAndGet();
      byte[] bytes = "{\"error\":\"not received\"}".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(404, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
    });
    approved();
    var task = transfer().put("status", "FAILED"); task.remove("workflow");
    jdbc.update("UPDATE overseas_tax_transfers SET status='FAILED',payload=?", db.encode(task));
    service.dispatch();
    assertEquals("REVIEW_REQUIRED", transfer().path("status").asText());
    assertEquals("not received", transfer().path("message").asText());
    var before = transferVersion();
    service.dispatch(); assertEquals(1, gets.get());
    pollDue(); service.dispatch(); service.dispatch();
    assertEquals(2, gets.get());
    assertEquals(before, transferVersion());
  }

  @Test void onlyOneWorkerPollsUntilExpiryAndTheLateResponseCannotOverwriteTheNewResult() throws Exception {
    var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
    var gets = new AtomicInteger();
    startReceiver(exchange -> {
      if ("POST".equals(exchange.getRequestMethod())) { acknowledge(exchange, "PENDING"); return; }
      if (gets.incrementAndGet() == 1) {
        entered.countDown();
        try { release.await(15, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        acknowledge(exchange, "REJECTED");
      } else acknowledge(exchange, "APPROVED");
    });
    approved(); service.dispatch(); due();
    var before = transferVersion();
    var peer = new OverseasTaxTransferService(db, business, new AssetService(db), manager);
    ReflectionTestUtils.setField(peer, "overseasUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    ReflectionTestUtils.setField(peer, "syncKey", secret);
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var first = executor.submit(service::dispatch);
      try {
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        assertEquals(before, transferVersion(), "Claiming a poll must leave the transfer untouched");
        assertNotNull(jdbc.queryForObject("SELECT claim_id FROM overseas_tax_polls", String.class));
        peer.dispatch(); assertEquals(1, gets.get());
        pollDue(); peer.dispatch();
        assertEquals(2, gets.get());
        assertEquals("APPROVED", transfer().path("approvalStatus").asText());
      } finally { release.countDown(); }
      first.get(5, TimeUnit.SECONDS);
      assertEquals("APPROVED", transfer().path("approvalStatus").asText());
      assertNull(jdbc.queryForObject("SELECT claim_id FROM overseas_tax_polls", String.class));
    } finally { peer.close(); }
  }

  @Test void futurePollsDoNotConsumeTheDispatchBatchAheadOfOneDueOrder() throws Exception {
    var gets = new AtomicInteger();
    startReceiver(exchange -> {
      if ("GET".equals(exchange.getRequestMethod())) gets.incrementAndGet();
      acknowledge(exchange, "APPROVED");
    });
    approved(); service.dispatch(); due();
    var task = transfer();
    for (int i = 0; i < 20; i++) {
      String id = "S-waiting-" + i;
      jdbc.update("INSERT INTO overseas_tax_transfers(order_id,status,payload,updated_at) VALUES(?,'SYNCED',?,'2020-01-01 00:00:00')",
          id, db.encode(task.put("orderId", id)));
      jdbc.update("INSERT INTO overseas_tax_polls(order_id,next_attempt_at) VALUES(?,?)", id, System.currentTimeMillis() + 120_000);
    }
    service.dispatch();
    assertEquals(1, gets.get());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_polls WHERE order_id='S-tax-fixture' AND claim_id IS NULL AND next_attempt_at>?",
        Integer.class, System.currentTimeMillis()));
  }

  @Test void legacyUnconfirmedTransferOnlyQueriesTheTargetAndNeverPostsOrCreatesDomesticApproval() throws Exception {
    approved();
    var task = transfer(); task.remove("workflow"); task.put("status", "FAILED");
    var state = (ObjectNode) db.state(false); ((ObjectNode) state.at("/orders/0")).put("status", "审批中");
    task.set("orderSnapshot", state.at("/orders/0").deepCopy()); db.state(state);
    jdbc.update("DELETE FROM feishu_order_approvals");
    jdbc.update("UPDATE overseas_tax_transfers SET status='FAILED',payload=?", db.encode(task));
    var gets = new AtomicInteger(); var posts = new AtomicInteger();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/integrations/domestic-tax/orders", exchange -> {
      if (exchange.getRequestMethod().equals("GET")) gets.incrementAndGet(); else posts.incrementAndGet();
      byte[] bytes = "{\"error\":\"not received\"}".getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(404, bytes.length); exchange.getResponseBody().write(bytes); exchange.close();
    }); server.start();
    ReflectionTestUtils.setField(service, "overseasUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    service.dispatch(); assertEquals(1, gets.get()); assertEquals(0, posts.get());
    assertEquals("REVIEW_REQUIRED", transfer().path("status").asText());
    service.retry("S-tax-fixture", writer); service.dispatch();
    assertEquals(2, gets.get()); assertEquals(0, posts.get());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM feishu_order_approvals", Integer.class));
    assertEquals("审批中", db.state(false).at("/orders/0/status").asText());
    assertDomesticExecutionEmpty();
  }

  @Test void changedDomesticApprovalBlocksDeliveryAndRetryRatherThanPostingAnUnapprovedOrder() {
    approved();
    var approval = (ObjectNode) db.parse(jdbc.queryForObject("SELECT payload FROM feishu_order_approvals", String.class));
    approval.put("status", "REJECTED"); jdbc.update("UPDATE feishu_order_approvals SET status='REJECTED',payload=?", db.encode(approval));
    service.dispatch();
    assertEquals("BLOCKED", transfer().path("status").asText());
    assertEquals(0, transfer().path("attempts").asInt());
    assertEquals(400, assertThrows(ApiException.class, () -> service.retry("S-tax-fixture", writer)).status());
  }

  @Test void aPeerThatSendsHeadersButHangsItsBodyCannotBlockTheTransferWorker() throws Exception {
    var release = new CountDownLatch(1);
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/integrations/domestic-tax/orders", exchange -> {
      exchange.getRequestBody().readAllBytes(); exchange.sendResponseHeaders(200, 100);
      exchange.getResponseBody().write(' '); exchange.getResponseBody().flush();
      try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
      finally { exchange.close(); }
    }); server.start();
    ReflectionTestUtils.setField(service, "overseasUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    ReflectionTestUtils.setField(service, "httpTimeoutMillis", 250L);
    approved();
    long started = System.nanoTime();
    try { service.dispatch(); } finally { release.countDown(); }
    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3000);
    assertEquals("FAILED", transfer().path("status").asText()); assertDomesticExecutionEmpty();
  }
}
