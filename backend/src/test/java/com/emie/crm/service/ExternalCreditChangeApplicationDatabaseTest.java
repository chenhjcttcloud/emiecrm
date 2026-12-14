package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
}
