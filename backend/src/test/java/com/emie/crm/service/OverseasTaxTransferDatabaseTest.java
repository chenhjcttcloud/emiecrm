package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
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

/** Uses only the named disposable fixture, never either local business database. */
@EnabledIfEnvironmentVariable(named="CRM_ORDER_APPROVAL_DB_TEST", matches="1")
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(45)
class OverseasTaxTransferDatabaseTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor writer = new Actor("sales", "销售", Set.of("business.read", "business.write"));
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

  @AfterEach void stop() { if (server != null) server.stop(0); }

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

  private ObjectNode transfer() { return (ObjectNode) db.parse(jdbc.queryForObject("SELECT payload FROM overseas_tax_transfers", String.class)); }
  private void due() {
    var task = transfer(); task.put("nextAttemptAt", 0);
    jdbc.update("UPDATE overseas_tax_transfers SET payload=?", db.encode(task));
  }
  private void assertDomesticExecutionEmpty() {
    for (String table : new String[]{"feishu_order_approvals", "feishu_receipt_approvals", "jst_credit_pushes", "jst_shipments", "receipts"})
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
  }

  @Test void transferCommitsOnceWithItsSourceOrderAndNeverCreatesDomesticApprovalErpOrReceipts() {
    var input = proposal(); var result = service.submit("S-tax-fixture", input, writer);
    assertEquals("QUEUED", result.at("/transfer/status").asText());
    assertEquals("审批中", result.at("/state/orders/0/status").asText());
    assertTrue(result.at("/state/orders/0/taxDeclaration").asBoolean());
    assertEquals(0, result.at("/state/orders/0/paid").asInt());
    var retry = service.submit("S-tax-fixture", input, writer);
    assertEquals(result.path("transfer"), retry.path("transfer"));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_transfers", Integer.class));
    assertEquals(2, db.state(false).path("revision").asInt());
    assertDomesticExecutionEmpty();
    assertFalse(result.path("transfer").has("envelope")); assertFalse(result.path("transfer").has("orderSnapshot"));
    var changed = input.deepCopy(); ((ObjectNode) changed.at("/data/orders/0")).put("note", "不同内容");
    assertThrows(ApiException.class, () -> service.submit("S-tax-fixture", changed, writer));
    assertDomesticExecutionEmpty();
  }

  @Test void invalidOrUnconfiguredRoutingCannotLeaveAnOrderOrOutboxBehind() {
    var input = proposal(); ((ObjectNode) input.at("/data/orders/0")).put("taxDeclaration", false);
    assertThrows(ApiException.class, () -> service.submit("S-tax-fixture", input, writer));
    assertTrue(db.state(false).path("orders").isEmpty());
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM overseas_tax_transfers", Integer.class));
    ReflectionTestUtils.setField(service, "syncKey", "");
    assertEquals(503, assertThrows(ApiException.class, () -> service.submit("S-tax-fixture", proposal(), writer)).status());
    assertDomesticExecutionEmpty();
  }

  @Test void statusListsAndSourceFreezeChecksDoNotLoadLargeEnvelopeBodies() {
    var submitted = service.submit("S-tax-fixture", proposal(), writer);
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
      assertEquals(submitted.path("transfer"), status.getFirst(), "Public status fields and their JSON types/omissions must stay unchanged");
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

  @Test void failedAndLostResponsesRetryTheSameEnvelopeAndPollingNeverApprovesTheDomesticOrder() throws Exception {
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
          + "\"status\":\"" + (poll ? "已批准" : "审批中") + "\",\"approvalStatus\":\"" + (poll ? "APPROVED" : "QUEUED") + "\"}";
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(200, bytes.length);
      exchange.getResponseBody().write(bytes); exchange.close();
    }); server.start();
    ReflectionTestUtils.setField(service, "overseasUrl", "http://127.0.0.1:" + server.getAddress().getPort());
    service.submit("S-tax-fixture", proposal(), writer); service.dispatch();
    assertEquals("FAILED", transfer().path("status").asText());
    service.retry("S-tax-fixture", writer); service.dispatch();
    assertEquals("SYNCED", transfer().path("status").asText());
    assertEquals("DT-receiver-fixture", transfer().path("targetOrderId").asText());
    assertEquals(1, logicalImports.get());
    due(); service.dispatch();
    assertEquals(1, gets.get()); assertEquals("APPROVED", transfer().path("approvalStatus").asText());
    assertEquals("审批中", db.state(false).at("/orders/0/status").asText());
    assertDomesticExecutionEmpty();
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
    service.submit("S-tax-fixture", proposal(), writer);
    long started = System.nanoTime();
    try { service.dispatch(); } finally { release.countDown(); }
    assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3000);
    assertEquals("FAILED", transfer().path("status").asText()); assertDomesticExecutionEmpty();
  }
}
