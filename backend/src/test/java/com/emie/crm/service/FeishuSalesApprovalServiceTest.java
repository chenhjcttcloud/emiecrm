package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class FeishuSalesApprovalServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final FeishuApprovalClient client = mock(FeishuApprovalClient.class);
  private final BusinessService business = mock(BusinessService.class);
  private final AsyncTaskExecutor executor = mock(AsyncTaskExecutor.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final Actor reader = new Actor("reader", "查看人", Set.of("business.read"));
  private final Actor writer = new Actor("sales", "销售", Set.of("business.read", "business.write"));
  private final Actor overseasReader = new Actor(reader.name(), reader.role(), reader.permissions(), true);
  private final Actor overseasWriter = new Actor(writer.name(), writer.role(), writer.permissions(), true);
  private FeishuSalesApprovalService service;
  private ObjectNode record;
  private ObjectNode state;

  @BeforeEach void prepare() throws Exception {
    when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    when(client.identityReady()).thenReturn(true);
    when(client.appId()).thenReturn("app");
    when(client.ready(anyString())).thenReturn(true);
    when(client.approvalCode(anyString())).thenReturn("template");
    when(db.jdbc()).thenReturn(jdbc);
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.encode(any())).thenAnswer(call -> mapper.writeValueAsString(call.getArgument(0, Object.class)));
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree(call.getArgument(0, String.class)));
    record = mapper.createObjectNode().put("orderId", "o1").put("approvalCode", "template")
        .put("instanceCode", "instance").put("uuid", "uuid").put("openId", "ou_actor").put("status", "PENDING");
    state = FeishuApprovalFixtures.state(); state.withArray("orders").add(FeishuApprovalFixtures.order());
    when(db.state(anyBoolean())).thenAnswer(call -> state);
    when(db.rows(startsWith("SELECT payload FROM feishu_order_approvals WHERE order_id="), eq("o1")))
        .thenAnswer(call -> record == null ? List.of() : List.of(Map.of("payload", record.toString())));
    when(db.rows(startsWith("SELECT open_id FROM feishu_identities"), eq("app"), eq("sales")))
        .thenReturn(List.of(Map.of("open_id", "ou_actor")));
    when(jdbc.update(startsWith("INSERT INTO feishu_order_approvals"), eq("o1"), anyString(), nullable(String.class), anyString()))
        .thenAnswer(call -> {record = (ObjectNode) mapper.readTree(call.getArgument(4, String.class)); return 1;});
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor);
  }
  @Test void matchesInstanceBeforeApprovingAndUpdatesRevision() {
    when(client.instance("instance")).thenReturn(instance("APPROVED"));
    assertEquals("APPROVED", service.sync("o1", reader).path("status").asText());
    assertEquals("已批准", state.path("orders").get(0).path("status").asText());
    assertEquals(2, state.path("revision").asInt());
    verify(db).state(state);
  }

  @Test void forgedNewTaxOrderIsRejectedBeforeFeishuOrWarehouseRequests() {
    record = null;
    var proposed = state.deepCopy();
    ((ObjectNode) proposed.at("/orders/0")).put("taxDeclaration", true);
    state.withArray("orders").removeAll();
    var body = mapper.createObjectNode();
    body.set("data", proposed);
    assertEquals(403, assertThrows(ApiException.class, () -> service.createAndSubmit("o1", body, writer)).status());
    verifyNoInteractions(client, business, executor, jdbc);
  }

  @ParameterizedTest @ValueSource(booleans={false, true})
  void taxOrderOrFrozenTaxSnapshotHidesApprovalAndBlocksReplayAndRecovery(boolean snapshotOnly) throws Exception {
    var body = mapper.createObjectNode();
    body.set("data", state.deepCopy()); // A forged replay omits the tax marker.
    if (snapshotOnly) record.set("orderSnapshot", FeishuApprovalFixtures.order().put("taxDeclaration", true));
    else ((ObjectNode) state.at("/orders/0")).put("taxDeclaration", true);
    state.withArray("orders").add(FeishuApprovalFixtures.order().put("id", "ordinary"));
    var ordinary = mapper.createObjectNode().put("orderId", "ordinary").put("status", "PENDING");
    when(db.rows("SELECT payload FROM feishu_order_approvals ORDER BY order_id"))
        .thenReturn(List.of(Map.of("payload", record.toString()), Map.of("payload", ordinary.toString())));
    assertEquals(List.of("ordinary"), service.list(reader).stream().map(row -> row.path("orderId").asText()).toList());
    assertEquals(2, service.list(overseasReader).size());
    assertEquals(404, assertThrows(ApiException.class, () -> service.flow("o1", reader)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.sync("o1", reader)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.createAndSubmit("o1", body, writer)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.submit("o1", mapper.createObjectNode(), writer)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.cancel("o1", writer)).status());
    record.put("status", "UNKNOWN").remove("instanceCode");
    var retry = mapper.createObjectNode().put("retryOriginal", true).put("originalVersion", "uuid");
    assertEquals(404, assertThrows(ApiException.class, () -> service.submit("o1", retry, writer)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.cancel("o1", writer)).status());
    verifyNoInteractions(client, business, executor, jdbc);
  }

  @Test void schedulerCanStillApplyApprovedTaxOrdersAndQueueTheirTransfer() {
    var transfer = mock(OverseasTaxTransferService.class);
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, null, transfer);
    var order = (ObjectNode) state.at("/orders/0");
    order.put("taxDeclaration", true);
    record.set("orderSnapshot", order.deepCopy());
    when(db.rows(startsWith("SELECT payload FROM feishu_order_approvals\nWHERE status IN"), anyLong()))
        .thenReturn(List.of(Map.of("payload", record.toString())));
    when(client.instance("instance")).thenReturn(instance("APPROVED"));
    service.poll();
    assertEquals("已批准", order.path("status").asText());
    verify(transfer).enqueueApproved(eq(state), eq(order), any());
  }

  @Test void legacyTransferredTaxOrderCannotCreateOrReuseDomesticFeishuApproval() {
    ((ObjectNode) state.path("orders").get(0)).put("taxDeclaration", true);
    when(db.rows("SELECT order_id FROM overseas_tax_transfers WHERE order_id=?", "o1"))
        .thenReturn(List.of(Map.of("order_id", "o1")));
    var body = mapper.createObjectNode(); body.set("data", state.deepCopy());
    assertTrue(assertThrows(ApiException.class, () -> service.createAndSubmit("o1", body, overseasWriter))
        .getMessage().contains("已转交海外"));
    assertTrue(assertThrows(ApiException.class, () -> service.submit("o1", mapper.createObjectNode(), overseasWriter))
        .getMessage().contains("已转交海外"));
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void taxSubmissionUsesNativeDomesticApprovalAndFreezesOriginalInitiatorWithoutQueuingErpOrTransfer() throws Exception {
    record = null;
    var transfer = mock(OverseasTaxTransferService.class);
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, null, transfer);
    ((ObjectNode) state.path("orders").get(0)).put("taxDeclaration", true);
    when(client.definition("template")).thenReturn(FeishuApprovalFixtures.definition());
    when(business.saveForFeishuApproval(any(), eq(overseasWriter), eq("o1"))).thenAnswer(call -> {
      state = ((JsonNode) call.getArgument(0)).path("data").deepCopy(); return state;
    });
    var input = mapper.createObjectNode(); input.set("data", state.deepCopy());
    assertEquals("QUEUED", service.createAndSubmit("o1", input, overseasWriter).path("approval").path("status").asText());
    assertEquals("sales", record.path("submittedBy").asText());
    assertEquals("ou_actor", record.path("openId").asText());
    assertTrue(record.path("orderSnapshot").path("taxDeclaration").asBoolean());
    verify(transfer).validateSubmission(eq(state), eq(state.path("orders").get(0)), eq("sales"));
    verify(transfer, never()).enqueueApproved(any(), any(), any());
    verify(jdbc, never()).update(startsWith("INSERT INTO jst_credit_pushes"), any(Object[].class));
    verify(executor).execute(any(Runnable.class));
  }

  @ParameterizedTest @ValueSource(booleans={false, true})
  void taxNativeSubmissionPersistsVerifiedRecipientAndDiscountsBeforeTakingItsSnapshotAndCanReplay(boolean savedDraft) throws Exception {
    record = null;
    var transfer = mock(OverseasTaxTransferService.class);
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, null, transfer);
    var source = (ObjectNode) state.path("orders").get(0);
    source.put("taxDeclaration", true).put("status", savedDraft ? "草稿" : "审批中");
    source.withObject("approvalDraft").put("recipientName", "旧收货人").put("recipientPhone", "旧电话")
        .put("recipientAddress", "旧地址").put("creditFulfillment", false)
        .put("warehouseId", "15136229").put("warehouseName", "旧仓库");
    var definition = FeishuApprovalFixtures.definition();
    ((com.fasterxml.jackson.databind.node.ArrayNode) definition.at("/form/5/children")).addObject()
        .put("name", "折扣").put("type", "number").put("id", "discount").put("required", true);
    var fields = definition.withArray("form");
    fields.addObject().put("name", "收货人").put("type", "input").put("id", "recipientName").put("required", true);
    fields.addObject().put("name", "收货电话").put("type", "input").put("id", "recipientPhone").put("required", true);
    fields.addObject().put("name", "收货地址").put("type", "textarea").put("id", "recipientAddress").put("required", true);
    when(client.definition("template")).thenReturn(definition);
    when(client.create(eq("template"), eq("ou_actor"), anyString(), any())).thenReturn("instance");
    when(business.saveForFeishuApproval(any(), eq(overseasWriter), eq("o1"))).thenAnswer(call -> {
      state = ((JsonNode) call.getArgument(0)).path("data").deepCopy(); return state;
    });
    var details = mapper.createObjectNode().put("recipientName", " 新收货人 ").put("recipientPhone", " 13800138000 ")
        .put("recipientAddress", " 新收货地址 ").put("creditFulfillment", true).put("shopId", "untrusted-shop")
        .put("warehouseId", "5").put("warehouseName", "伪造仓库");
    details.putArray("discounts").add("2.500000");
    details.putObject("shipment").put("status", "已发货");
    doAnswer(call -> {
      assertSame(state, call.getArgument(0));
      assertSame(state.path("orders").get(0), call.getArgument(1));
      assertEquals("新收货人", state.at("/orders/0/approvalDraft/recipientName").asText());
      assertEquals(2.5, state.at("/orders/0/items/0/approvalDiscount").asDouble());
      return null;
    }).when(transfer).validateSubmission(any(), any(), eq("sales"));
    var body = mapper.createObjectNode(); body.set("data", state.deepCopy()); body.set("approval", details.deepCopy());
    var original = body.deepCopy();
    if (savedDraft) assertEquals("PENDING", service.submit("o1", details, overseasWriter).path("status").asText());
    else assertEquals("QUEUED", service.createAndSubmit("o1", body, overseasWriter).at("/approval/status").asText());
    var order = state.path("orders").get(0);
    assertEquals("16181624", order.at("/approvalDraft/warehouseId").asText());
    assertEquals("亿觅国际贸易有限公司", order.at("/approvalDraft/warehouseName").asText());
    String warehouseNote = "计划发货仓库：亿觅国际贸易有限公司（16181624）";
    if (savedDraft) verify(client).create(eq("template"), eq("ou_actor"), anyString(), argThat(form -> form.toString().contains(warehouseNote)));
    else assertTrue(record.path("form").toString().contains(warehouseNote));
    assertEquals("13800138000", order.at("/approvalDraft/recipientPhone").asText());
    assertEquals("新收货地址", order.at("/approvalDraft/recipientAddress").asText());
    assertEquals(2.5, order.at("/approvalDraft/discounts/0").asDouble());
    assertEquals(2.5, order.at("/items/0/approvalDiscount").asDouble());
    assertEquals(2, order.at("/items/0/qty").asInt()); assertEquals(12, order.at("/items/0/price").asInt());
    assertEquals(24, order.path("total").asInt()); assertEquals(0, order.path("paid").asInt());
    assertFalse(order.at("/approvalDraft/creditFulfillment").asBoolean());
    assertFalse(order.path("approvalDraft").has("shopId")); assertFalse(order.has("shipment"));
    assertEquals(mapper.readTree(order.toString()), record.path("orderSnapshot"));
    assertEquals(original, body);
    var sequence = inOrder(transfer, db);
    sequence.verify(transfer).validateSubmission(eq(state), eq(order), eq("sales"));
    sequence.verify(db).state(state);
    if (savedDraft) assertEquals("PENDING", service.submit("o1", details, overseasWriter).path("status").asText());
    else assertEquals("QUEUED", service.createAndSubmit("o1", original, overseasWriter).at("/approval/status").asText());
    verify(transfer, times(1)).validateSubmission(any(), any(), anyString());
    verify(transfer, never()).enqueueApproved(any(), any(), any());
    verify(client, times(savedDraft ? 1 : 0)).create(anyString(), anyString(), anyString(), any());
    verify(client, times(1)).definition("template");
  }

  @Test void anApprovedTaxTransferCanReplayItsOriginalDomesticRequestWithoutStartingAnotherApproval() {
    var order = (ObjectNode) state.path("orders").get(0); order.put("taxDeclaration", true).put("status", "已批准");
    record.put("status", "APPROVED"); record.set("orderSnapshot", order.deepCopy());
    when(db.rows("SELECT order_id FROM overseas_tax_transfers WHERE order_id=?", "o1"))
        .thenReturn(List.of(Map.of("order_id", "o1")));
    var body = mapper.createObjectNode(); body.set("data", state.deepCopy());
    assertEquals("APPROVED", service.createAndSubmit("o1", body, overseasWriter).at("/approval/status").asText());
    assertEquals("APPROVED", service.submit("o1", mapper.createObjectNode(), overseasWriter).path("status").asText());
    verifyNoInteractions(business, executor, jdbc);
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
    verify(client, never()).definition(anyString());
  }

  @Test void onlyActualDomesticApprovalQueuesTaxTransferOnceAfterApprovalPersistenceAndNeverQueuesErp() {
    var transfer = mock(OverseasTaxTransferService.class);
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, null, transfer);
    var order = (ObjectNode) state.path("orders").get(0); order.put("taxDeclaration", true);
    record.put("submittedBy", "sales"); record.set("orderSnapshot", order.deepCopy());
    when(client.instance("instance")).thenReturn(instance("APPROVED"));
    assertEquals("APPROVED", service.sync("o1", overseasReader).path("status").asText());
    assertEquals("已批准", order.path("status").asText()); assertEquals(0, order.path("paid").asInt());
    assertEquals("APPROVED", service.sync("o1", overseasReader).path("status").asText());
    var sequence = inOrder(jdbc, transfer);
    sequence.verify(jdbc).update(startsWith("INSERT INTO feishu_order_approvals"), eq("o1"), eq("APPROVED"), eq("instance"), anyString());
    sequence.verify(transfer).enqueueApproved(eq(state), eq(order), argThat(approval -> "sales".equals(approval.path("submittedBy").asText())
        && "APPROVED".equals(approval.path("status").asText())));
    verify(transfer, times(1)).enqueueApproved(any(), any(), any());
    verify(jdbc, never()).update(startsWith("INSERT INTO jst_credit_pushes"), any(Object[].class));
    verify(db, never()).receipt(any());
    verify(client, never()).create(anyString(), anyString(), anyString(), any());
  }

  @ParameterizedTest @ValueSource(strings={"PENDING", "REJECTED", "CANCELED"})
  void taxOrdersNeverTransferBeforeDomesticApprovalAndTerminalRejectionReturnsADraft(String result) {
    var transfer = mock(OverseasTaxTransferService.class);
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, null, transfer);
    ((ObjectNode) state.path("orders").get(0)).put("taxDeclaration", true);
    when(client.instance("instance")).thenReturn(instance(result));
    assertEquals(result, service.sync("o1", overseasReader).path("status").asText());
    assertEquals(result.equals("PENDING") ? "审批中" : "草稿", state.at("/orders/0/status").asText());
    verifyNoInteractions(transfer);
    verify(jdbc, never()).update(startsWith("INSERT INTO jst_credit_pushes"), any(Object[].class));
  }
  @Test void approvedCreditOrderKeepsItsRealPaidAmountAndEnqueuesOnlyOnce() throws Exception {
    var fixture = new JushuitanCreditPushPolicyTest();
    var order = fixture.order().put("status", "审批中");
    state.withArray("orders").removeAll().add(order);
    state.set("products", fixture.products());
    record.set("orderSnapshot", order.deepCopy());
    JushuitanCreditPushPolicy.markSubmission(record, order, state.path("products"), "sandbox");
    record.put("creditPushPolicyVersion",JushuitanCreditPushPolicy.VERSION);
    when(client.instance("instance")).thenReturn(instance("APPROVED"));
    var first = service.sync("o1", reader);
    assertEquals("APPROVED", first.path("status").asText());
    assertEquals("QUEUED", first.path("creditPush").path("status").asText());
    assertEquals("ON_ACCOUNT_TENDER", first.path("creditPush").path("accountingMode").asText());
    assertEquals(0, order.path("paid").asInt());
    assertEquals(first.path("creditPush").path("soId"), service.sync("o1", reader).path("creditPush").path("soId"));
    assertFalse(first.path("creditPush").has("orderSnapshot"));
    verify(client, times(1)).instance("instance");
    verify(db, never()).receipt(any());
  }
  @Test void mismatchedTemplateCannotApprove() {
    when(client.instance("instance")).thenReturn(instance("APPROVED").put("approval_code", "other"));
    assertThrows(ApiException.class, () -> service.sync("o1", reader));
    verify(db, never()).state(any(JsonNode.class));
  }
  @ParameterizedTest @ValueSource(strings={"REJECTED","CANCELED","DELETED"})
  void negativeTerminalResultsReturnTheOrderToDraft(String status) {
    when(client.instance("instance")).thenReturn(instance(status));
    assertEquals(status, service.sync("o1", reader).path("status").asText());
    assertEquals("草稿", state.path("orders").get(0).path("status").asText());
  }
  @Test void uncertainSubmissionUsesItsPersistedUuidForRecovery() {
    record.put("status", "UNKNOWN").remove("instanceCode");
    when(client.instance("uuid")).thenReturn(instance("APPROVED"));
    assertEquals("APPROVED", service.sync("o1", reader).path("status").asText());
    verify(client, never()).create(any(), any(), any(), any());
  }

  @ParameterizedTest @ValueSource(booleans={false, true})
  void originalPrepaymentRetryNeverRebuildsRowsOrRechecksDisabledMethods(boolean detailed) {
    var order = (ObjectNode) state.path("orders").get(0);
    order.put("type", "预收款订单").put("total", 300).put("method", detailed ? "组合收款" : "旧账户");
    if (detailed) {
      var rows = order.putArray("paymentDetails");
      rows.addObject().put("method", "银行转账").put("amount", 100).put("receiptDate", "2026-11-17");
      rows.addObject().put("method", "POS").put("amount", 200).put("receiptDate", "2026-11-18");
      PrepaymentPaymentDetails.normalize(order);
    }
    var before = order.deepCopy();
    record.put("status", "UNKNOWN").remove("instanceCode");
    var frozen = mapper.createArrayNode(); frozen.addObject().put("id", "old-field").put("type", "textarea").put("value", "原类别/原明细/原金额");
    record.set("form", frozen.deepCopy()); record.set("orderSnapshot", order.deepCopy());
    when(client.create(eq("template"), eq("ou_actor"), eq("uuid"), any(com.fasterxml.jackson.databind.node.ArrayNode.class))).thenReturn("instance");
    doThrow(new ApiException("方式已停用")).when(business).requireEnabledPaymentMethod(any());
    var result = service.submit("o1", mapper.createObjectNode().put("retryOriginal", true).put("originalVersion", "uuid"), writer);
    assertEquals("PENDING", result.path("status").asText());
    verify(client).create("template", "ou_actor", "uuid", frozen);
    verify(client, never()).definition(anyString()); verify(business, never()).requireEnabledPaymentMethod(any());
    assertEquals(before, order); assertEquals(detailed, order.has("paymentDetails"));
    verify(db, never()).receipt(any());
  }

  @Test void approvingAPrepaymentProposalOnlyChangesApprovalStatusAndNeverCreatesCash() {
    var order = (ObjectNode) state.path("orders").get(0);
    order.put("type", "预收款订单").put("method", "组合收款").put("total", 300);
    var rows = order.putArray("paymentDetails");
    rows.addObject().put("method", "银行转账").put("amount", 100).put("receiptDate", "2026-11-17");
    rows.addObject().put("method", "POS").put("amount", 200).put("receiptDate", "2026-11-18");
    PrepaymentPaymentDetails.normalize(order);
    var originalRows = order.path("paymentDetails").deepCopy();
    when(client.instance("instance")).thenReturn(instance("APPROVED"));
    assertEquals("APPROVED", service.sync("o1", reader).path("status").asText());
    assertEquals("已批准", order.path("status").asText()); assertEquals(0, order.path("paid").asInt());
    assertEquals(originalRows, order.path("paymentDetails"));
    assertEquals(0, state.path("customers").get(0).path("balance").asInt());
    verify(db, never()).receipt(any());
  }
  @ParameterizedTest @ValueSource(strings={"QUEUED","SUBMITTING","PENDING","UNKNOWN","APPROVED"})
  void repeatedSaveAndSubmitReturnsTheExistingSubmission(String status) {
    record.put("status", status).put("leaseUntil", Long.MAX_VALUE);
    assertEquals(status, service.createAndSubmit("o1", mapper.createObjectNode().set("data", state.deepCopy()), writer).path("approval").path("status").asText());
    verify(client, never()).definition(anyString());
    verifyNoInteractions(business, executor, jdbc);
  }
  @Test void duplicateOrderNumberFromAnotherRequestDoesNotReuseTheApproval() {
    var input = mapper.createObjectNode();
    var data = state.deepCopy();
    ((ObjectNode) data.path("orders").get(0)).put("approvalRequestId", "different-request");
    input.set("data", data);
    assertEquals(409, assertThrows(ApiException.class, () -> service.createAndSubmit("o1", input, writer)).status());
    verifyNoInteractions(business, executor, jdbc);
  }

  @Test void planningWarehouseUsesTheRealNameAndOriginalPayloadRetryDoesNotReadOrDispatchAgain() throws Exception {
    record = null;
    var directory = mock(JushuitanService.class);
    when(directory.warehouses()).thenReturn(mapper.readTree("[{\"id\":5,\"name\":\"可信发货仓\"}]"));
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, directory);
    when(client.definition("template")).thenReturn(FeishuApprovalFixtures.definition());
    when(business.saveForFeishuApproval(any(), eq(writer), eq("o1"))).thenAnswer(call -> {
      state = ((JsonNode) call.getArgument(0)).path("data").deepCopy(); return state;
    });
    var input = mapper.createObjectNode(); input.set("data", state.deepCopy());
    ((ObjectNode) input.path("data").path("orders").get(0)).putObject("approvalDraft")
        .put("warehouseId", "5").put("warehouseName", "伪造仓库名称");
    input.putObject("approval").put("warehouseId", "5").put("warehouseName", "已过时的名称");
    var original = input.deepCopy();
    assertEquals("QUEUED", service.createAndSubmit("o1", input, writer).path("approval").path("status").asText());
    String uuid = record.path("uuid").asText();
    assertEquals("可信发货仓", state.path("orders").get(0).path("approvalDraft").path("warehouseName").asText());
    assertTrue(record.path("form").toString().contains("计划发货仓库：可信发货仓（5）"));
    assertEquals(original, input, "Server normalization must not mutate the caller's frozen retry payload");
    assertEquals("QUEUED", service.createAndSubmit("o1", original, writer).path("approval").path("status").asText());
    record.put("status", "UNKNOWN");
    assertEquals("UNKNOWN", service.createAndSubmit("o1", original, writer).path("approval").path("status").asText());
    assertEquals(uuid, record.path("uuid").asText());
    verify(directory, times(1)).warehouses();
    verify(business, times(1)).saveForFeishuApproval(any(), eq(writer), eq("o1"));
    verify(executor, times(1)).execute(any(Runnable.class));
    verify(client, never()).create(any(), any(), any(), any());
  }

  @Test void warehouseDirectoryFailureOrMismatchedIdsCannotSaveTheOrderOrQueue() throws Exception {
    record = null;
    var directory = mock(JushuitanService.class);
    service = new FeishuSalesApprovalService(db, client, mapper, manager, business, executor, directory);
    var input = mapper.createObjectNode(); input.set("data", state.deepCopy());
    ((ObjectNode) input.path("data").path("orders").get(0)).putObject("approvalDraft").put("warehouseId", "5");
    input.putObject("approval").put("warehouseId", "6");
    assertThrows(ApiException.class, () -> service.createAndSubmit("o1", input, writer));
    verifyNoInteractions(directory, business, executor, jdbc);
    input.withObject("approval").put("warehouseId", "5");
    when(directory.warehouses()).thenThrow(new ApiException(503, "仓库目录暂不可用"));
    assertThrows(ApiException.class, () -> service.createAndSubmit("o1", input, writer));
    verifyNoInteractions(business, executor, jdbc);
    assertNull(record);
    assertFalse(state.path("orders").get(0).has("approvalDraft"));
    verify(client, never()).definition(any());
  }
  @Test void anotherInitiatorCannotClaimAnExistingSubmission() {
    record.put("openId", "ou_another_actor");
    var input = mapper.createObjectNode(); input.set("data", state.deepCopy());
    assertEquals(409, assertThrows(ApiException.class, () -> service.createAndSubmit("o1", input, writer)).status());
    verifyNoInteractions(business, executor, jdbc);
  }
  @Test void staleTerminalRetryCannotStartAnotherApproval() {
    record.put("status", "REJECTED");
    assertEquals(409, assertThrows(ApiException.class,
        () -> service.createAndSubmit("o1", mapper.createObjectNode(), writer)).status());
    verify(client, never()).definition(anyString());
  }
  @Test void permissionFailureInDefinitionLeavesOrderUnsaved() throws Exception {
    record = null;
    var input = mapper.createObjectNode(); input.set("data", state);
    when(client.definition("template")).thenThrow(new ApiException(503, "缺少飞书审批权限"));
    assertThrows(ApiException.class, () -> service.createAndSubmit("o1", input, writer));
    verifyNoInteractions(business, executor, jdbc);
  }
  @Test void configReportsMissingRemotePermissionAsUnavailable() {
    when(client.enabled()).thenReturn(true);
    when(client.enabled("销售订单")).thenReturn(true);
    when(client.definition("template")).thenThrow(new ApiException(503, "缺少飞书审批权限"));
    var config = service.config(writer);
    assertEquals(false, config.get("salesCanSubmit"));
    assertEquals("缺少飞书审批权限", config.get("salesMessage"));
  }
  @Test void missingDefinitionsNeverMakeOrdinaryApprovalOptional() {
    var config = service.config(writer);
    assertEquals(true, config.get("required"));
    assertEquals(false, config.get("salesEnabled"));
    assertEquals(false, config.get("prepaymentEnabled"));
    assertEquals(false, config.get("canSubmit"));
    verify(client, never()).definition(anyString());
  }
  @Test void configExposesRequiredRecipientAndDiscountFieldsFromTheActualSalesShape() throws Exception {
    when(client.enabled("销售订单")).thenReturn(true);
    when(client.definition("template")).thenReturn(FeishuDomesticApprovalTemplateTest.definition("sales"));
    var config = service.config(writer);
    assertEquals(true, config.get("salesReady"));
    assertEquals(true, config.get("salesRecipientRequired"));
    assertEquals(true, config.get("salesDiscountRequired"));
  }
  @Test void configRecognizesTheActualPrepaymentFormWithItsServerChosenCategory() throws Exception {
    when(client.enabled("预收款订单")).thenReturn(true);
    when(client.definition("template")).thenReturn(FeishuDomesticApprovalTemplateTest.definition("prepayment"));
    var config = service.config(writer);
    assertEquals(true, config.get("prepaymentReceiptForm"));
    assertEquals(List.of("销售收入"), config.get("prepaymentReceiptCategories"));
  }
  @Test void aPrepaymentTemplateWithoutSalesIncomeIsUnavailableBeforeSubmission() throws Exception {
    when(client.enabled("预收款订单")).thenReturn(true);
    var definition = FeishuDomesticApprovalTemplateTest.definition("prepayment");
    for (var widget : definition.path("form")) if ("收款类别".equals(widget.path("name").asText()))
      for (var option : widget.path("option")) if ("销售收入".equals(option.path("text").asText()))
        ((ObjectNode) option).put("text", "服务收入2");
    when(client.definition("template")).thenReturn(definition);
    var config = service.config(writer);
    assertEquals(false, config.get("prepaymentReady"));
    assertEquals(false, config.get("prepaymentCanSubmit"));
    assertTrue(config.get("prepaymentMessage").toString().contains("销售收入"));
  }
  @Test void legacyPrepaymentTemplateWithoutAReceiptCategoryRemainsAvailable() throws Exception {
    when(client.enabled("预收款订单")).thenReturn(true);
    when(client.definition("template")).thenReturn(FeishuApprovalFixtures.definition());
    var config = service.config(writer);
    assertEquals(true, config.get("prepaymentReady"));
    assertEquals(false, config.get("prepaymentReceiptForm"));
  }
  @Test void malformedSalesTemplateDoesNotPreventUsingTheValidPrepaymentConfiguration() throws Exception {
    when(client.enabled(anyString())).thenReturn(true);
    when(client.approvalCode("销售订单")).thenReturn("broken-sales");
    when(client.approvalCode("预收款订单")).thenReturn("valid-prepayment");
    when(client.definition("broken-sales")).thenReturn(mapper.createObjectNode().put("form", "not JSON"));
    when(client.definition("valid-prepayment")).thenReturn(FeishuDomesticApprovalTemplateTest.definition("prepayment"));
    var config = service.config(writer);
    assertEquals(false, config.get("salesReady"));
    assertEquals(false, config.get("salesCanSubmit"));
    assertEquals(true, config.get("prepaymentReady"));
    assertEquals(true, config.get("prepaymentCanSubmit"));
  }
  @Test void flowResolvesUnboundApproversThroughTheDirectory() {
    var remote = instance("PENDING");
    remote.putArray("task_list").addObject().put("id", "task").put("node_id", "node").put("node_name", "负责人审批")
        .put("open_id", "ou_manager").put("status", "PENDING");
    when(client.instance("instance")).thenReturn(remote);
    when(client.userNames(anySet())).thenReturn(Map.of("ou_manager", "李经理"));
    var flow = service.flow("o1", reader);
    assertEquals("李经理", flow.path("nodes").get(0).path("tasks").get(0).path("name").asText());
    assertFalse(flow.toString().contains("ou_manager"));
  }
  @ParameterizedTest @ValueSource(strings={"销售订单", "海外提货单", "预收款订单"})
  void unsubmittedUnpaidOrdersCanBeCanceledWithoutAnyExternalWrite(String type) {
    record = null; ((ObjectNode) state.path("orders").get(0)).put("type", type).put("status", "草稿");
    var result = service.cancel("o1", writer);
    assertEquals("已取消", result.path("state").path("orders").get(0).path("status").asText());
    assertTrue(result.path("approval").isNull());
    verify(client, never()).cancel(any(), any(), any()); verify(client, never()).instance(any());
  }
  @Test void queuedCancellationStopsDispatchBeforeAnyApprovalExists() {
    record.put("status", "QUEUED").remove("instanceCode");
    assertEquals("已取消", service.cancel("o1", writer).path("state").path("orders").get(0).path("status").asText());
    assertEquals("CANCELED", record.path("status").asText());
    verify(client, never()).cancel(any(), any(), any());
  }
  @Test void pendingCancellationUsesTheOriginalInitiatorAndRequiresConfirmedWithdrawal() {
    when(client.instance("instance")).thenReturn(instance("PENDING"), instance("CANCELED"));
    var response = service.cancel("o1", writer);
    assertEquals("已取消", response.path("state").path("orders").get(0).path("status").asText());
    assertEquals("CANCELED", response.path("approval").path("status").asText());
    service.cancel("o1", writer);
    verify(client, times(1)).cancel("template", "instance", "ou_actor");
  }
  @Test void anotherInitiatorCannotWithdrawAPendingApproval() {
    record.put("openId", "ou_other");
    assertEquals(403, assertThrows(ApiException.class, () -> service.cancel("o1", writer)).status());
    verify(client, never()).cancel(any(), any(), any());
  }
  @Test void aLostWithdrawalResponseIsCompletedByLaterSynchronization() {
    when(client.instance("instance")).thenReturn(instance("PENDING"));
    doThrow(new ApiException(502, "撤回结果待确认")).when(client).cancel(any(), any(), any());
    assertThrows(ApiException.class, () -> service.cancel("o1", writer));
    assertEquals("sales", record.path("cancelRequestedBy").asText());
    assertEquals("审批中", state.path("orders").get(0).path("status").asText());
    when(client.instance("instance")).thenReturn(instance("CANCELED"));
    assertEquals("CANCELED", service.sync("o1", reader).path("status").asText());
    assertEquals("已取消", state.path("orders").get(0).path("status").asText());
    assertFalse(record.has("cancelRequestedBy"));
  }
  @Test void approvalPassingDuringWithdrawalIsAppliedButCannotBeCanceled() {
    when(client.instance("instance")).thenReturn(instance("APPROVED"));
    assertEquals(409, assertThrows(ApiException.class, () -> service.cancel("o1", writer)).status());
    assertEquals("已批准", state.path("orders").get(0).path("status").asText());
    verify(client, never()).cancel(any(), any(), any());
  }
  @Test void unknownSubmissionIsRecoveredBeforeWithdrawal() {
    record.put("status", "UNKNOWN").remove("instanceCode");
    when(client.instance("uuid")).thenReturn(instance("PENDING"));
    when(client.instance("instance")).thenReturn(instance("PENDING"), instance("CANCELED"));
    assertEquals("已取消", service.cancel("o1", writer).path("state").path("orders").get(0).path("status").asText());
    verify(client).instance("uuid"); verify(client).cancel("template", "instance", "ou_actor");
    verify(client, never()).create(any(), any(), any(), any());
  }
  @Test void anExistingFinancialJournalBlocksCancellationEvenWhenPaidIsZero() {
    when(db.rows("SELECT id FROM receipts WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.order'))=? LIMIT 1", "o1"))
        .thenReturn(List.of(Map.of("id", "refund-history")));
    assertThrows(ApiException.class, () -> service.cancel("o1", writer));
    verify(client, never()).cancel(any(), any(), any());
  }
  @Test void aNewExternalLinkDuringWithdrawalDoesNotCancelTheLinkedOrder() {
    when(client.instance("instance")).thenReturn(instance("PENDING"), instance("CANCELED"));
    doAnswer(call -> {
      when(db.rows(startsWith("SELECT order_id FROM jst_shipments"), eq("o1"), eq("o1"), eq("o1"), eq("o1")))
          .thenReturn(List.of(Map.of("order_id", "o1")));
      return null;
    }).when(client).cancel(any(), any(), any());
    assertEquals(409, assertThrows(ApiException.class, () -> service.cancel("o1", writer)).status());
    assertEquals("草稿", state.path("orders").get(0).path("status").asText());
    assertEquals("CANCELED", record.path("status").asText());
    assertTrue(record.path("message").asText().contains("聚水潭关联"));
  }

  private ObjectNode instance(String status) {
    return mapper.createObjectNode().put("approval_code", "template").put("open_id", "ou_actor")
        .put("instance_code", "instance").put("uuid", "uuid").put("status", status);
  }
}
