package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BusinessServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private CrmRepository db;
  private BusinessService service;
  private JsonNode stored;
  private List<JsonNode> history;
  private final Actor admin = new Actor("admin", "管理员", Set.of("business.read", "business.write", "order.approve", "payment.write"));
  private final Actor sales = new Actor("sales", "销售", Set.of("business.read", "business.write"));

  private final Actor overseasSales = new Actor("sales", "销售", sales.permissions(), true);
  private final Actor overseasAdmin = new Actor("admin", "管理员", admin.permissions(), true);

  private JsonNode json(String text) throws Exception { return mapper.readTree(text); }

  @BeforeEach void setup() throws Exception {
    stored = json("""
        {"revision":1,"customers":[{"id":"c1","name":"客户甲","balance":0}],
         "products":[{"id":"p1","name":"产品","source":"jushuitan","enabled":true}],
         "orders":[{"id":"o1","customerId":"c1","customer":"客户甲","type":"销售订单",
          "status":"已批准","total":100,"paid":0,"items":[{"product":"p1","qty":1,"price":100}]}]}
        """);
    history = new ArrayList<>();
    db = mock(CrmRepository.class);
    when(db.jdbc()).thenReturn(mock(org.springframework.jdbc.core.JdbcTemplate.class));
    when(db.state(anyBoolean())).thenAnswer(call -> stored.deepCopy());
    when(db.documents(eq("receipts"), anyBoolean(), eq(0))).thenAnswer(call -> history.stream().map(JsonNode::deepCopy).toList());
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.rows(anyString(), anyString())).thenReturn(List.of(Map.of("id", "bank")));
    doAnswer(call -> { stored = ((JsonNode) call.getArgument(0)).deepCopy(); return null; }).when(db).state(any(JsonNode.class));
    doAnswer(call -> { history.add(((JsonNode) call.getArgument(0)).deepCopy()); return null; }).when(db).receipt(any());
    service = new BusinessService(db, mock(AssetService.class));
  }

  private ObjectNode draft() { return stored.deepCopy(); }
  private ObjectNode order(JsonNode state) { return (ObjectNode) state.path("orders").get(0); }
  private JsonNode save(JsonNode state, Actor actor) {
    var body = mapper.createObjectNode(); body.set("data", state); body.put("revision", state.path("revision").asLong());
    return service.save(body, actor);
  }

  private ArrayNode fundingRows(String secondMethod) {
    var rows=mapper.createArrayNode();
    rows.addObject().put("method","银行转账").put("amount",20).put("receiptDate","2026-11-20");
    rows.addObject().put("method",secondMethod).put("amount",30).put("receiptDate","2026-11-25");
    return rows;
  }
  private ObjectNode directRowsBody(ArrayNode rows,String method) {
    var next=draft();order(next).put("paid",50).put("method",method);
    var body=mapper.createObjectNode().put("revision",next.path("revision").asLong());body.set("data",next);
    var verification=body.putObject("receiptVerification").put("amount",50).put("customerId","c1").put("customer","客户甲").put("method",method);
    verification.set("paymentDetails",rows);verification.putArray("allocations").addObject().put("orderId","o1").put("amount",50);
    return body;
  }
  private void storedCredit() {
    ((ObjectNode)stored.at("/customers/0")).put("balance",100);
    history.add(mapper.createObjectNode().put("id","opening-deposit-receipt").put("order","historical-deposit")
        .put("customerId","c1").put("customer","客户甲").put("type","预收款订单").put("amount",100).put("method","银行转账"));
  }

  @Test void equalComputedBalancePreservesItsNumericNodeAndDoesNotAuditEveryCustomer() {
    var before = stored.path("customers").get(0).path("balance");
    save(draft(), admin);
    assertEquals(before, stored.path("customers").get(0).path("balance"));
    verify(db, never()).audit(anyString(), eq("修改客户"), any(JsonNode.class));
    var changed = draft(); ((ObjectNode) changed.path("customers").get(0)).put("contact", "新的联系人");
    save(changed, admin);
    verify(db).audit(anyString(), eq("修改客户"), argThat(details -> details.path("changes").size() == 1
        && "contact".equals(details.path("changes").get(0).path("field").asText())));
  }

  @Test void genuinePrepaymentBalanceChangeIsStillAudited() {
    order(stored).put("type", "预收款订单");
    var changed = draft(); order(changed).put("paid", 25).put("method", "银行转账");
    save(changed, admin);
    assertEquals(25, stored.path("customers").get(0).path("balance").asInt());
    verify(db).audit(anyString(), eq("修改客户"), argThat(details -> details.path("changes").findValuesAsText("field").contains("balance")));
  }

  @ParameterizedTest @ValueSource(strings = {"editorContext", "displayOnly"})
  void displayOnlyMarkerPresenceCannotReplaceTheFullDocument(String marker) {
    var changed = draft(); changed.put(marker, false);
    assertEquals(400, assertThrows(ApiException.class, () -> save(changed, admin)).status());
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void shippingIsAddedOnceAfterRoundingTheMerchandiseAndCanBeCleared() {
    order(stored).put("status", "草稿");
    var next = draft();
    var rows = order(next).put("freight", "8.90").put("total", 8.91).putArray("items");
    for (int i = 0; i < 2; i++) rows.addObject().put("product", "p1").put("qty", 1).put("price", "0.004999");
    save(next, sales);
    assertEquals("8.90", order(stored).path("freight").asText());
    var bad = draft(); order(bad).put("freight", 0);
    assertThrows(ApiException.class, () -> save(bad, sales));
    order(bad).put("total", 0.01);
    save(bad, sales);
    assertEquals(0, order(stored).path("freight").asInt());
    assertTrue(history.isEmpty());
  }

  @ParameterizedTest @ValueSource(strings = {"-1", "0.001", "1000000000000", "", "null", "abc", "1e2"})
  void invalidShippingIsRejectedEvenWhenTheMerchandiseMatchesTheTotal(String value) {
    order(stored).put("status", "草稿");
    var next = draft();
    if ("null".equals(value)) order(next).putNull("freight"); else order(next).put("freight", value);
    assertTrue(assertThrows(ApiException.class, () -> save(next, sales)).getMessage().contains("运费"));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void nonDomesticSalesAndPrepaymentsCannotAddShipping() {
    order(stored).put("status", "草稿");
    for (String type : List.of("海外提货单", "预收款订单", "销售订单")) {
      var next = draft();
      order(next).put("type", type).put("freight", 8).put("total", 108);
      if ("销售订单".equals(type)) order(next).put("taxDeclaration", true);
      assertThrows(ApiException.class, () -> save(next, overseasAdmin));
    }
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void approvedCreditFreightCanBeActuallyCollectedBeyondTheFrozenOriginalTotal() throws Exception {
    order(stored).put("total", 1000); ((ObjectNode) order(stored).path("items").get(0)).put("price", 1000);
    var original = order(stored).deepCopy();
    var shipment = ApprovedCreditExecutionTest.approvedShipment(mapper, original, 1020, 20);
    shipment.withObject("effectiveOrder").putArray("items").addObject().put("product", "p1").put("qty", 2).put("price", 500);
    shipment.withObject("executionApproval").put("executionHash", ApprovedCreditExecution.executionHash(shipment.path("effectiveOrder")));
    ((ObjectNode) shipment.path("externalChanges").get(0)).set("approval", shipment.path("executionApproval").deepCopy());
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree(call.getArgument(0, String.class)));
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload", shipment.toString())));
    when(db.rows("SELECT payload FROM jst_shipments WHERE order_id=?", "o1")).thenReturn(List.of(Map.of("payload", shipment.toString())));
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id", "o1", "status", "APPROVED")));
    var next = draft(); order(next).put("paid", 1020).put("method", "银行转账");
    save(next, admin);
    assertEquals(1000, order(stored).path("total").asInt()); assertEquals(1020, order(stored).path("paid").asInt());
    assertEquals(1, history.size()); assertEquals(1020, history.getFirst().path("amount").asInt());
    assertEquals(2, history.getFirst().path("items").get(0).path("qty").asInt());
    assertEquals(500, history.getFirst().path("items").get(0).path("price").asInt());
    assertEquals(original, shipment.path("snapshot")); assertEquals(0, shipment.path("effectiveOrder").path("paid").asInt());
    var overpaid = draft(); order(overpaid).put("paid", 1021);
    assertThrows(ApiException.class, () -> save(overpaid, admin));
    assertEquals(1, history.size());
  }

  @Test void renumberedReceiptProjectionUsesTheCurrentBusinessNumberAndPreservesTheFrozenReceipt() {
    var current = order(stored).put("orderNumber", "N2608120001");
    current.putArray("previousOrderNumbers").add("2026-08-00014304");
    var receipt = mapper.createObjectNode().put("id", "frozen-receipt").put("order", "o1")
        .put("orderNumber", "2026-08-00014304").put("amount", "12.34");
    receipt.putArray("items");
    var original = receipt.deepCopy(); var originalOrder = current.deepCopy();
    var result = BusinessService.receiptItems(receipt, current, Map.of());
    assertEquals("N2608120001", result.path("orderNumber").asText());
    assertEquals("2026-08-00014304", result.path("recordedOrderNumber").asText());
    assertEquals("o1", result.path("order").asText());
    assertEquals("12.34", result.path("amount").asText());
    assertEquals(original, receipt); assertEquals(originalOrder, current);
    var repeated = BusinessService.receiptItems(result, current, Map.of());
    assertEquals("2026-08-00014304", repeated.path("recordedOrderNumber").asText());
    assertEquals("2026-08-00014304", BusinessService.receiptItems(receipt, null, Map.of()).path("orderNumber").asText());
  }

  @Test void receiptPaginationBindsBothCurrentAndPreviousNumbersToTheStableInternalLink() {
    order(stored).put("orderNumber", "N2608120001");
    order(stored).putArray("previousOrderNumbers").add("2026-08-00014304");
    var receipt = mapper.createObjectNode().put("id", "r1").put("order", "o1")
        .put("orderNumber", "2026-08-00014304").put("amount", "12.34");
    var filteredQueries = new ArrayList<String>();
    when(db.rows(anyString(), any(Object[].class))).thenAnswer(call -> {
      String sql = call.getArgument(0);
      if (sql.contains("COUNT(*) AS total") || sql.startsWith("SELECT r.payload")) {
        filteredQueries.add(sql);
        assertTrue(sql.contains("JSON_EXTRACT(r.payload,'$.orderNumber')"));
        assertTrue(sql.contains(" IN (?)"));
        assertTrue(Arrays.asList((Object[]) call.getRawArguments()[1]).contains("o1"));
      }
      if (sql.contains("COUNT(*) AS total")) return List.of(Map.of("total", 1L, "amount", new java.math.BigDecimal("12.34"), "customers", 1L));
      if (sql.startsWith("SELECT r.payload")) return List.of(Map.of("payload", receipt.toString(), "customer", "客户甲", "customerId", "c1"));
      return List.of();
    });
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree((String) call.getArgument(0)));
    for (String query : List.of("N2608120001", "2026-08-00014304")) {
      var result = service.receiptsPage(1, 20, query, "", admin);
      assertEquals(1L, result.get("total"));
      var row = (JsonNode)((List<?>) result.get("rows")).get(0);
      assertEquals("N2608120001", row.path("orderNumber").asText());
      assertEquals("2026-08-00014304", row.path("recordedOrderNumber").asText());
    }
    assertEquals(4, filteredQueries.size());
    assertEquals("2026-08-00014304", receipt.path("orderNumber").asText());
    verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @Test void domesticSavesKeepHiddenOrdersAndNeverReturnThem() {
    order(stored).put("status", "草稿");
    var tax = order(stored).deepCopy().put("id", "restricted").put("status", "草稿").put("taxDeclaration", true);
    ((ArrayNode) stored.path("orders")).insert(0, tax);
    var update = (ObjectNode) TaxOrderAccess.visibleState(draft(), admin);
    order(update).put("note", "普通订单");
    var extra = order(update).deepCopy().put("id", "new").put("status", "草稿");
    update.withArray("orders").insert(0, extra);
    var saved = save(update, admin);
    assertEquals(List.of("new", "o1"), saved.path("orders").findValuesAsText("id"));
    assertEquals(tax, stored.at("/orders/1"));
    assertEquals("普通订单", stored.at("/orders/2/note").asText());
    assertEquals(404, assertThrows(ApiException.class, () -> service.orderHistory("restricted", admin)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.deleteOrder("restricted", admin)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.backup(admin)).status());
    var payload = mapper.createObjectNode(); payload.set("state", draft());
    assertEquals(saved, TaxOrderAccess.visibleResult(payload, sales).path("state"));
    assertEquals(stored, TaxOrderAccess.visibleResult(payload, overseasSales).path("state"));
  }

  @Test void domesticAdminCannotSetTaxFlagOrOverrideHiddenIdsEvenWithAnOverseasSigner() {
    order(stored).put("status", "草稿");
    var attempted = draft(); order(attempted).put("taxDeclaration", true).put("owner", "海外签单人");
    assertEquals(403, assertThrows(ApiException.class, () -> save(attempted, admin)).status());
    order(stored).put("taxDeclaration", true);
    order(attempted).remove("taxDeclaration");
    assertEquals(404, assertThrows(ApiException.class, () -> save(attempted, admin)).status());
    var partial = mapper.createObjectNode().put("version", 1); partial.putArray("receipts");
    partial.set("state", TaxOrderAccess.visibleState(draft(), admin));
    assertEquals(403, assertThrows(ApiException.class, () -> service.restore(partial, admin)).status());
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void changingARejectedTaxDraftDoesNotExposeItsApprovalSnapshotInBackups() throws Exception {
    var evidence = mapper.createObjectNode().put("orderId","o1").put("status","REJECTED");
    evidence.set("orderSnapshot",order(stored).deepCopy().put("taxDeclaration",true));
    when(db.rows("SELECT payload FROM feishu_order_approvals ORDER BY order_id"))
        .thenReturn(List.of(Map.of("payload",evidence.toString())));
    when(db.parse(evidence.toString())).thenReturn(evidence);
    assertEquals(403, assertThrows(ApiException.class, () -> service.backup(admin)).status());
    assertDoesNotThrow(() -> TaxOrderAccess.requireApprovalAccess(List.of(evidence),overseasAdmin));
  }

  @Test void taxDraftCanBeSavedAndUnselectedWithoutChangingOrdinaryOrders() {
    order(stored).put("status", "草稿");
    var next = draft(); order(next).put("taxDeclaration", true);
    assertTrue(order(save(next, overseasSales)).path("taxDeclaration").asBoolean());
    assertEquals("16181624", order(stored).at("/approvalDraft/warehouseId").asText());
    assertEquals("亿觅国际贸易有限公司", order(stored).at("/approvalDraft/warehouseName").asText());
    var ordinary = draft(); order(ordinary).put("taxDeclaration", false);
    order(ordinary).withObject("approvalDraft").put("warehouseId", "5").put("warehouseName", "普通仓");
    assertFalse(order(save(ordinary, overseasSales)).path("taxDeclaration").asBoolean());
    assertEquals("5", order(stored).at("/approvalDraft/warehouseId").asText());
    assertEquals("草稿", order(stored).path("status").asText());
    assertTrue(history.isEmpty());
  }

  @Test void onlyEditedTaxDraftsReplaceLegacyWarehouseFields() {
    var original = order(stored).put("status", "草稿").put("taxDeclaration", true);
    original.putObject("approvalDraft").put("warehouseId", "15136229").put("warehouseName", "原仓")
        .put("recipientName", "原收货人");
    assertEquals(original, order(save(draft(), overseasSales)));
    var edited = draft();
    order(edited).withObject("approvalDraft").put("warehouseId", "无效编号").put("warehouseName", "伪造仓");
    var saved = order(save(edited, overseasSales));
    assertEquals("16181624", saved.at("/approvalDraft/warehouseId").asText());
    assertEquals("亿觅国际贸易有限公司", saved.at("/approvalDraft/warehouseName").asText());
    assertEquals("原收货人", saved.at("/approvalDraft/recipientName").asText());
  }

  @Test void taxFlagRejectsNonBooleanAndNonSalesOrdersAndForgedSourceMetadata() {
    order(stored).put("status", "草稿");
    var invalid = draft(); order(invalid).put("taxDeclaration", "true");
    assertTrue(assertThrows(ApiException.class, () -> save(invalid, overseasAdmin)).getMessage().contains("布尔"));
    var advance = draft(); order(advance).put("taxDeclaration", true).put("type", "预收款订单");
    assertThrows(ApiException.class, () -> save(advance, overseasAdmin));
    for (String field : List.of("taxTransfer", "taxSource", "sourceOrderId", "sourceOrderNumber")) {
      var forged = draft(); order(forged).put(field, "forged");
      assertThrows(ApiException.class, () -> save(forged, overseasAdmin), field);
    }
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void taxSubmissionUsesNativeDomesticApprovalEntryAndNeverBooksDomesticMoney() {
    order(stored).put("status", "草稿");
    var next = draft(); order(next).put("taxDeclaration", true).put("status", "审批中");
    assertTrue(assertThrows(ApiException.class, () -> save(next, overseasAdmin)).getMessage().contains("国内飞书审批"));
    var body = mapper.createObjectNode().put("revision", 1); body.set("data", next);
    var result = service.saveForFeishuApproval(body, overseasSales, "o1");
    assertEquals("审批中", order(result).path("status").asText());
    assertTrue(order(result).path("taxDeclaration").asBoolean());
    assertEquals(0, order(result).path("paid").asInt());
    assertTrue(history.isEmpty());
    verify(db.jdbc(), never()).update(startsWith("INSERT INTO feishu_order_approvals"), any(Object[].class));
    verify(db.jdbc(), never()).update(startsWith("INSERT INTO jst_credit_pushes"), any(Object[].class));
  }

  @Test void approvedOrPreviouslyExecutedDomesticOrdersCannotBecomeTaxOrders() {
    var approved = draft(); order(approved).put("taxDeclaration", true).put("status", "草稿");
    assertThrows(ApiException.class, () -> save(approved, overseasAdmin));
    order(stored).put("status", "草稿");
    when(db.rows(contains("JSON_SEARCH"), eq("o1"), eq("o1"), eq("o1"), eq("o1"), eq("o1"), eq("o1"), eq("o1")))
        .thenReturn(List.of(Map.of("order_id", "o1")));
    var linked = draft(); order(linked).put("taxDeclaration", true);
    assertTrue(assertThrows(ApiException.class, () -> save(linked, overseasAdmin)).getMessage().contains("国内审批"));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void transferredTaxOrderIsCompletelyFrozenIncludingNotesAndArchiveOperations() throws Exception {
    order(stored).put("taxDeclaration", true).put("status", "审批中");
    var task = mapper.createObjectNode(); task.set("orderSnapshot", order(stored).deepCopy());
    when(db.parse(task.path("orderSnapshot").toString())).thenReturn(task.path("orderSnapshot"));
    when(db.rows("SELECT order_id,JSON_EXTRACT(payload,'$.orderSnapshot') AS order_snapshot FROM overseas_tax_transfers"))
        .thenReturn(List.of(Map.of("order_id", "o1", "order_snapshot", task.path("orderSnapshot").toString())));
    assertEquals("审批中", order(save(draft(), overseasSales)).path("status").asText());
    for (String change : List.of("note", "taxDeclaration", "paid", "status")) {
      var next = draft();
      if (change.equals("taxDeclaration")) order(next).put(change, false);
      else if (change.equals("paid")) order(next).put(change, 10);
      else order(next).put(change, change.equals("status") ? "已批准" : "修改备注");
      assertTrue(assertThrows(ApiException.class, () -> save(next, overseasAdmin)).getMessage().contains("已转交海外"), change);
    }
    assertThrows(ApiException.class, () -> service.deleteOrder("o1", overseasAdmin));
    assertFalse(BusinessService.canStopFinancially(db, order(stored)));
    assertTrue(history.isEmpty());
  }

  @Test void domesticApprovedTaxSourceIsFrozenEvenBeforeAnOutboxIsVisible() {
    order(stored).put("taxDeclaration", true).put("status", "已批准");
    for (String field : List.of("note", "taxDeclaration", "status")) {
      var next = draft();
      if (field.equals("taxDeclaration")) order(next).put(field, false);
      else order(next).put(field, field.equals("status") ? "草稿" : "修改备注");
      assertTrue(assertThrows(ApiException.class, () -> save(next, overseasAdmin)).getMessage().contains("已批准"));
    }
    assertFalse(BusinessService.canStopFinancially(db, order(stored)));
  }

  @Test void pendingTaxOrderRemainsFrozenAndCanUseNativeWithdrawalWithoutFinancialExecution() {
    order(stored).put("taxDeclaration", true).put("status", "审批中");
    when(db.rows("SELECT id FROM order_revisions WHERE order_id=? LIMIT 1", "o1")).thenReturn(List.of());
    when(db.rows("SELECT order_id FROM overseas_tax_transfers WHERE order_id=?", "o1")).thenReturn(List.of());
    when(db.rows("SELECT id FROM receipts WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.order'))=? LIMIT 1", "o1")).thenReturn(List.of());
    assertTrue(BusinessService.canStopFinancially(db, order(stored)));
    assertEquals("审批中", order(save(draft(), overseasSales)).path("status").asText());
    var changed = draft(); order(changed).put("note", "待审批时不能改内容");
    assertThrows(ApiException.class, () -> save(changed, overseasSales));
    order(stored).put("status", "草稿"); // Native REJECTED/CANCELED callback returns it to an editable draft.
    var corrected = draft(); order(corrected).put("note", "更正后重提");
    assertEquals("更正后重提", order(save(corrected, overseasSales)).path("note").asText());
  }

  @Test void restoreCannotForgeSubmittedTaxOrdersOrRollBackTransferredSnapshots() throws Exception {
    order(stored).put("status", "草稿");
    var forged = draft(); order(forged).put("taxDeclaration", true).put("status", "审批中");
    var backup = mapper.createObjectNode().put("version", 1); backup.set("state", forged); backup.putArray("receipts");
    assertThrows(ApiException.class, () -> service.restore(backup, overseasAdmin));
    order(stored).put("taxDeclaration", true).put("status", "审批中");
    var task = mapper.createObjectNode(); task.set("orderSnapshot", order(stored).deepCopy());
    when(db.parse(task.path("orderSnapshot").toString())).thenReturn(task.path("orderSnapshot"));
    when(db.rows("SELECT order_id,JSON_EXTRACT(payload,'$.orderSnapshot') AS order_snapshot FROM overseas_tax_transfers"))
        .thenReturn(List.of(Map.of("order_id", "o1", "order_snapshot", task.path("orderSnapshot").toString())));
    var older = draft(); order(older).put("status", "草稿"); backup.set("state", older);
    assertTrue(assertThrows(ApiException.class, () -> service.restore(backup, overseasAdmin)).getMessage().contains("已转交海外"));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void directPaymentRowsAreReallocatedInUiOrderAndKeepEachRealMethodAndReceivedDate() {
    var second=order(stored).deepCopy().put("id","o2").put("total",80);
    ((ObjectNode)second.at("/items/0")).put("price",80);((ArrayNode)stored.path("orders")).add(second);
    var next=draft();order(next).put("paid",30).put("method","组合收款");
    ((ObjectNode)next.at("/orders/1")).put("paid",80).put("method","组合收款");
    var body=mapper.createObjectNode().put("revision",next.path("revision").asLong());body.set("data",next);
    var verification=body.putObject("receiptVerification").put("amount",110).put("customerId","c1").put("customer","客户甲").put("method","组合收款");
    var rows=verification.putArray("paymentDetails");
    rows.addObject().put("method","银行转账").put("amount",60).put("receiptDate","2026-11-20");
    rows.addObject().put("method","POS").put("amount",50).put("receiptDate","2026-11-25");
    var allocations=verification.putArray("allocations");
    allocations.addObject().put("orderId","o2").put("amount",80).putArray("paymentDetails").addObject().put("lineNo",99).put("amount",80);
    allocations.addObject().put("orderId","o1").put("amount",30);
    service.save(body,admin);
    assertEquals(3,history.size());
    var bank=history.stream().filter(r->r.path("method").asText().equals("银行转账")).findFirst().orElseThrow();
    assertEquals("o2",bank.path("order").asText());assertEquals(60,bank.path("amount").asInt());
    assertEquals(1,bank.path("paymentLineNo").asInt());assertEquals("2026-11-20",bank.path("receivedOn").asText());
    for(var row:history) {
      assertNotEquals("组合收款",row.path("method").asText());
      assertEquals(row.path("receiptDate"),row.path("receivedOn"));
      if(row.path("method").asText().equals("POS"))assertEquals(row.path("order").asText().equals("o2")?20:30,row.path("amount").asInt());
    }
    assertEquals(3,history.stream().map(r->r.path("id").asText()).distinct().count());
    assertEquals(30,stored.at("/orders/0/paid").asInt());assertEquals(80,stored.at("/orders/1/paid").asInt());
  }

  @Test void directPaymentRowsCannotOmitDeltaAllocationsOrBypassTheRequiredApproval() {
    var body=directRowsBody(fundingRows("POS"),"组合收款");
    ((ObjectNode)body.at("/receiptVerification/allocations/0")).put("amount",49);
    assertThrows(ApiException.class,()->service.save(body,admin));
    org.springframework.test.util.ReflectionTestUtils.setField(service,"feishuReceiptApprovalCode","enabled-template");
    var required=directRowsBody(fundingRows("POS"),"组合收款");
    assertTrue(assertThrows(ApiException.class,()->service.save(required,admin)).getMessage().contains("飞书"));
    assertEquals(0,order(stored).path("paid").asInt());assertTrue(history.isEmpty());
    verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void mixedDirectCashAndWriteOffCreateSeparateLedgersAndOnlyDebitTheActualCreditPart() {
    storedCredit();
    service.save(directRowsBody(fundingRows("预收款核销"),"组合收款"),admin);
    assertEquals(50,order(stored).path("paid").asInt());assertEquals(70,stored.at("/customers/0/balance").asInt());
    var credit=history.stream().filter(r->r.path("method").asText().equals("预收款核销")).toList();
    assertEquals(1,credit.size());assertEquals(30,credit.getFirst().path("amount").asInt());
    assertEquals(2,credit.getFirst().path("paymentLineNo").asInt());assertEquals("2026-11-25",credit.getFirst().path("receivedOn").asText());
    assertEquals(3,history.size());
  }

  @Test void mixedDirectCreditCannotSpendAnotherPendingMixedBatchReservation() throws Exception {
    storedCredit();var second=order(stored).deepCopy().put("id","o2");((ArrayNode)stored.path("orders")).add(second);
    var pending=mapper.createObjectNode().put("id","reserved-mixed-batch").put("status","PENDING").put("customerId","c1").put("amount",90).put("method","组合收款");
    var rows=pending.putArray("paymentDetails");
    rows.addObject().put("method","银行转账").put("amount",10).put("receiptDate","2026-11-20");
    rows.addObject().put("method","预收款核销").put("amount",80).put("receiptDate","2026-11-25");
    pending.putArray("allocations").addObject().put("orderId","o2");
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    when(db.rows(argThat(sql->sql!=null&&sql.contains("feishu_receipt_approvals")&&sql.contains("WHERE status IN"))))
        .thenReturn(List.of(Map.of("payload",pending.toString())));
    var body=directRowsBody(fundingRows("预收款核销"),"组合收款");
    assertTrue(assertThrows(ApiException.class,()->service.save(body,admin)).getMessage().contains("余额"));
    assertEquals(100,stored.at("/customers/0/balance").asInt());assertEquals(0,order(stored).path("paid").asInt());
    assertEquals(1,history.size());verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void legacyScalarWriteOffCannotSpendAnotherPendingMixedBatchReservation() throws Exception {
    storedCredit();var second=order(stored).deepCopy().put("id","o2");((ArrayNode)stored.path("orders")).add(second);
    var pending=mapper.createObjectNode().put("id","reserved-mixed-batch").put("status","PENDING").put("customerId","c1").put("amount",90).put("method","组合收款");
    var rows=pending.putArray("paymentDetails");
    rows.addObject().put("method","银行转账").put("amount",10).put("receiptDate","2026-11-20");
    rows.addObject().put("method","预收款核销").put("amount",80).put("receiptDate","2026-11-25");
    pending.putArray("allocations").addObject().put("orderId","o2");
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    when(db.rows(argThat(sql->sql!=null&&sql.contains("feishu_receipt_approvals")&&sql.contains("WHERE status IN"))))
        .thenReturn(List.of(Map.of("payload",pending.toString())));
    var next=draft();order(next).put("paid",30).put("method","预收款核销");
    assertTrue(assertThrows(ApiException.class,()->save(next,admin)).getMessage().contains("余额"));
    assertEquals(100,stored.at("/customers/0/balance").asInt());assertEquals(0,order(stored).path("paid").asInt());
    assertEquals(1,history.size());verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void aMixedWriteOffBatchCannotIncludeAPrepaymentEvenIfItsCashPartCouldFundIt() {
    order(stored).put("type","预收款订单");
    var body=directRowsBody(fundingRows("预收款核销"),"组合收款");
    assertTrue(assertThrows(ApiException.class,()->service.save(body,admin)).getMessage().contains("不能使用预收款核销"));
    assertTrue(history.isEmpty());verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void repeatedCashMethodsOnDifferentDatesRemainSeparateReceiptRows() {
    service.save(directRowsBody(fundingRows("银行转账"),"银行转账"),admin);
    assertEquals(2,history.size());assertEquals(50,order(stored).path("paid").asInt());
    assertEquals(Set.of("2026-11-20","2026-11-25"),history.stream().map(r->r.path("receivedOn").asText()).collect(java.util.stream.Collectors.toSet()));
    assertEquals(Set.of(1,2),history.stream().map(r->r.path("paymentLineNo").asInt()).collect(java.util.stream.Collectors.toSet()));
    assertTrue(history.stream().allMatch(r->r.path("method").asText().equals("银行转账")));
  }

  @Test void aSettlementAcceptsPaymentsBeforeItsShipmentPeriod() {
    order(stored).put("source",JushuitanDocumentService.SETTLEMENT_SOURCE);order(stored).putArray("items");
    order(stored).putObject("settlement").put("cycle","month").put("periodStart","2026-11-21").put("periodEnd","2026-11-30");
    var body=directRowsBody(fundingRows("POS"),"组合收款");
    service.save(body,admin);
    assertEquals(50,order(stored).path("paid").asInt());
    assertEquals(2,history.size());
    assertEquals(Set.of("2026-11-20","2026-11-25"),
        history.stream().map(receipt->receipt.path("receivedOn").asText()).collect(java.util.stream.Collectors.toSet()));
  }

  @Test void aSettlementRejectsFuturePaymentDates() {
    order(stored).put("source",JushuitanDocumentService.SETTLEMENT_SOURCE);order(stored).putArray("items");
    order(stored).putObject("settlement").put("cycle","month").put("periodStart","2026-11-21").put("periodEnd","2026-11-30");
    var rows=fundingRows("POS");
    ((ObjectNode)rows.get(0)).put("receiptDate",java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).plusDays(1).toString());
    var body=directRowsBody(rows,"组合收款");
    assertTrue(assertThrows(ApiException.class,()->service.save(body,admin)).getMessage().contains("到账日期不能晚于今天"));
    assertEquals(0,order(stored).path("paid").asInt());assertTrue(history.isEmpty());
    verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }

  @Test void aSettlementDoesNotInheritAnEarlierDateFromFundingAssignedEntirelyToAnOrdinaryOrder() {
    order(stored).put("total",120);((ObjectNode)order(stored).at("/items/0")).put("price",120);
    var settlement=order(stored).deepCopy().put("id","settlement-old").put("total",180).put("source",JushuitanDocumentService.SETTLEMENT_SOURCE);
    settlement.putArray("items");settlement.putObject("settlement").put("cycle","month").put("periodStart","2026-11-01").put("periodEnd","2026-11-30");
    ((ArrayNode)stored.path("orders")).add(settlement);
    var next=draft();order(next).put("paid",120).put("method","银行转账");
    ((ObjectNode)next.at("/orders/1")).put("paid",180).put("method","银行转账");
    var body=mapper.createObjectNode().put("revision",next.path("revision").asLong());body.set("data",next);
    var verification=body.putObject("receiptVerification").put("amount",300).put("customerId","c1").put("customer","客户甲").put("method","银行转账");
    var rows=verification.putArray("paymentDetails");
    rows.addObject().put("method","银行转账").put("amount",120).put("receiptDate","2026-10-31");
    rows.addObject().put("method","银行转账").put("amount",180).put("receiptDate","2026-11-02");
    var allocations=verification.putArray("allocations");allocations.addObject().put("orderId","o1").put("amount",120);
    allocations.addObject().put("orderId","settlement-old").put("amount",180);
    service.save(body,admin);
    assertEquals(2,history.size());
    assertEquals("2026-10-31",history.stream().filter(r->r.path("order").asText().equals("o1")).findFirst().orElseThrow().path("receivedOn").asText());
    assertEquals("2026-11-02",history.stream().filter(r->r.path("order").asText().equals("settlement-old")).findFirst().orElseThrow().path("receivedOn").asText());
    assertEquals(120,stored.at("/orders/0/paid").asInt());assertEquals(180,stored.at("/orders/1/paid").asInt());
  }

  @Test void aDraftCanKeepAnOptionalPlanningWarehouseWithoutChangingItsMoney() {
    order(stored).put("status", "草稿");
    var changed = draft(); order(changed).putObject("approvalDraft").put("warehouseId", "5").put("warehouseName", "计划仓");
    var saved = save(changed, sales);
    assertEquals("5", order(saved).path("approvalDraft").path("warehouseId").asText());
    assertEquals(100, order(saved).path("total").asInt()); assertEquals(0, order(saved).path("paid").asInt());
    assertTrue(history.isEmpty());
  }

  @Test void draftRegionsRemainSeparateAndAreProtectedAsApprovedOrderContents() {
    order(stored).put("status","草稿");
    var changed=draft();
    order(changed).putObject("approvalDraft").put("creditFulfillment",true).put("recipientProvince","广东省")
        .put("recipientCity","深圳市").put("recipientDistrict","龙岗区").put("recipientAddress","万科星火online10栋");
    var saved=save(changed,sales);var planned=order(saved).path("approvalDraft");
    assertEquals("广东省",planned.path("recipientProvince").asText());assertEquals("深圳市",planned.path("recipientCity").asText());
    assertEquals("龙岗区",planned.path("recipientDistrict").asText());assertEquals("万科星火online10栋",planned.path("recipientAddress").asText());
    assertEquals(0,order(saved).path("paid").asInt());assertTrue(history.isEmpty());
    order(stored).put("status","已批准");
    var approved=draft();((ObjectNode)order(approved).path("approvalDraft")).put("recipientDistrict","福田区");
    assertThrows(ApiException.class,()->save(approved,admin));
  }

  @Test void warehouseSelectionIsLockedEvenForLegacyApprovedOrdersAndAssociationOnlyEdits() {
    var changed = draft(); order(changed).putObject("approvalDraft").put("warehouseId", "5").put("warehouseName", "计划仓");
    assertThrows(ApiException.class, () -> save(changed, admin));
    order(stored).remove("customerId");
    var associated = draft(); order(associated).put("customerId", "c1");
    order(associated).putObject("approvalDraft").put("warehouseId", "5").put("warehouseName", "计划仓");
    assertThrows(ApiException.class, () -> save(associated, admin));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void rawDraftSaveRejectsInvalidWarehouseIdsAndAcceptsExplicitEmptySelection() {
    order(stored).put("status", "草稿");
    for (String id : List.of("0", "-1", "warehouse", "1.1", "9223372036854775808")) {
      var changed = draft(); order(changed).putObject("approvalDraft").put("warehouseId", id);
      assertThrows(ApiException.class, () -> save(changed, sales));
    }
    var empty = draft(); order(empty).putObject("approvalDraft").put("warehouseId", "").put("warehouseName", "");
    assertEquals("草稿", order(save(empty, sales)).path("status").asText());
  }

  @ParameterizedTest
  @ValueSource(strings = {"PENDING", "APPROVED"})
  void feishuSubmissionDetailsStayLockedAndApprovedNotesRequireSeparateApproval(String approvalStatus) {
    order(stored).put("status", approvalStatus.equals("APPROVED") ? "已批准" : "审批中");
    order(stored).putObject("approvalDraft").put("recipientName", "原收货人").put("recipientPhone", "13000000000")
        .put("recipientAddress", "原地址").put("receiptDate", "2026-11-23").put("receiptCategory", "销售收入");
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id", "o1", "status", approvalStatus)));
    for (String field : List.of("recipientName", "recipientPhone", "recipientAddress", "receiptDate", "receiptCategory")) {
      var changed = draft();
      ((ObjectNode) order(changed).path("approvalDraft")).put(field, "另一份提交资料");
      assertTrue(assertThrows(ApiException.class, () -> save(changed, admin)).getMessage().contains("提交内容"));
    }
    verify(db, never()).state(any(JsonNode.class));
    var permitted = draft(); order(permitted).put("note", "提交后的补充备注");
    order(permitted).putArray("attachments").addObject().put("name", "补充附件.png").put("url", "/api/assets/fixture");
    if ("APPROVED".equals(approvalStatus)) {
      assertTrue(assertThrows(ApiException.class, () -> save(permitted, sales)).getMessage().contains("飞书变更审批"));
      var imageOnly = draft();
      order(imageOnly).set("attachments", order(permitted).path("attachments").deepCopy());
      assertTrue(assertThrows(ApiException.class, () -> save(imageOnly, admin)).getMessage().contains("飞书变更审批"));
      verify(db, never()).state(any(JsonNode.class));
      return;
    }
    var saved = save(permitted, sales);
    assertEquals("提交后的补充备注", order(saved).path("note").asText());
    assertEquals(1, order(saved).path("attachments").size());
    assertEquals("原地址", order(saved).path("approvalDraft").path("recipientAddress").asText());
  }

  @ParameterizedTest @ValueSource(strings={"QUEUED","SUBMITTING","UNKNOWN","PENDING"})
  void anActivePrepaymentApprovalKeepsItsSubmittedMethodThroughSaveAndRestore(String status) {
    order(stored).put("type","预收款订单").put("status","审批中").put("method","银行转账");
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id","o1","status",status)));
    var changed=draft();order(changed).put("method","另一个账户");
    assertTrue(assertThrows(ApiException.class,()->save(changed,admin)).getMessage().contains("收款方式"));
    var backup=mapper.createObjectNode().put("version",1);backup.set("state",changed);backup.putArray("receipts");
    assertTrue(assertThrows(ApiException.class,()->service.restore(backup,admin)).getMessage().contains("收款方式"));
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
    assertEquals("银行转账",order(stored).path("method").asText());
  }

  @Test void anApprovedPrepaymentCanRecordActualCashUsingAnotherConfiguredMethod() {
    order(stored).put("type","预收款订单").put("method","银行转账");
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id","o1","status","APPROVED")));
    var changed=draft();order(changed).put("method","另一个账户").put("paid",10);
    var saved=save(changed,admin);
    assertEquals("另一个账户",order(saved).path("method").asText());assertEquals(10,order(saved).path("paid").asInt());
    assertEquals(1,history.size());assertEquals("另一个账户",history.getFirst().path("method").asText());
    assertEquals(10,saved.at("/customers/0/balance").asInt());
  }

  @Test void aFailedPrepaymentCanChooseAnotherMethodBeforeANewSubmission() {
    order(stored).put("type","预收款订单").put("status","草稿").put("method","银行转账");
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id","o1","status","FAILED")));
    var changed=draft();order(changed).put("method","另一个账户");
    assertEquals("另一个账户",order(save(changed,sales)).path("method").asText());
    assertEquals(0,order(stored).path("paid").asInt());assertTrue(history.isEmpty());
  }

  @Test void newPrepaymentRowsAreCanonicalProposalsAndNeverCreateReceiptOrCredit() {
    order(stored).put("type", "预收款订单").put("status", "草稿").put("total", 50).put("method", "组合收款");
    var next = draft(); order(next).set("paymentDetails", fundingRows("POS"));
    var saved = save(next, sales);
    assertEquals(2, order(saved).path("paymentDetails").size());
    assertEquals(1, order(saved).path("paymentDetails").get(0).path("lineNo").asInt());
    assertEquals("2026-11-25", order(saved).path("approvalDraft").path("receiptDate").asText());
    assertEquals("组合收款", order(saved).path("method").asText());
    assertEquals(50, order(saved).path("total").asInt()); assertEquals(0, order(saved).path("paid").asInt());
    assertEquals(0, saved.at("/customers/0/balance").asInt());
    assertTrue(history.isEmpty()); verify(db, never()).receipt(any());
  }

  @ParameterizedTest @ValueSource(strings={"QUEUED", "SUBMITTING", "UNKNOWN", "PENDING", "APPROVED"})
  void submittedPrepaymentRowsCannotChangeAtTheSameTotalOrDisappear(String status) {
    var source = order(stored).put("type", "预收款订单").put("status", status.equals("APPROVED") ? "已批准" : "审批中")
        .put("total", 50).put("method", "组合收款");
    source.set("paymentDetails", fundingRows("POS")); PrepaymentPaymentDetails.normalize(source);
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals")).thenReturn(List.of(Map.of("order_id", "o1", "status", status)));
    var changed = draft();
    ((ObjectNode) order(changed).path("paymentDetails").get(0)).put("amount", 10);
    ((ObjectNode) order(changed).path("paymentDetails").get(1)).put("amount", 40);
    assertThrows(ApiException.class, () -> save(changed, admin));
    var removed = draft(); order(removed).remove("paymentDetails");
    assertThrows(ApiException.class, () -> save(removed, admin));
    var backup = mapper.createObjectNode().put("version", 1); backup.set("state", changed); backup.putArray("receipts");
    assertThrows(ApiException.class, () -> service.restore(backup, admin));
    verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @ParameterizedTest @ValueSource(strings = {"PENDING", "APPROVED"})
  void addingCustomerPreservesSubmittedPrepaymentRowsAfterBrowserRoundTrip(String status) throws Exception {
    var source = order(stored).put("type", "预收款订单")
        .put("status", status.equals("APPROVED") ? "已批准" : "审批中").put("total", 50.25);
    var rows = fundingRows("POS");
    ((ObjectNode) rows.get(1)).put("amount", 30.25);
    source.set("paymentDetails", rows);
    PrepaymentPaymentDetails.normalize(source);
    var originalRows = source.path("paymentDetails").deepCopy();
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals"))
        .thenReturn(List.of(Map.of("order_id", "o1", "status", status)));

    var changed = draft();
    order(changed).set("paymentDetails", json("""
        [{"lineNo":1,"method":"银行转账","amount":20,"receiptDate":"2026-11-20"},
         {"lineNo":2,"method":"POS","amount":30.25,"receiptDate":"2026-11-25"}]
        """));
    changed.withArray("customers").addObject().put("id", "c2").put("name", "客户乙");
    var saved = save(changed, sales);

    assertEquals("客户乙", saved.at("/customers/1/name").asText());
    assertEquals(originalRows, order(stored).path("paymentDetails"));
    verify(db, never()).receipt(any());
  }

  @Test void actualPrepaymentCashKeepsOriginalProposalRowsAndCanUseAnotherEnabledMethod() {
    var source = order(stored).put("type", "预收款订单").put("total", 50).put("method", "组合收款");
    source.set("paymentDetails", fundingRows("POS")); PrepaymentPaymentDetails.normalize(source);
    var originalRows = source.path("paymentDetails").deepCopy();
    when(db.rows("SELECT order_id,status FROM feishu_order_approvals")).thenReturn(List.of(Map.of("order_id", "o1", "status", "APPROVED")));
    var changed = draft(); order(changed).put("paid", 10).put("method", "实际到账账户");
    var saved = save(changed, admin);
    assertEquals(originalRows, order(saved).path("paymentDetails"));
    assertEquals("实际到账账户", order(saved).path("method").asText());
    assertEquals(10, saved.at("/customers/0/balance").asInt());
    assertEquals(1, history.size()); assertEquals("实际到账账户", history.getFirst().path("method").asText());
  }

  @Test void repairingALegacyCustomerCannotAlsoDeleteApprovedPrepaymentRows() {
    var source = order(stored).put("type", "预收款订单").put("customer", "未匹配旧客户").put("total", 50).put("method", "组合收款");
    source.remove("customerId"); source.set("paymentDetails", fundingRows("POS")); PrepaymentPaymentDetails.normalize(source);
    var changed = draft(); order(changed).put("customerId", "c1").remove("paymentDetails");
    assertThrows(ApiException.class, () -> save(changed, admin));
    assertTrue(order(stored).has("paymentDetails")); verify(db, never()).state(any(JsonNode.class));
  }

  @Test void catalogCannotBeOverwrittenThroughBusinessSave() {
    var next=draft();((ObjectNode)next.path("products").get(0)).put("name","伪造商品");
    var error=assertThrows(ApiException.class,()->save(next,admin));
    assertTrue(error.getMessage().contains("聚水潭"));
    verify(db,never()).state(any(JsonNode.class));
  }
  @Test void approvedAmountCannotBeChangedBySalesEvenWithMatchingItems() {
    var next = draft(); order(next).put("total", 200);
    ((ObjectNode) order(next).path("items").get(0)).put("price", 200);
    assertThrows(ApiException.class, () -> save(next, sales));
    verify(db, never()).state(any(JsonNode.class));
  }
  @Test void approvedStatusCannotBeDowngradedBySales() {
    var next = draft(); order(next).put("status", "草稿");
    assertThrows(ApiException.class, () -> save(next, sales));
  }
  @Test void neitherSalesNorAdministratorCanEditApprovedNotesWithoutReapproval() {
    var next = draft(); order(next).put("note", "补充说明");
    for (var actor : List.of(sales, admin))
      assertTrue(assertThrows(ApiException.class, () -> save(next, actor)).getMessage().contains("飞书变更审批"));
    verify(db, never()).state(any(JsonNode.class));
  }
  @Test void ordinarySaveCannotRewriteApprovedBusinessFieldsEvenIfTheOriginalApprovalIsMissing() {
    for (String field : List.of("freight", "freeAmount", "method", "approvalRequestId", "executionApproval", "approvalDraft")) {
      var next = draft();
      if (field.equals("approvalDraft")) order(next).putObject(field).put("recipientName", "新收件人");
      else order(next).put(field, "8");
      assertThrows(ApiException.class, () -> save(next, admin), field);
    }
    verify(db, never()).state(any(JsonNode.class));
  }
  @Test void administratorCannotEditUnpaidApprovedCoreFieldsOutsideFeishu() {
    var next = draft(); order(next).put("total", 200);
    ((ObjectNode) order(next).path("items").get(0)).put("price", 200);
    assertTrue(assertThrows(ApiException.class, () -> save(next, admin)).getMessage().contains("飞书"));
  }
  @Test void subCentPaymentIsRejectedWithoutCreatingReceipt() {
    var next = draft(); order(next).put("paid", 0.004).put("method", "银行转账");
    assertThrows(ApiException.class, () -> save(next, admin));
    verify(db, never()).receipt(any());
  }
  @Test void clientCannotForgeOrderTotal() {
    var next = draft(); order(next).put("total", 200);
    assertThrows(ApiException.class, () -> save(next, admin));
  }
  @Test void clientCannotUseMissingProductOrNegativePrice() {
    var next = draft(); ((ObjectNode) order(next).path("items").get(0)).put("product", "missing");
    assertThrows(ApiException.class, () -> save(next, admin));
    ((ObjectNode) order(next).path("items").get(0)).put("product", "p1").put("price", -100);
    assertThrows(ApiException.class, () -> save(next, admin));
  }
  @Test void duplicateCustomerNamesAreRejected() {
    var next = draft(); ((ArrayNode) next.path("customers")).addObject().put("id", "c2").put("name", "客户甲");
    assertThrows(ApiException.class, () -> save(next, admin));
  }
  @Test void renameKeepsCustomerIdAndDoesNotRewriteIdentifiedReceipts() throws Exception {
    history.add(json("""
      {"id":"r1","order":"o1","customerId":"c1","customer":"客户甲","amount":10,"type":"预收款订单","method":"银行转账"}
      """));
    var next = draft(); ((ObjectNode) next.path("customers").get(0)).put("name", "客户乙");
    var saved = save(next, sales);
    assertEquals("c1", order(saved).path("customerId").asText());
    assertEquals("客户乙", order(saved).path("customer").asText());
    assertEquals(10, saved.path("customers").get(0).path("balance").asInt());
    assertEquals("客户乙", service.receipts(admin).getFirst().path("customer").asText());
    verify(db, never()).receipt(any());
  }
  @Test void legacyReferencesAreUpgradedOnce() throws Exception {
    order(stored).remove("customerId");
    history.add(json("""
      {"id":"r1","order":"o1","customer":"客户甲","amount":10,"type":"预收款订单","method":"银行转账"}
      """));
    var next = draft(); ((ObjectNode) next.path("customers").get(0)).put("name", "客户乙");
    save(next, sales);
    var capture = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
    verify(db).receipt(capture.capture());
    assertEquals("c1", capture.getValue().path("customerId").asText());
  }
  @Test void existingPaidCoreFieldsRemainImmutableForAdministrator() {
    order(stored).put("paid", 10);
    var next = draft(); order(next).put("total", 200);
    ((ObjectNode) order(next).path("items").get(0)).put("price", 200);
    assertThrows(ApiException.class, () -> save(next, admin));
  }
  @Test void onlyNewReceiptIsWrittenOnPayment() throws Exception {
    history.add(json("""
      {"id":"r1","order":"o1","customerId":"c1","customer":"客户甲","amount":10,"type":"销售订单","method":"银行转账"}
      """));
    order(stored).put("paid", 10);
    var next = draft(); order(next).put("paid", 20).put("method", "银行转账");
    save(next, admin);
    var capture = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
    verify(db).receipt(capture.capture());
    assertEquals(10, capture.getValue().path("amount").asInt());
    assertNotEquals("r1", capture.getValue().path("id").asText());
    assertFalse(capture.getValue().has("attachments"));
  }
  @Test void directReceiptKeepsItsOwnVouchersWithoutReusingEditableOrderAttachments() {
    String id="a".repeat(64);var assets=mock(AssetService.class);
    when(assets.read(id)).thenReturn(new AssetService.Asset("image/png",new byte[]{(byte)137,80,78,71}));
    service=new BusinessService(db,assets);
    order(stored).putArray("attachments").addObject().put("name","原订单附件.png").put("url","/api/assets/"+"b".repeat(64));
    var next=draft();order(next).put("paid",10).put("method","银行转账");
    var body=mapper.createObjectNode().put("revision",next.path("revision").asLong());body.set("data",next);
    var verification=body.putObject("receiptVerification").put("amount",10).put("customerId","c1")
        .put("customer","客户甲").put("method","银行转账");
    verification.putArray("attachments").addObject().put("name","本次回单.png").put("url",AssetService.PREFIX+id);
    service.save(body,admin);
    assertEquals(1,history.size());
    assertEquals(verification.path("attachments"),history.getFirst().path("attachments"));
    assertEquals("原订单附件.png",order(stored).at("/attachments/0/name").asText());
    assertEquals("本次回单.png",service.receipts(admin).getFirst().at("/attachments/0/name").asText());
    ((ObjectNode)verification.at("/attachments/0")).put("name","提交后篡改.png");
    assertEquals("本次回单.png",history.getFirst().at("/attachments/0/name").asText());
  }
  @Test void invalidReceiptEvidenceFailsBeforeAnyCashOrLedgerChange() {
    var next=draft();order(next).put("paid",10).put("method","银行转账");
    var body=mapper.createObjectNode().put("revision",next.path("revision").asLong());body.set("data",next);
    body.putObject("receiptVerification").put("amount",10).put("customerId","c1").put("customer","客户甲")
        .put("method","银行转账").putArray("attachments").addObject().put("name","外链.png").put("url","https://example.com/proof.png");
    assertThrows(ApiException.class,()->service.save(body,admin));
    assertEquals(0,order(stored).path("paid").asInt());assertTrue(history.isEmpty());
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }
  @Test void aCashReceiptCannotSilentlyDefaultItsMissingMethodToBankTransfer() {
    var next=draft();order(next).put("paid",10);order(next).remove("method");
    assertThrows(ApiException.class,()->save(next,admin));
    assertEquals(0,order(stored).path("paid").asInt());assertTrue(history.isEmpty());
    verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }
  @Test void aClientCannotForgeAnApprovedReceiptToUseADisabledPaymentMethod() {
    when(db.rows("SELECT id FROM payment_methods WHERE name=? AND status='启用'","旧POS")).thenReturn(List.of());
    var next=draft();order(next).put("paid",10).put("method","旧POS");
    var body=mapper.createObjectNode().put("revision",next.path("revision").asLong());body.set("data",next);
    body.putObject("approvedReceipt").put("status","APPROVED").put("method","旧POS");
    body.putObject("receiptVerification").put("amount",10).put("customerId","c1").put("customer","客户甲")
        .put("method","旧POS").putObject("verifiedReceipt").put("status","APPROVED");
    assertThrows(ApiException.class,()->service.save(body,admin));
    assertEquals(0,order(stored).path("paid").asInt());assertTrue(history.isEmpty());
    verify(db,never()).receipt(any());verify(db,never()).state(any(JsonNode.class));
  }
  @Test void ordinaryConfiguredPaymentSelectionRejectsWriteOffAndNontextValues() {
    assertThrows(ApiException.class,()->service.requireEnabledPaymentMethod(mapper.getNodeFactory().textNode("预收款核销")));
    assertThrows(ApiException.class,()->service.requireEnabledPaymentMethod(mapper.getNodeFactory().textNode("组合收款")));
    assertThrows(ApiException.class,()->service.requireEnabledPaymentMethod(mapper.getNodeFactory().numberNode(123)));
    assertThrows(ApiException.class,()->service.requireEnabledPaymentMethod(MissingNode.getInstance()));
    assertEquals("银行转账",service.requireEnabledPaymentMethod(mapper.getNodeFactory().textNode("银行转账")));
  }
  @Test void backupCannotRemoveOrAlterVouchersOnAnExistingDirectReceipt() {
    order(stored).put("paid",10);
    var receipt=mapper.createObjectNode().put("id","cash-proof").put("order","o1").put("customerId","c1")
        .put("customer","客户甲").put("amount",10).put("type","销售订单").put("method","银行转账");
    receipt.putArray("attachments").addObject().put("name","回单.png").put("url",AssetService.PREFIX+"a".repeat(64));
    history.add(receipt);
    var backup=(ObjectNode)mapper.valueToTree(service.backup(admin));
    ((ObjectNode)backup.path("receipts").get(0)).remove("attachments");
    assertTrue(assertThrows(ApiException.class,()->service.restore(backup,admin)).getMessage().contains("凭证"));
    assertEquals(10,order(stored).path("paid").asInt());assertEquals(1,history.size());
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }
  @Test void ambiguousLegacyOrdersRemainReadableButCannotReceivePayments() {
    ((ArrayNode) stored.path("customers")).addObject().put("id", "c2").put("name", "客户甲").put("balance", 0);
    order(stored).remove("customerId");
    assertEquals("客户甲", order(service.state()).path("customer").asText());
    assertTrue(order(service.state()).path("customerId").asText().isBlank());
    save(draft(), sales);
    var next = draft(); order(next).put("paid", 1).put("method", "银行转账");
    assertThrows(ApiException.class, () -> save(next, admin));
  }
  @Test void orphanLegacyOrderRequiresExplicitSelectionBeforePayment() {
    order(stored).remove("customerId"); order(stored).put("customer", "旧系统客户");
    save(draft(), sales); // Other business operations must remain available.
    var next = draft(); order(next).put("customerId", "c1");
    var saved = save(next, admin);
    assertEquals("c1", order(saved).path("customerId").asText());
    assertEquals("客户甲", order(saved).path("customer").asText());
  }
  @Test void paidLegacyAssociationCanBeRepairedExplicitlyWithoutChangingMoney() throws Exception {
    order(stored).remove("customerId"); order(stored).put("customer", "旧系统客户").put("paid", 10);
    history.add(json("""
      {"id":"r1","order":"o1","customer":"旧系统客户","amount":10,"type":"销售订单","method":"银行转账"}
      """));
    var next = draft(); order(next).put("customerId", "c1");
    save(next, admin);
    var capture = org.mockito.ArgumentCaptor.forClass(JsonNode.class);
    verify(db).receipt(capture.capture());assertEquals("c1", capture.getValue().path("customerId").asText());
  }

  @Test void amendmentRefundLedgerDoesNotBlockOrdinarySaveOrChangePrepaymentBalance() throws Exception {
    history.add(json("{\"id\":\"diff-1\",\"order\":\"o1\",\"customerId\":\"c1\",\"amount\":-5,\"type\":\"订单变更\",\"amendmentId\":\"BG-1\",\"method\":\"银行转账\"}"));
    var result=save(draft(),admin);
    assertEquals(0,result.path("customers").get(0).path("balance").asInt());
    assertEquals(100,result.path("orders").get(0).path("total").asInt());
  }
  @Test void ordinaryNegativeReceiptIsStillRejected() throws Exception {
    history.add(json("{\"id\":\"bad\",\"order\":\"o1\",\"customerId\":\"c1\",\"amount\":-5,\"type\":\"销售订单\",\"method\":\"银行转账\"}"));
    assertThrows(ApiException.class,()->save(draft(),admin));
  }

  @Test void restoreRejectsOlderShipmentAndMissingDifferenceReceiptBeforeWriting() throws Exception {
    var shipment=mapper.createObjectNode().put("orderId","o1").put("soId","CRM-new");
    shipment.set("snapshot",order(stored).deepCopy());
    shipment.putObject("amendment").putObject("settlement").put("id","diff-1");
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(i->mapper.readTree((String)i.getArgument(0)));
    var backup=mapper.createObjectNode().put("version",1);backup.set("state",draft());backup.putArray("receipts");
    backup.putArray("jstShipments").add(shipment.deepCopy().put("soId","CRM-old"));
    assertThrows(ApiException.class,()->service.restore(backup,admin));
    backup.putArray("jstShipments").add(shipment);
    assertThrows(ApiException.class,()->service.restore(backup,admin));
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }
  @Test void creditShipmentCannotOverrideRealReceiptsWithItsOldExecutionPaidSnapshot() throws Exception {
    order(stored).put("paid", 25);
    var shipment=mapper.createObjectNode().put("orderId","o1").put("creditFulfillment",true);
    shipment.putObject("effectiveOrder").put("total",100).put("paid",0).set("items",order(stored).path("items"));
    when(db.rows("SELECT payload FROM jst_shipments WHERE order_id=?","o1"))
        .thenAnswer(call->List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    assertEquals(25,BusinessService.receiptExecutionView(db,order(stored)).path("paid").asInt());
    shipment.put("creditFulfillment",false);
    assertEquals(0,BusinessService.receiptExecutionView(db,order(stored)).path("paid").asInt());
  }

  @Test void parallelCreditShipmentAllowsActualApprovalLifecycleWithoutUnlockingSubmittedContents() throws Exception {
    var snapshot=order(stored).deepCopy(); snapshot.put("status","审批中");
    var shipment=mapper.createObjectNode().put("orderId","o1").put("creditFulfillment",true); shipment.set("snapshot",snapshot);
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    for(String status:List.of("审批中","草稿","已批准")) {
      order(stored).put("status",status);
      var permitted=draft(); order(permitted).put("note","真实审批结果后的补充说明");
      assertEquals(status,order(save(permitted,admin)).path("status").asText());
    }
    var changed=draft();order(changed).put("total",101);((ObjectNode)order(changed).path("items").get(0)).put("price",101);
    assertThrows(ApiException.class,()->save(changed,admin)); assertTrue(history.isEmpty());
    shipment.put("creditFulfillment",false);
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    assertThrows(ApiException.class,()->save(draft(),admin));
  }

  @Test void durableTaskLocksSubmissionBeforeAnyShipmentExistsAndDoesNotLockCashOrApprovalStatus() throws Exception {
    order(stored).put("status","草稿").put("owner","销售甲");
    order(stored).putObject("approvalDraft").put("warehouseId","5").put("warehouseName","仓库")
        .put("recipientProvince","广东省").put("recipientCity","深圳市").put("recipientDistrict","龙岗区")
        .put("recipientName","收货人").put("recipientPhone","13800000000").put("recipientAddress","万科星火online10栋");
    var task=mapper.createObjectNode().put("orderId","o1").put("policyVersion",2).put("trigger","ORDER_SUBMISSION");
    task.set("orderSnapshot",order(stored).deepCopy().put("status","审批中"));
    when(db.rows("SELECT payload FROM jst_credit_pushes ORDER BY order_id")).thenReturn(List.of(Map.of("payload",task.toString())));
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    var permitted=draft();order(permitted).put("note","审批创建失败后保留的说明"); save(permitted,admin);
    for(String field:List.of("owner","recipientProvince","recipientCity","recipientDistrict","recipientName","recipientPhone","recipientAddress","warehouseName")) {
      var changed=draft();
      if(field.equals("owner"))order(changed).put(field,"销售乙"); else ((ObjectNode)order(changed).path("approvalDraft")).put(field,"另一份资料");
      assertThrows(ApiException.class,()->save(changed,admin),field);
    }
    assertEquals(0,order(stored).path("paid").asInt()); assertTrue(history.isEmpty());
    when(db.rows(contains("FROM jst_credit_pushes"),eq("o1"),eq("o1"),eq("o1"),eq("o1")))
        .thenReturn(List.of(Map.of("order_id","o1")));
    assertFalse(BusinessService.canStopFinancially(db,order(stored)));
  }

  @Test void backupIncludesDurableCreditTasksAndRestoreCannotEraseRewindOrInventThem() throws Exception {
    var task=mapper.createObjectNode().put("orderId","o1").put("policyVersion",2).put("trigger","ORDER_SUBMISSION")
        .put("status","UNKNOWN").put("soId","CRM-"+"a".repeat(32)).put("submissionId","submission-1");
    task.set("orderSnapshot",order(stored).deepCopy().put("status","审批中"));
    when(db.rows("SELECT payload FROM jst_credit_pushes ORDER BY order_id")).thenReturn(List.of(Map.of("payload",task.toString())));
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    var assets=mock(AssetService.class);when(assets.backup(any())).thenReturn(Map.of());service=new BusinessService(db,assets);
    var backup=(ObjectNode)mapper.valueToTree(service.backup(admin));
    assertEquals(task,backup.path("jstCreditPushes").get(0));
    var missing=backup.deepCopy();missing.remove("jstCreditPushes");
    assertThrows(ApiException.class,()->service.restore(missing,admin));
    var old=backup.deepCopy();((ObjectNode)old.path("jstCreditPushes").get(0)).put("status","QUEUED");
    assertThrows(ApiException.class,()->service.restore(old,admin));
    var injected=backup.deepCopy();injected.withArray("jstCreditPushes").add(task.deepCopy().put("orderId","fake"));
    assertThrows(ApiException.class,()->service.restore(injected,admin));
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
    service.restore(backup,admin);
    verify(db).state(any(JsonNode.class));
    verify(db.jdbc(),never()).update(startsWith("INSERT INTO jst_credit_pushes"),any(Object[].class));
  }
  @Test void restoreCannotEraseCreditModeOrAlterTheApprovedCreditSnapshot() throws Exception {
    var shipment=mapper.createObjectNode().put("orderId","o1").put("soId","CRM-"+"a".repeat(32)).put("creditFulfillment",true);
    shipment.set("snapshot",order(stored).deepCopy());
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    for(String field:new String[]{"creditFulfillment","snapshot"}) {
      var backup=mapper.createObjectNode().put("version",1);backup.set("state",draft());backup.putArray("receipts");
      var modified=shipment.deepCopy();modified.remove(field);backup.putArray("jstShipments").add(modified);
      assertThrows(ApiException.class,()->service.restore(backup,admin));
    }
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }
  private ObjectNode shortNumberShipment(String soId) {
    String number="N2611260001";order(stored).put("id",number);
    var shipment=mapper.createObjectNode().put("orderId",number).put("soId",soId).put("oId",123)
        .put("environment","production").put("status","SUBMITTING").put("busy",true).put("upstreamAttempted",true);
    shipment.set("snapshot",order(stored).deepCopy());
    shipment.putObject("request").put("so_id",soId).put("shop_id",1).put("wms_co_id",10048859);
    return shipment;
  }
  private void shipmentBackupMocks() throws Exception {
    when(db.parse(anyString())).thenAnswer(call->mapper.readTree(call.getArgument(0,String.class)));
    when(db.encode(any())).thenAnswer(call->mapper.writeValueAsString(call.getArgument(0)));
    when(db.rows(contains("order_number_reservations"),anyString())).thenReturn(List.of());
  }
  @ParameterizedTest
  @ValueSource(strings={"N2611260001","CRM-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
  void shipmentBackupRestoresTheExactFrozenBusinessOrLegacyExternalIdentity(String soId) throws Exception {
    var shipment=shortNumberShipment(soId);shipmentBackupMocks();
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    var assets=mock(AssetService.class);when(assets.backup(any())).thenReturn(Map.of());service=new BusinessService(db,assets);
    var backup=(ObjectNode)mapper.valueToTree(service.backup(admin));
    assertEquals(shipment,backup.path("jstShipments").get(0));
    service.restore(backup,admin);
    var encoded=org.mockito.ArgumentCaptor.forClass(String.class);
    verify(db.jdbc()).update(eq("INSERT IGNORE INTO jst_shipments(order_id,payload) VALUES(?,?)"),eq("N2611260001"),encoded.capture());
    var restored=mapper.readTree(encoded.getValue());
    assertEquals(soId,restored.path("soId").asText());assertEquals(shipment.path("request"),restored.path("request"));
    assertEquals(shipment.path("snapshot"),restored.path("snapshot"));assertEquals("UNKNOWN",restored.path("status").asText());
    assertFalse(restored.path("busy").asBoolean());assertEquals(0,order(stored).path("paid").asInt());
    verify(db,never()).receipt(any());
  }
  @Test void restoredShortExternalNumberMustMatchBothCurrentBusinessNumberAndFrozenSnapshot() throws Exception {
    shipmentBackupMocks();
    for(boolean forgeFrozenHeader:List.of(false,true)) {
      var shipment=shortNumberShipment(forgeFrozenHeader?"N2611260001":"N2611260002");
      ((ObjectNode)shipment.path("snapshot")).put("orderNumber","N2611260002");
      var backup=mapper.createObjectNode().put("version",1);backup.set("state",draft());backup.putArray("receipts");
      backup.putArray("jstShipments").add(shipment);
      var failure=assertThrows(ApiException.class,()->service.restore(backup,admin));
      assertTrue(failure.getMessage().contains("发货备份与订单不匹配"),failure.getMessage());
    }
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }
  @Test void existingShortShipmentCannotBeRenamedOrReboundThroughRestore() throws Exception {
    var shipment=shortNumberShipment("N2611260001");shipmentBackupMocks();
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    var changed=shipment.deepCopy().put("soId","N2611260002");
    ((ObjectNode)changed.path("request")).put("so_id","N2611260002");
    ((ObjectNode)changed.path("snapshot")).put("orderNumber","N2611260002");
    var backup=mapper.createObjectNode().put("version",1);backup.set("state",draft());backup.putArray("receipts");
    backup.putArray("jstShipments").add(changed);
    var failure=assertThrows(ApiException.class,()->service.restore(backup,admin));
    assertTrue(failure.getMessage().contains("备份早于现有聚水潭变更"));
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }
  @Test void effectiveAndPendingShipmentProductsCannotBeDeleted() throws Exception {
    ((ArrayNode)stored.path("products")).addObject().put("id","p2").put("name","变更新商品");
    var shipment=json("{\"orderId\":\"o1\",\"effectiveOrder\":{\"items\":[{\"product\":\"p2\"}]}}");
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(i->mapper.readTree((String)i.getArgument(0)));
    ((ObjectNode)shipment).set("snapshot",order(stored).deepCopy());
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    var next=draft();((ArrayNode)next.path("products")).remove(1);
    var error=assertThrows(ApiException.class,()->save(next,admin));
    assertEquals("商品资料由聚水潭管理，请使用同步商品，不能在CRM新增、编辑或删除",error.getMessage());
  }

  @Test void restoreCannotDropExternallyConfirmedChangeHistory() throws Exception {
    var shipment=mapper.createObjectNode().put("orderId","o1").put("soId","CRM-same");
    shipment.set("snapshot",order(stored).deepCopy());
    shipment.putArray("externalChanges").addObject().put("id","EXT-1").put("status","CONFIRMED");
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(i->mapper.readTree((String)i.getArgument(0)));
    var backup=mapper.createObjectNode().put("version",1);backup.set("state",draft());backup.putArray("receipts");
    var old=shipment.deepCopy();old.remove("externalChanges");backup.putArray("jstShipments").add(old);
    var error=assertThrows(ApiException.class,()->service.restore(backup,admin));assertTrue(error.getMessage().contains("备份早于现有聚水潭变更"));
    verify(db,never()).state(any(JsonNode.class));verify(db,never()).receipt(any());
  }

  @Test void restoreCannotEraseTheDurableExternalJournal() throws Exception {
    var shipment=mapper.createObjectNode().put("orderId","o1").put("soId","CRM-same");shipment.set("snapshot",order(stored).deepCopy());
    shipment.putArray("externalTimeline").addObject().put("id","log-1").put("type","DETECTED");
    when(db.rows("SELECT payload FROM jst_shipments")).thenReturn(List.of(Map.of("payload",shipment.toString())));
    when(db.parse(anyString())).thenAnswer(i->mapper.readTree((String)i.getArgument(0)));
    var backup=mapper.createObjectNode().put("version",1);backup.set("state",draft());backup.putArray("receipts");
    var old=shipment.deepCopy();old.remove("externalTimeline");backup.putArray("jstShipments").add(old);
    assertThrows(ApiException.class,()->service.restore(backup,admin));verify(db,never()).state(any(JsonNode.class));
  }

  @Test void eachOrderEditRecordsExactBeforeAfterAndActor() {
    order(stored).put("status", "草稿");
    var next=draft(); order(next).put("note", "新的备注"); save(next, admin);
    var capture=org.mockito.ArgumentCaptor.forClass(JsonNode.class);
    verify(db).audit(eq("admin"), eq("修改订单"), capture.capture());
    var detail=capture.getValue(); assertEquals("o1",detail.path("orderId").asText());
    assertFalse(detail.path("before").has("note")); assertEquals("新的备注",detail.path("after").path("note").asText());
    assertEquals("note",detail.path("changes").get(0).path("field").asText());
    assertEquals(2,detail.path("revisionAfter").asInt());
  }
  @Test void unchangedSaveDoesNotInventAnOrderModification() {
    save(draft(),admin); verify(db,never()).audit(anyString(),eq("修改订单"),any(JsonNode.class));
  }
  @Test void paymentHasBothOrderDifferenceAndReceiptJournal() {
    var next=draft();order(next).put("paid",25);order(next).put("method","银行转账");save(next,admin);
    verify(db).audit(eq("admin"),eq("修改订单"),any(JsonNode.class));
    var capture=org.mockito.ArgumentCaptor.forClass(JsonNode.class);
    verify(db).audit(eq("admin"),eq("新增收款流水"),capture.capture());
    assertEquals("o1",capture.getValue().path("orderId").asText());
    assertEquals(25,capture.getValue().path("after").path("amount").asInt());
  }
  @Test void invalidModificationCannotWriteSuccessJournal() {
    var next=draft();order(next).put("total",-1);assertThrows(ApiException.class,()->save(next,admin));
    verify(db,never()).audit(anyString(),anyString(),any(JsonNode.class));
  }
  @Test void orderHistoryRequiresBusinessReadPermission() {
    assertThrows(ApiException.class,()->service.orderHistory("o1",new Actor("blocked","待授权",Set.of())));
  }

  @Test void editingAndCreationInOneSaveEachHaveTheirOwnJournal() {
    order(stored).put("status","草稿");var next=draft();order(next).put("note","草稿补充说明");
    var created=order(next).deepCopy();created.put("id","o2").put("status","草稿");((ArrayNode)next.path("orders")).add(created);
    save(next,admin);
    var edited=org.mockito.ArgumentCaptor.forClass(JsonNode.class);var added=org.mockito.ArgumentCaptor.forClass(JsonNode.class);
    verify(db).audit(eq("admin"),eq("修改订单"),edited.capture());verify(db).audit(eq("admin"),eq("新建订单"),added.capture());
    assertEquals("草稿",edited.getValue().path("before").path("status").asText());
    assertEquals("草稿",edited.getValue().path("after").path("status").asText());
    assertEquals("草稿补充说明",edited.getValue().path("after").path("note").asText());
    assertEquals("o2",added.getValue().path("orderId").asText());assertTrue(added.getValue().path("before").isNull());
  }

  @ParameterizedTest @ValueSource(strings={"销售订单", "海外提货单", "预收款订单"})
  void noDefinitionOrOptionalFlagCanReenableOrdinaryLocalApproval(String type) {
    order(stored).put("type", type).put("status", "草稿");
    for (Actor actor : List.of(admin, sales)) {
      for (String status : List.of("已批准", "审批中")) {
        var next = draft(); order(next).put("status", status);
        assertTrue(assertThrows(ApiException.class, () -> save(next, actor)).getMessage().contains("飞书"));
      }
    }
    verify(db, never()).state(any(JsonNode.class));
  }

  @ParameterizedTest @ValueSource(strings={"销售订单", "海外提货单", "预收款订单"})
  void ordinaryBackupRestoreCannotApproveAnExistingDraftWithoutAFeishuDefinition(String type) {
    order(stored).put("type", type).put("status", "草稿");
    var next = draft(); order(next).put("status", "已批准");
    var backup = mapper.createObjectNode().put("version", 1);
    backup.set("state", next); backup.putArray("receipts");
    assertTrue(assertThrows(ApiException.class, () -> service.restore(backup, admin)).getMessage().contains("飞书"));
    verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @Test void settlementCannotBeApprovedLocallyEvenByAnApprover() {
    order(stored).put("source", JushuitanDocumentService.SETTLEMENT_SOURCE).put("status", "审批中");
    order(stored).putObject("settlement").put("cycle", "month").put("periodStart", "2026-10-01").put("periodEnd", "2026-10-31");
    order(stored).putArray("items");
    var next = draft(); order(next).put("status", "已批准");
    for (Actor actor : List.of(sales, admin))
      assertTrue(assertThrows(ApiException.class, () -> save(next, actor)).getMessage().contains("飞书"));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void backupRestoreCannotBypassSettlementFeishuApproval() {
    order(stored).put("source", JushuitanDocumentService.SETTLEMENT_SOURCE).put("status", "审批中");
    order(stored).putObject("settlement").put("cycle", "month").put("periodStart", "2026-10-01").put("periodEnd", "2026-10-31");
    order(stored).putArray("items");
    var next = draft(); order(next).put("status", "已批准");
    var backup = mapper.createObjectNode().put("version", 1);
    backup.set("state", next); backup.putArray("receipts");
    assertTrue(assertThrows(ApiException.class, () -> service.restore(backup, admin)).getMessage().contains("飞书"));
    verify(db, never()).state(any(JsonNode.class)); verify(db, never()).receipt(any());
  }

  @Test void offlineCustomerMigrationCannotBeUsedToApproveAnOrdinaryOrder() {
    order(stored).put("status", "草稿");
    var next = draft(); order(next).put("status", "已批准");
    var body = mapper.createObjectNode().put("revision", stored.path("revision").asLong()); body.set("data", next);
    var operator = new Actor("ops", "管理员", Set.of("business.read", "business.write", "order.approve", "payment.write", "system.manage"));
    assertTrue(assertThrows(ApiException.class, () -> service.saveLegacyMigration(body, operator)).getMessage().contains("飞书"));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void latestBackupCanRestoreTheDerivedAssociationOfAnApprovedHistoricalOrder() {
    order(stored).remove("customerId");
    var assets = mock(AssetService.class); when(assets.backup(any())).thenReturn(Map.of());
    service = new BusinessService(db, assets);
    var backup = mapper.valueToTree(service.backup(admin));
    assertEquals("c1", order(backup.path("state")).path("customerId").asText());
    assertFalse(order(stored).has("customerId"));
    service.restore(backup, admin);
    assertEquals("c1", order(stored).path("customerId").asText());
    assertEquals("已批准", order(stored).path("status").asText());
    verify(db, never()).receipt(any());
  }

  @Test void latestBackupWithActiveReceiptCanRestoreTheSameDerivedHistoricalAssociation() throws Exception {
    order(stored).remove("customerId");
    var active = json("{\"id\":\"receipt-1\",\"status\":\"PENDING\",\"allocations\":[{\"orderId\":\"o1\",\"amount\":1}]}");
    when(db.parse(anyString())).thenAnswer(call -> mapper.readTree(call.getArgument(0, String.class)));
    when(db.rows("SELECT payload FROM feishu_receipt_approvals ORDER BY id"))
        .thenReturn(List.of(Map.of("payload", active.toString())));
    when(db.rows(argThat(sql -> sql != null && sql.contains("feishu_receipt_approvals") && sql.contains("WHERE status IN"))))
        .thenReturn(List.of(Map.of("payload", active.toString())));
    var assets = mock(AssetService.class); when(assets.backup(any())).thenReturn(Map.of());
    service = new BusinessService(db, assets);
    var backup = mapper.valueToTree(service.backup(admin));
    service.restore(backup, admin);
    assertEquals("c1", order(stored).path("customerId").asText());
    assertEquals("已批准", order(stored).path("status").asText());
    assertEquals(0, order(stored).path("paid").asInt());
    verify(db, never()).receipt(any());
  }

  @ParameterizedTest @ValueSource(strings={"orphan", "ambiguous", "other-customer"})
  void restoreCannotChooseAnotherAssociationForAnApprovedHistoricalOrder(String kind) {
    order(stored).remove("customerId");
    if (kind.equals("orphan")) order(stored).put("customer", "未匹配旧客户");
    else ((ArrayNode) stored.path("customers")).addObject().put("id", "c2")
        .put("name", kind.equals("ambiguous") ? "客户甲" : "客户乙").put("balance", 0);
    var next = draft(); order(next).put("customerId", "c1");
    if (kind.equals("other-customer")) order(next).put("customerId", "c2").put("customer", "客户乙");
    var backup = mapper.createObjectNode().put("version", 1); backup.set("state", next); backup.putArray("receipts");
    assertTrue(assertThrows(ApiException.class, () -> service.restore(backup, admin)).getMessage().contains("飞书"));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void prepaymentProductsAreOptionalAndTheirTotalIsIndependent() {
    order(stored).put("type", "预收款订单").put("status", "草稿");
    var next = draft(); order(next).put("total", 50);
    assertEquals(50, order(save(next, sales)).path("total").asInt());
    assertEquals(1, order(stored).path("items").size());
    var empty = draft(); order(empty).putArray("items");
    assertTrue(order(save(empty, sales)).path("items").isEmpty());
  }
  @Test void decimalUnitPriceIsPreservedAndMultipliedBeforeRoundingTheTotal() {
    order(stored).put("status", "草稿");
    var next = draft(); order(next).put("total", "1285.00");
    ((ObjectNode) order(next).path("items").get(0)).put("qty", "30").put("price", "42.8333");
    var result = order(save(next, sales));
    assertEquals("42.8333", result.at("/items/0/price").asText());
    assertEquals("1285.00", result.path("total").asText());
  }
  @Test void fractionalCentLinesAreSummedBeforeRoundingOnce() {
    order(stored).put("status", "草稿");
    var next = draft(); order(next).put("total", "0.01");
    var lines = order(next).putArray("items");
    for (int i = 0; i < 2; i++) lines.addObject().put("product", "p1").put("qty", "1").put("price", "0.0049");
    assertEquals("0.01", order(save(next, sales)).path("total").asText());
    var wrong = draft(); order(wrong).put("total", "0.00");
    assertThrows(ApiException.class, () -> save(wrong, sales));
  }
  @Test void unitPriceRejectsNegativeSevenDecimalAndOverLimitValues() {
    order(stored).put("status", "草稿");
    for (String price : List.of("-1", "1.1234567", "999999999999.990001")) {
      var next = draft();
      ((ObjectNode) order(next).path("items").get(0)).put("price", price);
      assertTrue(assertThrows(ApiException.class, () -> save(next, sales)).getMessage().contains("单价"));
    }
  }
  @Test void suppliedPrepaymentProductsStillValidateQuantityPrecisionAndCatalogOwnership() {
    order(stored).put("type", "预收款订单").put("status", "草稿");
    for (String quantity : List.of("0", "-1", "0.1234567", "1000000001")) {
      var next = draft(); ((ObjectNode) order(next).path("items").get(0)).put("qty", quantity);
      assertThrows(ApiException.class, () -> save(next, sales));
    }
    var invalidPrice = draft(); ((ObjectNode) order(invalidPrice).path("items").get(0)).put("price", "1.0000001");
    assertThrows(ApiException.class, () -> save(invalidPrice, sales));
    var unknown = draft(); ((ObjectNode) order(unknown).path("items").get(0)).put("product", "missing");
    assertThrows(ApiException.class, () -> save(unknown, sales));
  }
  @Test void safeSoftDeletionRetainsTheOrderAndCannotBeReversedThroughSaveOrRestore() {
    order(stored).put("status", "草稿");
    when(db.rows("SELECT id FROM order_revisions WHERE order_id=? LIMIT 1", "o1")).thenReturn(List.of());
    when(db.rows("SELECT id FROM receipts WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.order'))=? LIMIT 1", "o1")).thenReturn(List.of());
    when(db.rows("SELECT status,instance_code FROM feishu_order_approvals WHERE order_id=? FOR UPDATE", "o1")).thenReturn(List.of());
    var deleted = service.deleteOrder("o1", sales);
    String at = order(deleted).path("deletedAt").asText();
    assertFalse(at.isBlank()); assertEquals("已取消", order(deleted).path("status").asText());
    assertEquals(at, order(service.deleteOrder("o1", sales)).path("deletedAt").asText());
    var changed = draft(); order(changed).remove("deletedAt"); order(changed).put("status", "草稿");
    assertThrows(ApiException.class, () -> save(changed, admin));
    var backup = mapper.createObjectNode().put("version", 1); backup.set("state", changed); backup.putArray("receipts");
    assertThrows(ApiException.class, () -> service.restore(backup, admin));
  }
  @Test void deletionRejectsApprovedOrFinanciallyReferencedOrders() {
    assertThrows(ApiException.class, () -> service.deleteOrder("o1", admin));
    order(stored).put("status", "草稿");
    when(db.rows("SELECT id FROM receipts WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.order'))=? LIMIT 1", "o1"))
        .thenReturn(List.of(Map.of("id", "historical-zero-net")));
    assertThrows(ApiException.class, () -> service.deleteOrder("o1", admin));
  }
  @Test void stateCannotForgeCancellationOrDeletionMarkers() {
    var canceled = draft(); order(canceled).put("status", "已取消");
    assertThrows(ApiException.class, () -> save(canceled, admin));
    var deleted = draft(); order(deleted).put("deletedAt", "2026-11-23T00:00:00Z");
    assertThrows(ApiException.class, () -> save(deleted, admin));
  }
  @ParameterizedTest @ValueSource(strings={"canceled", "deleted"})
  void archivedOrdersKeepTheirRecordedNameWhileCustomerRenameRemainsAvailable(String kind) {
    order(stored).put("status", "已取消");
    if (kind.equals("deleted")) order(stored).put("deletedAt", "2026-11-23T00:00:00Z");
    var next = draft(); ((ObjectNode) next.path("customers").get(0)).put("name", "客户新名称");
    var result = save(next, sales);
    assertEquals("客户新名称", result.path("customers").get(0).path("name").asText());
    assertEquals("客户甲", order(result).path("customer").asText());
    assertEquals("c1", order(result).path("customerId").asText());
    assertEquals("已取消", order(result).path("status").asText());
    assertEquals(kind.equals("deleted"), order(result).hasNonNull("deletedAt"));
  }
  @Test void newReceiptStoresAProductSnapshotWithoutChangingMoney() {
    var next = draft(); order(next).put("paid", 25).put("method", "银行转账"); save(next, admin);
    var receipt = history.get(0);
    assertEquals("snapshot", receipt.path("itemsSource").asText());
    assertEquals("产品", receipt.path("items").get(0).path("name").asText());
    assertEquals(1, receipt.path("items").get(0).path("qty").asInt());
    assertEquals(25, receipt.path("amount").asInt());
    ((ObjectNode) stored.path("products").get(0)).put("name", "修改后的商品");
    assertEquals("产品", service.receipts(admin).get(0).path("items").get(0).path("name").asText());
  }
  @Test void legacyReceiptsAreEnrichedOnlyForDisplayAndBackupKeepsTheirOriginalShape() {
    history.add(mapper.createObjectNode().put("id", "r1").put("order", "o1").put("customerId", "c1").put("amount", -10)
        .put("type", "订单变更").put("amendmentId", "refund-1").put("method", "银行转账"));
    var view = service.receipts(admin).get(0);
    assertEquals("order", view.path("itemsSource").asText()); assertEquals(-10, view.path("amount").asInt());
    assertFalse(history.get(0).has("items"));
    var assets = mock(AssetService.class); when(assets.backup(any())).thenReturn(Map.of());
    service = new BusinessService(db, assets);
    var backup = mapper.valueToTree(service.backup(admin));
    assertFalse(backup.path("receipts").get(0).has("items"));
    assertFalse(backup.path("receipts").get(0).has("itemsSource"));
    verify(db, never()).receipt(any());
  }
  @Test void explicitDerivedReceiptItemsNeverBecomeAnInventedHistoricalSnapshot() {
    var receipt = mapper.createObjectNode().put("amount", 10).put("itemsSource", "order"); receipt.putArray("items");
    assertEquals("order", BusinessService.receiptItems(receipt, order(stored), Map.of()).path("itemsSource").asText());
    assertEquals("unknown", BusinessService.receiptItems(receipt, null, Map.of()).path("itemsSource").asText());
    receipt.put("itemsSource", "unknown");
    assertEquals("unknown", BusinessService.receiptItems(receipt, null, Map.of()).path("itemsSource").asText());
  }
  @Test void missingCatalogKeepsAvailableLineLabelsAndExplicitEmptySnapshotsStayEmpty() {
    var order = mapper.createObjectNode(); order.putArray("items").addObject().put("product", "old").put("name", "历史行名称")
        .put("sku", "OLD-SKU").put("model", "历史规格").put("qty", 2).put("price", 3);
    var result = BusinessService.receiptItems(mapper.createObjectNode(), order, Map.of());
    assertEquals("历史行名称", result.path("items").get(0).path("name").asText());
    assertEquals("OLD-SKU", result.path("items").get(0).path("sku").asText());
    var empty = mapper.createObjectNode(); empty.putArray("items");
    assertTrue(BusinessService.receiptItems(empty, order, Map.of()).path("items").isEmpty());
    assertEquals("snapshot", BusinessService.receiptItems(empty, order, Map.of()).path("itemsSource").asText());
  }

}
