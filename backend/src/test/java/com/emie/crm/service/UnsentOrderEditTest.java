package com.emie.crm.service;

import static com.emie.crm.service.FeishuApprovalFixtures.MAPPER;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class UnsentOrderEditTest {
  private ObjectNode order, original, task, record, proposed;
  private ArrayNode products;
  private boolean linked, archived;
  private int writes;
  private final CrmRepository db = new CrmRepository(new JdbcTemplate() {
    @Override public int update(String sql, Object... args) {
      assertTrue(sql.startsWith("UPDATE jst_credit_pushes SET payload="), sql);
      assertEquals("o1", args[1]);
      try { task = (ObjectNode) MAPPER.readTree(args[0].toString()); }
      catch (Exception e) { throw new AssertionError(e); }
      writes++;
      return 1;
    }
  }, MAPPER) {
    @Override public List<Map<String, Object>> rows(String sql, Object... args) {
      if (sql.contains("FROM jst_credit_pushes")) return List.of(Map.of("payload", task.toString()));
      if (sql.contains("FROM feishu_order_approvals")) return List.of(Map.of("payload", original.toString()));
      if (linked && sql.contains("FROM jst_document_purchases")) return List.of(Map.of("order_id", "o1"));
      if (archived && sql.contains("FROM feishu_order_notes_approvals")) return List.of(Map.of("payload", record.toString()));
      return List.of();
    }
    @Override public JsonNode state(boolean lock) {
      var state = MAPPER.createObjectNode();
      state.putArray("orders").add(proposed);
      return state;
    }
  };

  @BeforeEach void setup() throws Exception {
    var fixture = new JushuitanCreditPushPolicyTest();
    order = fixture.order().put("note", "原仓库备注");
    order.withObject("approvalDraft").putArray("discounts").add(1);
    products = (ArrayNode) fixture.products();
    ((ObjectNode) products.get(1)).put("source", "jushuitan").put("enabled", true).put("jstEnvironment", "sandbox");
    original = fixture.approval(order);
    JushuitanCreditPushPolicy.markSubmission(original, order, products, "sandbox");
    var frozen = original.withObject("orderSnapshot").put("status", "审批中");
    task = JushuitanCreditPushPolicy.intentForSubmission(original, frozen, original.path("creditPushProducts"), "sandbox");
    task.put("status", "BLOCKED").put("nextAttemptAt", 0);
    order.put("note", "后续单独获批的 CRM 备注");
    var input = MAPPER.readTree("""
        {"items":[{"product":"other","qty":"2","price":"5.50"},{"product":"p1","qty":1,"price":7}],"freight":"1.50"}
        """);
    proposed = ApprovedOrderEdit.propose(MAPPER, order, products, input, "sandbox");
    proposed.withObject("approvalDraft").putArray("discounts").add(0).add(0);
    record = MAPPER.createObjectNode().put("id", "OEA-edit").put("kind", "ORDER_EDIT").put("orderId", "o1")
        .put("status", "APPROVED").put("environment", "sandbox").put("instanceCode", "amendment")
        .put("originalInstanceCode", "instance").put("confirmed", true);
    var terms = List.of("items", "freight", "freeAmount", "total");
    record.set("beforeOrder", OrderEditorService.project(order, terms));
    record.set("proposedOrder", OrderEditorService.project(proposed, terms));
  }

  private void confirmAsCreator() {
    record.put("source", "SUBMITTER_CONFIRMATION").put("status", "CONFIRMED")
        .put("confirmedAs", "ORDER_CREATOR").put("requestedBy", "author").remove("instanceCode");
    record.putObject("auditContext").put("submitterAccount", "author");
  }

  private void confirmAsAdmin() {
    record.put("source", "ADMIN_CONFIRMATION").put("status", "CONFIRMED")
        .put("confirmedAs", "ADMIN").put("requestedBy", "manager").remove("instanceCode");
    record.putObject("auditContext").put("submitterAccount", "author").put("requestRole", "管理员");
  }

  @ParameterizedTest @ValueSource(strings = {"FEISHU","ORDER_CREATOR","ADMIN"})
  void keepsOriginalPushIdentityAndTheConfirmedProductMappingsCanBeUsedByTheWorker(String authority) {
    boolean direct = !"FEISHU".equals(authority);
    if (direct) {
      if ("ADMIN".equals(authority)) confirmAsAdmin(); else confirmAsCreator();
      task.put("status", "FAILED").put("nextAttemptAt", Long.MAX_VALUE);
    }
    var prior = task.deepCopy();
    var approval = original.deepCopy();
    UnsentOrderEdit.requireEditable(db, order, original, task, true);
    UnsentOrderEdit.apply(db, proposed, products, record);
    assertEquals(1, writes);
    assertEquals(approval, original);
    assertTrue(FeishuChangeVerification.sameFields(prior, record.path("previousCreditPush")));
    for (String key : List.of("soId", "approvalUuid", "submissionId", "attempted", "attempts"))
      assertEquals(prior.path(key), task.path(key));
    assertEquals(direct ? "QUEUED" : "BLOCKED", task.path("status").asText());
    assertEquals(0, task.path("nextAttemptAt").asLong());
    assertEquals("原仓库备注", task.at("/orderSnapshot/note").asText());
    assertEquals("OTHER", task.at("/input/items/0/skuId").asText());
    assertEquals("SKU-1", task.at("/input/items/1/skuId").asText());
    // Exercise the real eligibility, renewal and request builder against an in-memory transport only.
    proposed = (ObjectNode) db.parse(proposed.toString());
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenAnswer(ignored -> new SimpleTransactionStatus());
    @SuppressWarnings("unchecked") ObjectProvider<JushuitanCreditPushService.Transport> provider = mock(ObjectProvider.class);
    var transport = mock(JushuitanCreditPushService.Transport.class);
    when(provider.getIfAvailable()).thenReturn(transport);
    when(transport.ready()).thenReturn(true);
    var worker = new JushuitanCreditPushService(db, manager, provider, "sandbox");
    when(transport.push(any())).thenAnswer(call -> {
      var submission = call.getArgument(0, JushuitanCreditPushService.Submission.class);
      assertTrue(worker.renew(submission));
      var request = JushuitanOrderMapper.buildSubmittedCredit(MAPPER, submission.orderSnapshot(), submission.products(),
          submission.input(), submission.soId(), true);
      assertEquals(19.50, request.path("pay_amount").doubleValue());
      assertEquals("OTHER", request.at("/items/0/sku_id").asText());
      return MAPPER.createObjectNode().put("status", "ACCEPTED").put("oId", 42).put("soId", submission.soId());
    });
    worker.process("o1");
    verify(transport).push(any());
    assertEquals("ACCEPTED", task.path("status").asText());
  }

  @ParameterizedTest @ValueSource(strings = {"FEISHU","ORDER_CREATOR","ADMIN"})
  void laterEditRequiresThePreviousVerifiedApplication(String authority) {
    if ("ADMIN".equals(authority)) confirmAsAdmin();
    if ("ORDER_CREATOR".equals(authority)) confirmAsCreator();
    UnsentOrderEdit.apply(db, proposed, products, record);
    proposed = (ObjectNode) db.parse(proposed.toString());
    assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, proposed, original, task, true));
    record.put("applicationStatus", "APPLIED");
    archived = true;
    UnsentOrderEdit.requireEditable(db, proposed, original, task, true);
    record.withObject("proposedOrder").put("total", 100);
    assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, proposed, original, task, true));
  }

  @Test void directQueueChangesRequireConsistentRoleAndCreatorEvidence() {
    confirmAsCreator();
    for (var invalid : List.of(record.deepCopy().put("confirmed", false), record.deepCopy().put("confirmedAs", "ADMIN"),
        record.deepCopy().put("requestedBy", "another"), record.deepCopy().put("instanceCode", "fake")))
      assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, invalid));
    confirmAsAdmin();
    for (var invalid : List.of(record.deepCopy().put("confirmedAs","ADMIN_DRAFT"),
        record.deepCopy().put("requestedBy","author"), record.deepCopy().put("source","SUBMITTER_CONFIRMATION")))
      assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, invalid));
    record.withObject("auditContext").put("requestRole","销售");
    assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, record));
    record.withObject("auditContext").put("requestRole","管理员").remove("submitterAccount");
    assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, record));
    assertEquals(0, writes);
  }

  @ParameterizedTest @ValueSource(strings = {"SUBMITTING", "UNKNOWN", "ACCEPTED", "SHIPPED", "CANCELLED", "PAUSED"})
  void neverOverridesAClaimOrAnotherLifecycle(String status) {
    task.put("status", status);
    assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, order, original, task, true));
    assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, record));
    assertEquals(0, writes);
  }

  @Test void blocksAttemptEvidenceWrongIdentityAndDocumentAssociations() {
    for (var unsafe : List.of(task.deepCopy().put("attempted", true), task.deepCopy().put("attempted", "false"),
        task.deepCopy().put("preStage", "NEW"), task.deepCopy().put("preRequest", "frozen"),
        task.deepCopy().put("oId", 100), task.deepCopy().put("attemptId", "claim"),
        task.deepCopy().put("leaseUntil", Long.MAX_VALUE), task.deepCopy().put("policyVersion", 1),
        task.deepCopy().put("approvalUuid", "another"), task.deepCopy().put("environment", "production")))
      assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, order, original, unsafe, true));
    assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, order, original, null, true));
    linked = true;
    assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, order, original, task, false));
    assertEquals(0, writes);
  }

  @Test void cannotChangeTheShopOrApplyAnUnapprovedProposal() {
    record.put("status", "PENDING");
    assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, record));
    record.put("status", "APPROVED");
    task.withObject("input").put("shopId", 999);
    assertThrows(ApiException.class, () -> UnsentOrderEdit.requireEditable(db, order, original, task, false));
    assertThrows(ApiException.class, () -> UnsentOrderEdit.apply(db, proposed, products, record));
    assertEquals(0, writes);
  }
}
