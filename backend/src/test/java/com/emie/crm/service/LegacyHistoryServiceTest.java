package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class LegacyHistoryServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor operator = new Actor("migration", "管理员", Set.of("business.read", "business.write", "payment.write", "system.manage"));
  private CrmRepository db;
  private JdbcTemplate jdbc;
  private LegacyHistoryService service;
  private ObjectNode state;
  private ObjectNode policy;
  private String batch;
  private String batchInput;
  private final List<JsonNode> nativeReceipts = new ArrayList<>();
  private final List<JsonNode> historicalReceipts = new ArrayList<>();

  @BeforeEach void setup() throws Exception {
    state = (ObjectNode)mapper.readTree("""
      {"revision":7,"customers":[{"id":"c1","name":"已有客户","balance":0}],
       "products":[{"id":"p1","name":"现有ERP商品","source":"jushuitan","enabled":true,"jstEnvironment":"production","jstSku":"SKU-1"}],"orders":[]}
      """);
    nativeReceipts.clear(); historicalReceipts.clear(); batch = null; batchInput = null; policy = null;
    db = mock(CrmRepository.class); jdbc = mock(JdbcTemplate.class);
    when(db.jdbc()).thenReturn(jdbc);
    when(db.state(anyBoolean())).thenAnswer(call -> state.deepCopy());
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.array()).thenAnswer(call -> mapper.createArrayNode());
    when(db.tree(any())).thenAnswer(call -> mapper.valueToTree(call.getArgument(0)));
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree((String)call.getArgument(0)));
    when(db.encode(any())).thenAnswer(call -> mapper.writeValueAsString(call.getArgument(0)));
    when(db.documents(eq("receipts"), anyBoolean(), eq(0))).thenAnswer(call -> List.copyOf(nativeReceipts));
    when(db.rows(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.contains("SHA2(payload,256)")) {
        if (sql.contains("FROM legacy_history_order_policy")) return policy == null ? List.of()
            : List.of(Map.of("order_id", policy.path("orderId").asText(), "payload_sha256", hash(encode(policy))));
        if (sql.contains("FROM legacy_history_batches")) return batch == null ? List.of()
            : List.of(Map.of("source_sha256", "a".repeat(64), "input_sha256", batchInput, "payload_sha256", hash(batch)));
        return List.of();
      }
      if (sql.startsWith(LegacyHistoryPolicy.POLICY_SELECT)) return policy == null ? List.of()
          : List.of(Map.of("order_id", policy.path("orderId").asText(), "payload", mapper.writeValueAsString(policy)));
      if (sql.contains("FROM legacy_history_order_policy")) return policy == null ? List.of()
          : List.of(Map.of("orderId", policy.path("orderId").asText(), "payload", mapper.writeValueAsString(policy)));
      if (sql.contains("legacy_history_batches WHERE")) return batch == null ? List.of()
          : List.of(Map.of("input_sha256", batchInput, "payload", batch));
      if (sql.equals("SELECT payload FROM legacy_history_receipts ORDER BY id"))
        return historicalReceipts.stream().map(row -> Map.<String,Object>of("payload", encode(row))).toList();
      if (sql.contains("JOIN feishu_identities")) return List.of(Map.of("name", "current-owner", "displayName", "现任负责人"));
      return List.of();
    });
    doAnswer(call -> { state = ((JsonNode)call.getArgument(0)).deepCopy(); return null; }).when(db).state(any(JsonNode.class));
    when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.startsWith("INSERT INTO legacy_history_batches")) { batchInput = call.getArgument(2); batch = call.getArgument(3); }
      if (sql.startsWith("UPDATE legacy_history_order_policy")) policy = (ObjectNode)mapper.readTree((String)call.getArgument(1));
      return 1;
    });
    service = new LegacyHistoryService(db); ReflectionTestUtils.setField(service, "feishuAppId", "current-app");
  }
  private String encode(JsonNode row) { try { return mapper.writeValueAsString(row); } catch (Exception invalid) { throw new RuntimeException(invalid); } }
  private String hash(String text) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); } catch (Exception invalid) { throw new RuntimeException(invalid); } }
  private ObjectNode input() throws Exception {
    return (ObjectNode)mapper.readTree("""
      {"expectedRevision":7,"source":{"baseToken":"base1","sha256":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
       "cutoffDate":"2026-12-09","historicalFundsIncludedInOpening":true},"records":[
       {"id":"raw-order","tableId":"tblOrders","recordId":"recOrder","tableName":"销售订单信息","payload":{"columns":[],"values":{"备注":"保留原值"},"originalRecord":{}}},
       {"id":"raw-receipt","tableId":"tblReceipts","recordId":"recReceipt","tableName":"订单收款明细","payload":{"columns":[],"values":{},"originalRecord":{}}}],
       "projections":{"products":[],"orders":[{"id":"history-order-recOrder","orderNumber":"OLD-001","customerId":"c1","customer":"已有客户",
       "owner":"原签单标签","type":"销售订单","status":"草稿","total":100,"paid":50,"created":"2026-01-02","items":[{"product":"p1","qty":1,"price":100}],
       "legacySource":{"system":"legacy-feishu-crm","baseToken":"base1","tableId":"tblOrders","recordId":"recOrder","reportingExcluded":false,"paidBaseline":50}}],
       "receipts":[{"id":"history-receipt-recReceipt","orderId":"history-order-recOrder","orderNumber":"OLD-001","customerId":"c1","customer":"已有客户","owner":"原签单标签","amount":50,"method":"原方式","type":"历史收款","time":"2026-01-02","receivedOn":"2026-01-02",
       "legacySource":{"system":"legacy-feishu-crm","tableId":"tblReceipts","recordId":"recReceipt"}}],
       "targets":[{"month":"2026-01","owner":"历史显示标签","amount":100}],
       "orderPolicies":[{"orderId":"history-order-recOrder","payload":{"issues":[],"approvalReady":true,"shipmentVerified":true}}]}}
      """);
  }
  private void importedOrder(ObjectNode input) {
    ((ArrayNode)state.path("orders")).add(input.path("projections").path("orders").get(0).deepCopy());
    policy = mapper.createObjectNode().put("orderId", "history-order-recOrder").put("approvalReady", true)
        .put("shipmentVerified", false).put("independentOrderConfirmed", true).put("baselinePaid", 50);
    policy.set("baseline", state.path("orders").get(0).deepCopy()); policy.set("originalBaseline", state.path("orders").get(0).deepCopy()); policy.putArray("issues");
  }

  private ObjectNode completedOrder() throws Exception {
    importedOrder(input());
    var order = (ObjectNode)state.at("/orders/0");
    order.put("status", "已批准").put("paid", 100);
    ((ObjectNode)order.path("legacySource")).put("workflowCompleted", true).put("paidBaseline", 100);
    policy.put("baselinePaid", 100).put("approvalReady", true).put("shipmentVerified", true)
        .put("noPreviousShipmentConfirmed", true).put("noExistingErpOrderConfirmed", true);
    policy.set("baseline", order.deepCopy());
    return order;
  }

  @Test void previewIsReadOnlyAndDoesNotFabricatePaymentApprovalOrShipment() throws Exception {
    ObjectNode before = state.deepCopy(); var result = service.preview(input(), "b".repeat(64), operator);
    assertEquals(1, result.path("orders").asInt()); assertEquals(1, result.path("approvalReadyOrders").asInt());
    assertEquals(0, result.path("shipmentVerifiedOrders").asInt()); assertEquals(before, state);
    verifyNoInteractions(jdbc); verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @Test void historicalDecimalUnitPriceCanPassTheApprovalContractGate() throws Exception {
    var input = input(); var order = (ObjectNode) input.at("/projections/orders/0");
    order.put("total", "1285.00");
    ((ObjectNode) order.at("/items/0")).put("qty", "30").put("price", "42.8333");
    importedOrder(input);
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireApprovalReady(db, state.path("orders").get(0)));
    verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @Test void historicalFinancialContractSumsBeforeRoundingAndRejectsInvalidPrices() throws Exception {
    var order = (ObjectNode) input().at("/projections/orders/0");
    order.put("total", "0.01").put("paid", 0);
    var lines = order.putArray("items");
    for (int i = 0; i < 2; i++) lines.addObject().put("product", "p1").put("qty", "1").put("price", "0.0049");
    assertTrue(LegacyHistoryPolicy.validFinancialContract(order));
    order.put("total", "0.00"); assertFalse(LegacyHistoryPolicy.validFinancialContract(order));
    order.put("type", "预收款订单");
    for (String price : List.of("-1", "1.1234567", "999999999999.990001")) {
      ((ObjectNode) lines.get(0)).put("price", price);
      assertFalse(LegacyHistoryPolicy.validFinancialContract(order), price);
    }
  }

  @Test void commitPreservesExistingMoneyAndReplaysIdenticalBatchWithoutWrites() throws Exception {
    var input = input(); JsonNode originalCustomers = state.path("customers").deepCopy(), originalProducts = state.path("products").deepCopy();
    var result = service.commit(input, "b".repeat(64), operator);
    assertEquals(8, state.path("revision").asLong()); assertEquals(originalCustomers, state.path("customers")); assertEquals(originalProducts, state.path("products"));
    assertEquals("草稿", state.at("/orders/0/status").asText()); assertEquals(50, state.at("/orders/0/paid").asInt());
    verify(db, never()).receipt(any()); verify(jdbc, never()).update(startsWith("INSERT INTO receipts"), any(Object[].class));
    clearInvocations(jdbc, db);
    assertTrue(service.commit(input, "b".repeat(64), operator).path("alreadyImported").asBoolean());
    verifyNoInteractions(jdbc); verify(db, never()).state(any(JsonNode.class));
    assertThrows(ApiException.class, () -> service.commit(input, "c".repeat(64), operator));
  }

  @Test void targetConflictDuplicateSourceAndWrongRevisionRefuseBeforeAnyWrite() throws Exception {
    var staleInput = input(); staleInput.put("expectedRevision", 6);
    assertEquals(409, assertThrows(ApiException.class, () -> service.preview(staleInput, "b".repeat(64), operator)).status());
    var duplicate = input(); ((ArrayNode)duplicate.path("records")).add(duplicate.path("records").get(0).deepCopy());
    assertThrows(ApiException.class, () -> service.preview(duplicate, "b".repeat(64), operator));
    when(db.rows(startsWith("SELECT month_key FROM sales_targets"), any(Object[].class))).thenReturn(List.of(Map.of("month_key", "2026-01")));
    assertThrows(ApiException.class, () -> service.preview(input(), "b".repeat(64), operator));
    verifyNoInteractions(jdbc); verify(db, never()).state(any(JsonNode.class));
  }

  @Test void approvalAndReceiptArePossibleButShipmentRequiresSeparateEvidence() throws Exception {
    importedOrder(input()); var order = (ObjectNode)state.path("orders").get(0);
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireApprovalReady(db, order));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order));
    order.put("status", "已批准");
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireReceiptReady(db, order));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireShipmentReady(db, order));
    order.put("total", 200);
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireApprovalReady(db, order));
  }

  private ObjectNode restoredReceivable() throws Exception {
    importedOrder(input());
    var order = (ObjectNode)state.at("/orders/0");
    order.put("status", "已批准");
    var source = (ObjectNode)order.path("legacySource");
    source.put("originalAppApprovalStatus", "已批准").put("originalCollectionStatus", "待回款")
        .put("workflowCompleted", false).putArray("issues").add("productUnverified");
    policy.put("approvalReady", false).put("independentOrderConfirmed", false);
    policy.set("issues", source.path("issues").deepCopy());
    policy.set("baseline", order.deepCopy());
    return order;
  }

  @Test void restoredReceivableAllowsOnlyNewMoneyAndKeepsSalesShipmentAndRestoreGates() throws Exception {
    var order = restoredReceivable();
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireReceiptReady(db, order));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireApprovalReady(db, order));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireShipmentReady(db, order));
    var next = state.deepCopy();
    var changed = (ObjectNode)next.at("/orders/0");
    changed.put("paid", 75).put("method", "转账");
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.protectStateSave(db, state, next));
    var business = new BusinessService(db, mock(AssetService.class));
    when(db.rows("SELECT id FROM payment_methods WHERE name=? AND status='启用'", "转账"))
        .thenReturn(List.of(Map.of("id", "transfer")));
    var body = mapper.createObjectNode().put("revision", 7);
    body.set("data", next);
    ReflectionTestUtils.setField(business, "feishuReceiptApprovalCode", "configured");
    assertThrows(ApiException.class, () -> business.save(body, operator));
    verify(db, never()).receipt(any());
    ReflectionTestUtils.setField(business, "feishuReceiptApprovalCode", "");
    business.save(body, operator);
    verify(db).receipt(argThat(r -> r.path("amount").asInt() == 25));
    assertEquals(50, policy.path("baselinePaid").asInt());
    assertEquals(75, state.at("/orders/0/paid").asInt());
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireReceiptReady(db, state.at("/orders/0")));
    body.put("revision", 8);
    for (int paid : List.of(70, 101)) {
      changed.put("paid", paid);
      assertThrows(ApiException.class, () -> business.save(body, operator));
    }
    verify(db, times(1)).receipt(any());
  }

  @Test void productMappingExceptionDoesNotClearOtherIssuesOrChangeTheApprovedContract() throws Exception {
    var order = restoredReceivable();
    var issues = (ArrayNode)policy.path("issues");
    for (String code : List.of("possibleDuplicate", "customerUnverified", "invalidLines", "precision",
        "receiptAmountUnresolved", "unknownIssue")) {
      issues.addObject().put("code", code);
      assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order), code);
      issues.remove(1);
    }
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order.deepCopy().put("paid", 49)));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order.deepCopy().put("customerId", "c2")));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order.deepCopy().put("status", "草稿")));
    ((ObjectNode)order.at("/items/0")).put("price", 99);
    policy.set("baseline", order.deepCopy());
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order));
  }

  @Test void archivedProductRequiresAnExplicitApprovedAndOpenSourceWithConsistentPaidBaseline() throws Exception {
    var order = restoredReceivable();
    for (var patch : List.of(
        db.object().put("originalAppApprovalStatus", "已驳回"), db.object().put("originalCollectionStatus", "待批准"),
        db.object().put("originalCollectionStatus", "已回款"), db.object().put("workflowCompleted", "false"),
        db.object().put("workflowCompleted", true), db.object().put("reportingExcluded", true),
        db.object().put("paidBaseline", 0))) {
      var changed = order.deepCopy();
      ((ObjectNode)changed.path("legacySource")).setAll(patch);
      policy.set("baseline", changed.deepCopy());
      assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, changed), patch.toString());
    }
    policy.set("baseline", order.deepCopy().put("status", "草稿"));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order));
  }

  @Test void completionRequiresBooleanTrueOnAnImportedOrder() throws Exception {
    assertFalse(LegacyHistoryPolicy.completed(null));
    var order = (ObjectNode)input().at("/projections/orders/0");
    var source = (ObjectNode)order.path("legacySource");
    assertFalse(LegacyHistoryPolicy.completed(order));
    source.put("workflowCompleted", false); assertFalse(LegacyHistoryPolicy.completed(order));
    source.put("workflowCompleted", "true"); assertFalse(LegacyHistoryPolicy.completed(order));
    source.put("workflowCompleted", 1); assertFalse(LegacyHistoryPolicy.completed(order));
    source.put("workflowCompleted", true); assertTrue(LegacyHistoryPolicy.completed(order));
    source.put("system", "ordinary-crm"); assertFalse(LegacyHistoryPolicy.completed(order));
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireApprovalReady(db, order));
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireReceiptReady(db, order));
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireShipmentReady(db, order));
    verifyNoInteractions(db, jdbc);
  }

  @Test void completedHistoryCannotApproveReceiveOrShipEvenWhenItsPolicyWasReady() throws Exception {
    var order = completedOrder();
    assertTrue(assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireApprovalReady(db, order)).getMessage().contains("流程已完成"));
    assertTrue(assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, order)).getMessage().contains("流程已完成"));
    assertTrue(assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireShipmentReady(db, order)).getMessage().contains("流程已完成"));
    verifyNoInteractions(db, jdbc);
  }

  @Test void completedHistoryCannotReopenThroughOwnerOnlyReviewOrRemapping() throws Exception {
    completedOrder(); JsonNode before = state.deepCopy(), oldPolicy = policy.deepCopy();
    var ownerOnly = mapper.createObjectNode().put("revision", 7).put("ownerAccount", "current-owner");
    assertTrue(assertThrows(ApiException.class, () -> service.review("history-order-recOrder", ownerOnly, operator)).getMessage().contains("流程已完成"));
    var mapping = mapper.createObjectNode().put("revision", 7).put("customerId", "c1")
        .put("evidence", "用户核对历史客户商品并要求继续办理")
        .put("independentOrderConfirmed", true).put("noPreviousShipmentConfirmed", true).put("noExistingErpOrderConfirmed", true);
    mapping.putArray("items").addObject().put("index", 0).put("productId", "p1");
    assertTrue(assertThrows(ApiException.class, () -> service.review("history-order-recOrder", mapping, operator)).getMessage().contains("流程已完成"));
    assertEquals(before, state); assertEquals(oldPolicy, policy);
    verifyNoInteractions(jdbc); verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @Test void unchangedCompletedHistoryDoesNotBlockOtherBusinessOrReplayHistoricalMoney() throws Exception {
    JsonNode order = completedOrder().deepCopy(), customers = state.path("customers").deepCopy();
    policy.put("approvalReady", false).put("shipmentVerified", false);
    var next = state.deepCopy();
    ((ArrayNode)next.path("orders")).addObject().put("id", "new-ordinary-draft").put("customerId", "c1")
        .put("customer", "已有客户").put("owner", "原签单标签").put("type", "销售订单").put("status", "草稿")
        .put("total", 20).put("paid", 0).putArray("items").addObject().put("product", "p1").put("qty", 1).put("price", 20);
    var body = mapper.createObjectNode().put("revision", 7); body.set("data", next);
    var saved = new BusinessService(db, mock(AssetService.class)).save(body, operator);
    assertEquals(2, saved.path("orders").size()); assertEquals(order, saved.at("/orders/0"));
    assertTrue(LegacyHistoryPolicy.same(customers, saved.path("customers")));
    assertEquals(50, policy.at("/originalBaseline/paid").asInt());
    verify(db, never()).receipt(any());
    verify(jdbc, never()).update(startsWith("INSERT INTO feishu_order_approvals"), any(Object[].class));
    verify(jdbc, never()).update(startsWith("INSERT INTO jst_credit_pushes"), any(Object[].class));
    var changed = state.deepCopy(); ((ObjectNode)changed.at("/orders/0")).put("status", "草稿");
    assertTrue(assertThrows(ApiException.class, () -> LegacyHistoryPolicy.protectStateSave(db, state, changed)).getMessage().contains("流程已完成"));
  }

  @Test void ownerOnlyReviewDoesNotRewriteHistoricalSignerOrOpenShipment() throws Exception {
    importedOrder(input()); JsonNode oldOwner = state.at("/orders/0/owner").deepCopy();
    var response = service.review("history-order-recOrder", mapper.createObjectNode().put("revision", 7).put("ownerAccount", "current-owner"), operator);
    assertEquals(oldOwner, response.at("/state/orders/0/owner"));
    assertEquals("current-owner", response.at("/policy/ownerAccount").asText());
    assertFalse(response.at("/policy/shipmentVerified").asBoolean());
    assertEquals(50, response.at("/policy/baselinePaid").asInt());
  }

  @Test void restoreCannotLoseOrModifyServerHistory() throws Exception {
    importedOrder(input()); JsonNode backup = LegacyHistoryPolicy.backup(db);
    assertDoesNotThrow(() -> LegacyHistoryPolicy.protectRestore(db, backup));
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.protectRestore(db, MissingNode.getInstance()));
    var next = state.deepCopy(); ((ObjectNode)next.at("/orders/0/legacySource")).put("reportingExcluded", true);
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.protectStateSave(db, state, next));
  }

  @Test void zeroReadPermissionCannotPreviewMigration() throws Exception {
    var actor = new Actor("viewer", "读取者", Set.of("business.read"));
    assertThrows(ApiException.class, () -> service.preview(input(), "b".repeat(64), actor)); verifyNoInteractions(jdbc);
  }

  @Test void preparedOrderIdIsStoredAsCanonicalOrderWithoutInventingReceiptSnapshotsOrOperator() throws Exception {
    var input = input(); var inserted = new ArrayList<JsonNode>();
    when(jdbc.batchUpdate(startsWith("INSERT INTO legacy_history_receipts"), org.mockito.ArgumentMatchers.<Object[]>anyList()))
        .thenAnswer(call -> {
          List<Object[]> values = call.getArgument(1);
          for (var row : values) inserted.add(mapper.readTree(row[4].toString()));
          return new int[values.size()];
        });
    service.commit(input, "b".repeat(64), operator);
    assertEquals(1, inserted.size()); var receipt = inserted.getFirst();
    assertEquals("history-order-recOrder", receipt.path("order").asText());
    assertEquals(receipt.path("orderId"), receipt.path("order"));
    assertEquals("c1", receipt.path("customerId").asText()); assertEquals("原签单标签", receipt.path("owner").asText());
    assertEquals("2026-01-02", receipt.path("time").asText());
    assertFalse(receipt.has("operator")); assertFalse(receipt.has("items")); assertFalse(receipt.has("itemsSource"));
    assertFalse(input.at("/projections/receipts/0").has("order"));
    assertEquals("order", BusinessService.receiptItems(receipt, state.at("/orders/0"), Map.of("p1", state.at("/products/0"))).path("itemsSource").asText());
    assertEquals(1, BusinessService.receiptItems(receipt, state.at("/orders/0"), Map.of("p1", state.at("/products/0"))).at("/items/0/qty").asInt());
    assertEquals(100, BusinessService.receiptItems(receipt, state.at("/orders/0"), Map.of("p1", state.at("/products/0"))).at("/items/0/price").asInt());
  }

  @Test void conflictingOrUnknownReceiptLinksAreRejectedAndOrphansKeepTheirSourceNumber() throws Exception {
    var conflicting = input(); ((ObjectNode)conflicting.at("/projections/receipts/0")).put("order", "another-order");
    assertThrows(ApiException.class, () -> service.preview(conflicting, "b".repeat(64), operator));
    var missing = input(); ((ObjectNode)missing.at("/projections/receipts/0")).put("orderId", "missing-order");
    assertThrows(ApiException.class, () -> service.preview(missing, "b".repeat(64), operator));
    var orphan = input(); ((ObjectNode)orphan.at("/projections/receipts/0")).putNull("orderId").put("orderNumber", "SOURCE-ORPHAN");
    var inserted = new ArrayList<JsonNode>();
    when(jdbc.batchUpdate(startsWith("INSERT INTO legacy_history_receipts"), org.mockito.ArgumentMatchers.<Object[]>anyList()))
        .thenAnswer(call -> {
          List<Object[]> values = call.getArgument(1);
          for (var row : values) inserted.add(mapper.readTree(row[4].toString())); return new int[values.size()];
        });
    service.commit(orphan, "b".repeat(64), operator);
    assertEquals("", inserted.getFirst().path("order").asText());
    assertEquals("SOURCE-ORPHAN", inserted.getFirst().path("orderNumber").asText());
    verify(db, never()).receipt(any());
  }

  @Test void mismatchedHistoricalReceiptKeepsOriginalCustomerAndNeverInfersFromItsOrder() throws Exception {
    var input = input(); var receipt = (ObjectNode)input.at("/projections/receipts/0");
    receipt.put("customer", "原始矛盾客户名");
    ((ObjectNode)receipt.path("legacySource")).putArray("issues").add("receiptCustomerMismatch");
    when(jdbc.batchUpdate(startsWith("INSERT INTO legacy_history_receipts"), org.mockito.ArgumentMatchers.<Object[]>anyList()))
        .thenAnswer(call -> {
          List<Object[]> values = call.getArgument(1);
          for (var row : values) historicalReceipts.add(mapper.readTree(row[4].toString())); return new int[values.size()];
        });
    service.commit(input, "b".repeat(64), operator);
    var saved = historicalReceipts.getFirst();
    assertEquals("history-order-recOrder", saved.path("order").asText());
    assertEquals("", saved.path("customerId").asText()); assertTrue(saved.path("customerAssociationUnresolved").asBoolean());
    var shown = new BusinessService(db, mock(AssetService.class)).receipts(operator).getFirst();
    assertEquals("原始矛盾客户名", shown.path("customer").asText()); assertEquals("", shown.path("customerId").asText());
    assertEquals(50, state.at("/orders/0/paid").asInt()); assertEquals(0, state.at("/customers/0/balance").asInt());
    verify(db, never()).receipt(any());
  }

  @Test void businessBackupUsesSmallSqlHashManifestAndRejectsChangedOrAbsentArchive() throws Exception {
    importedOrder(input());
    JsonNode manifest = LegacyHistoryPolicy.backup(db);
    assertEquals("server-archive-manifest", manifest.path("mode").asText()); assertEquals(2, manifest.path("version").asInt());
    assertFalse(manifest.path("rawRecordsIncluded").asBoolean()); assertEquals(4, manifest.path("tables").size());
    assertTrue(mapper.writeValueAsBytes(manifest).length < 2048);
    assertFalse(mapper.writeValueAsString(manifest).contains("原签单标签"));
    var calls = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(db, times(4)).rows(calls.capture(), any(Object[].class));
    assertTrue(calls.getAllValues().stream().allMatch(sql -> sql.contains("SHA2(payload,256)") && sql.contains(" ORDER BY ")));
    assertDoesNotThrow(() -> LegacyHistoryPolicy.protectRestore(db, manifest));
    policy.put("evidence", "核对内容确实发生了改变");
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.protectRestore(db, manifest));
    policy = null;
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.protectRestore(db, manifest));
  }

  @Test void importedReceiptsAreVisibleButNeverReappliedToCustomerOpeningCredit() throws Exception {
    importedOrder(input());
    var customer = (ObjectNode)state.at("/customers/0");
    customer.put("openingBalance", 100).put("balance", 100);
    var source = customer.putObject("legacySource").put("system", "legacy-feishu-crm").put("id", "old-customer")
        .put("sha256", "a".repeat(64)).put("fileName", "old.xlsx").put("sheet", "客户")
        .put("rowNumber", 2).put("importedAt", "2026-11-20T01:00:00Z");
    source.putObject("fields").put("ID", "old-customer").put("客户名称", "已有客户").put("预收款金额", "100");
    historicalReceipts.add(mapper.createObjectNode().put("id", "historical-credit").put("order", "history-order-recOrder")
        .put("customerId", "c1").put("customer", "已有客户").put("type", "预收款订单").put("amount", 500)
        .put("method", "原方式").put("historical", true).put("balanceEffect", 0));
    var business = new BusinessService(db, mock(AssetService.class));
    assertEquals(1, business.receipts(operator).size());
    var body = mapper.createObjectNode().put("revision", 7); body.set("data", state.deepCopy());
    var saved = business.save(body, operator);
    assertEquals(100, saved.at("/customers/0/balance").asInt());
    assertEquals(100, saved.at("/customers/0/openingBalance").asInt());
    verify(db, never()).receipt(any());
  }

  @Test void unchangedOverpaidHistoryDoesNotBlockAValidNewDraftButCannotBeChanged() throws Exception {
    importedOrder(input());
    ((ObjectNode)state.at("/orders/0")).put("paid", 120);
    policy.put("approvalReady", false).put("baselinePaid", 120); policy.putArray("issues").add("overpayment");
    policy.set("baseline", state.at("/orders/0").deepCopy());
    var next = state.deepCopy();
    ((ArrayNode)next.path("orders")).addObject().put("id", "new-ordinary-draft").put("customerId", "c1")
        .put("customer", "已有客户").put("owner", "原签单标签").put("type", "销售订单").put("status", "草稿")
        .put("total", 20).put("paid", 0).putArray("items").addObject().put("product", "p1").put("qty", 1).put("price", 20);
    var body = mapper.createObjectNode().put("revision", 7); body.set("data", next);
    var business = new BusinessService(db, mock(AssetService.class));
    assertEquals(2, business.save(body, operator).path("orders").size());
    assertEquals(120, state.at("/orders/0/paid").asInt());
    ((ObjectNode)state.at("/orders/0")).put("paid", 119);
    assertThrows(ApiException.class, () -> LegacyHistoryPolicy.requireReceiptReady(db, state.at("/orders/0")));
    verify(db, never()).receipt(any());
  }

  @Test void RenamingAnExistingCustomerPreservesHistoryIdentityAndAllowsOtherWork() throws Exception {
    importedOrder(input());
    var next = state.deepCopy(); ((ObjectNode)next.at("/customers/0")).put("name", "更新后的客户名称");
    var body = mapper.createObjectNode().put("revision", 7); body.set("data", next);
    var business = new BusinessService(db, mock(AssetService.class));
    JsonNode saved = business.save(body, operator);
    assertEquals("更新后的客户名称", saved.at("/orders/0/customer").asText());
    assertEquals("c1", saved.at("/orders/0/customerId").asText());
    assertDoesNotThrow(() -> LegacyHistoryPolicy.requireApprovalReady(db, saved.at("/orders/0")));
  }
}
