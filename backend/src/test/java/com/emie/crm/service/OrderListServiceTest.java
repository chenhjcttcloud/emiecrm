package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderListServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final Actor reader = new Actor("reader", "销售", Set.of("business.read"));
  private final Actor overseas = new Actor("overseas", "销售", Set.of("business.read"), true);
  private CrmRepository db;
  private BusinessService business;
  private JushuitanService jushuitan;
  private OrderListService service;
  private ObjectNode state;
  private List<JsonNode> shipments;

  @BeforeEach void setup() {
    state = mapper.createObjectNode().put("revision", 91);
    state.putArray("orders"); state.putArray("products");
    state.putArray("customers").addObject().put("id", "c1").put("name", "客户甲").put("owner", "客户负责人");
    db = mock(CrmRepository.class); business = mock(BusinessService.class); jushuitan = mock(JushuitanService.class);
    shipments = new ArrayList<>();
    when(business.state()).thenAnswer(call -> state.deepCopy());
    when(business.state(anyLong())).thenAnswer(call -> state.deepCopy());
    when(jushuitan.orderListRecords()).thenAnswer(call -> List.copyOf(shipments));
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.tree(any())).thenAnswer(call -> mapper.valueToTree(call.getArgument(0)));
    when(db.encode(any())).thenAnswer(call -> mapper.writeValueAsString(call.getArgument(0)));
    when(db.rows(anyString(), any(Object[].class))).thenReturn(List.of());
    service = new OrderListService(db, business, jushuitan);
  }

  private OrderListService.Filters filters(String q, String type, String customer, String status, String owner,
                                           String from, String to, String sort) {
    return new OrderListService.Filters(q, type, customer, status, owner, from, to, sort);
  }
  private OrderListService.Filters defaults() { return filters("", "销售订单", "", "", "", "", "", "desc"); }
  private ObjectNode order(String id, String status, String total) {
    return ((ArrayNode)state.path("orders")).addObject().put("id", id).put("type", "销售订单").put("status", status)
        .put("customerId", "c1").put("customer", "客户甲").put("owner", "张三").put("total", total).put("paid", 0)
        .put("updated", "2026-12-10T16:00:00Z");
  }
  private List<String> ids(JsonNode response) {
    var ids = new ArrayList<String>(); response.path("rows").forEach(row -> ids.add(row.path("id").asText())); return ids;
  }

  @ParameterizedTest @CsvSource({"销售,true,false","管理员,true,true","管理员,false,false"})
  void cancelledCreditRowsExposeActionsToBoundSubmitterAndAdministrator(String role, boolean bound, boolean canActForOther) {
    var actor = new Actor("sales",role,Set.of("business.read","business.write"));
    var identity = new FeishuChangeVerification.Binding("sales","ou_test");
    when(jushuitan.submitterIdentities()).thenReturn(new FeishuChangeVerification.Identities(bound ? Map.of("sales",identity) : Map.of()));
    when(db.rows(startsWith("SELECT r.order_id,r.actor_name"),any(Object[].class))).thenReturn(List.of(
        java.util.Map.of("order_id","mine","actor_name","sales"),java.util.Map.of("order_id","other","actor_name","other")));
    for (var id : List.of("mine","other","unknown")) {
      order(id,"已批准","100").put("owner",id.equals("mine")?"张三":"李四");
      shipments.add(mapper.createObjectNode().put("orderId",id).put("environment","sandbox")
          .put("status","CANCELLED").put("nativeStatus","Cancelled").put("creditFulfillment",true));
    }
    var result = service.list(1,20,defaults(),actor);
    assertEquals(bound,result.at("/shipments/mine/canSubmitForOrder").booleanValue());
    assertEquals(canActForOther,result.at("/shipments/other/canSubmitForOrder").booleanValue());
    assertFalse(result.at("/shipments/unknown/canSubmitForOrder").asBoolean(true));
    assertFalse(result.toString().contains("ou_test"));
    verify(jushuitan,times(1)).submitterIdentities();
  }

  @Test void workbookIncludesEveryFilteredOrderWithoutRepeatingPayments() throws Exception {
    var actor = new Actor("finance","财务",Set.of("order.read","order.items.read","payment.read"),false,
        new com.emie.crm.security.ShopScope("sandbox",Set.of("1")));
    state.withArray("products").addObject().put("id","p1").put("name","=1+1").put("code","00123").put("jstSku","000456");
    for (int i=0; i<110; i++) {
      var o = order("N"+i,"已批准","36").put("accessShopId","1").put("paid","7").put("freight","6")
          .put("created","2026-12-09");
      o.withArray("items").addObject().put("product","p1").put("qty","2").put("price","10");
      o.withArray("items").addObject().put("product","p1").put("qty","1").put("price","10");
    }
    order("private","已批准","888").put("accessShopId","2");
    order("draft","草稿","1").put("accessShopId","1");
    order("tax","已批准","1").put("accessShopId","1").put("taxDeclaration",true);
    order("deleted","已批准","1").put("accessShopId","1").put("deletedAt","2026-01-01");
    var filter = filters("","all","","已批准","张三","2026-12-11","2026-12-11","asc");
    try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(service.workbook(filter,true,actor)))) {
      var lines = book.getSheet("订单明细");
      var summary = book.getSheet("订单汇总");
      assertEquals(220, lines.getLastRowNum());
      assertEquals(110, summary.getLastRowNum());
      assertEquals("2026-12-09", summary.getRow(1).getCell(5).getStringCellValue());
      assertEquals("2026-12-11 00:00:00", summary.getRow(1).getCell(6).getStringCellValue());
      assertEquals(36, summary.getRow(1).getCell(7).getNumericCellValue());
      assertEquals(6, summary.getRow(1).getCell(8).getNumericCellValue());
      assertEquals(29, summary.getRow(1).getCell(10).getNumericCellValue());
      assertEquals("=1+1",lines.getRow(1).getCell(6).getStringCellValue());
      assertEquals("000456",lines.getRow(1).getCell(7).getStringCellValue());
      assertEquals("00123",lines.getRow(1).getCell(8).getStringCellValue());
      assertEquals(20,lines.getRow(1).getCell(14).getNumericCellValue());
      assertEquals(10,lines.getRow(2).getCell(14).getNumericCellValue());
      assertEquals(7,lines.getRow(1).getCell(20).getNumericCellValue());
      assertNull(lines.getRow(2).getCell(20));
      assertEquals(23,lines.getRow(0).getLastCellNum());
    }
    var ordersOnly = new Actor("o","只读",Set.of("order.read"));
    assertThrows(ApiException.class,()->service.workbook(filter,true,ordersOnly));
    assertThrows(ApiException.class,()->service.workbook(filter,false,new Actor("r","流水",Set.of("payment.read"))));
    try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(service.workbook(filter,false,actor)))) {
      assertEquals(1,book.getNumberOfSheets());
      assertEquals(110,book.getSheet("订单汇总").getLastRowNum());
    }
  }

  @Test void workbookUsesExecutionLinesAndExcludesCreditTenderFromPaid() throws Exception {
    var order = order("exec","已批准","90").put("paid",5);
    order.withArray("items").addObject().put("product","old").put("qty","1").put("price","90");
    var shipment=mapper.createObjectNode().put("orderId","exec").put("creditFulfillment",true);
    shipment.putObject("effectiveOrder").put("total",50).put("paid",50).putArray("items")
        .addObject().put("product","new").put("name","执行商品").put("qty",1).put("price",50);
    shipments.add(shipment);
    order("empty","草稿","0");
    try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(service.workbook(defaults(),true,reader)))) {
      assertEquals(2,book.getSheet("订单汇总").getLastRowNum());
      var lines=book.getSheet("订单明细");
      assertEquals(1,lines.getLastRowNum());
      var row=lines.getRow(1);
      assertEquals("执行商品",row.getCell(6).getStringCellValue());
      assertEquals(50,row.getCell(19).getNumericCellValue());
      assertEquals(5,row.getCell(20).getNumericCellValue());
      assertEquals(45,row.getCell(21).getNumericCellValue());
    }
  }

  @Test void orderReaderOnlyGetsVisibleOrdersAndReferencedItems() {
    var finance = new Actor("viewer", "财务", Set.of("order.read"), false,
        new com.emie.crm.security.ShopScope("sandbox", Set.of("27")));
    var visible = order("visible", "已批准", "10").put("accessShopId", "27");
    visible.putArray("items").addObject().put("product", "p1").put("qty", 1).put("price", 10);
    order("foreign", "草稿", "20").put("accessShopId", "28").put("customer", "不可见客户");
    order("deleted", "已取消", "30").put("accessShopId", "27").put("deletedAt", "deleted").put("owner", "不可见人员");
    order("tax", "草稿", "40").put("accessShopId", "27").put("taxDeclaration", true);
    state.withArray("products").addObject().put("id", "p1").put("name", "商品").put("cost", "不可见成本");
    state.withArray("products").addObject().put("id", "p2").put("name", "不可见商品");
    state.withArray("customers").addObject().put("id", "c2").put("name", "不可见其他客户");
    var list = service.list(1, 20, defaults(), finance);
    assertEquals(List.of("visible"), ids(list));
    assertFalse(list.toString().contains("不可见"));
    assertEquals(2, service.export(defaults(), finance).lines().count());
    var shipment = mapper.createObjectNode().put("orderId", "visible");
    shipment.putObject("effectiveOrder").put("total", 15).putArray("items").addObject().put("product", "p1").put("qty", 2);
    shipment.putObject("request").put("secret", "不可见请求");
    when(jushuitan.orderShipment("visible", finance)).thenReturn(shipment);
    var detail = service.detail("visible", finance);
    assertEquals(15, detail.at("/shipment/effectiveOrder/total").asInt());
    assertEquals(2, detail.at("/shipment/effectiveOrder/items/0/qty").asInt());
    assertEquals("商品", detail.at("/products/0/name").asText());
    assertFalse(detail.toString().contains("不可见"));
    assertFalse(detail.has("customers"));
    for (String id : List.of("foreign", "deleted", "tax", "missing"))
      assertEquals(404, assertThrows(ApiException.class, () -> service.detail(id, finance)).status());
    var none = new Actor("none", "财务", Set.of());
    assertEquals(403, assertThrows(ApiException.class, () -> service.detail("visible", none)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.list(1, 20, defaults(), none)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.export(defaults(), none)).status());
  }

  @Test void listIsPageScopedDisplayOnlyAndNeverLeaksTheSaveSnapshotOrLargeDetails() {
    var row = order("one", "草稿", "100").put("orderNumber", "N2612110001").put("created", "2026-12-11");
    row.putArray("items").addObject().put("raw", "large item body".repeat(5000));
    row.putObject("legacySource").put("system", "legacy-feishu-crm").put("raw", "original".repeat(5000))
        .putArray("issues").add("private issue contents");
    row.putObject("approvalDraft").put("creditFulfillment", true).put("recipientAddress", "private address");
    row.putArray("attachments").addObject().put("url", "/api/assets/hash").put("name", "凭证.png").put("raw", "large attachment body");
    row.putObject("settlement").put("cycle", "month").put("raw", "large settlement body");
    var shipment = mapper.createObjectNode().put("orderId", "one").put("status", "ACCEPTED").put("creditFulfillment", true)
        .put("oId", 100).put("nativeStatus", "WaitFConfirm");
    shipment.putObject("effectiveOrder").put("total", "120").put("paid", "30").putArray("items").addObject().put("raw", "execution body");
    shipment.putObject("request").put("receiver_address", "private recipient address");
    shipment.putArray("events").add("private event body"); shipments.add(shipment);
    order("two", "审批中", "50");
    shipments.add(mapper.createObjectNode().put("orderId", "two").put("status", "SHIPPED"));
    var before = state.deepCopy();
    JsonNode result = service.list(1, 1, defaults(), reader);
    assertTrue(result.path("displayOnly").asBoolean()); assertEquals(91, result.path("revision").asInt());
    assertEquals(2, result.path("total").asInt()); assertEquals(List.of("one"), ids(result));
    JsonNode displayed = result.path("rows").get(0);
    assertFalse(displayed.has("items")); assertFalse(displayed.path("legacySource").has("raw"));
    assertEquals(1, displayed.path("legacySource").path("issues").size());
    assertFalse(displayed.path("approvalDraft").has("recipientAddress"));
    assertEquals(2, displayed.path("attachments").get(0).size());
    assertEquals("month", displayed.path("settlement").path("cycle").asText());
    assertEquals(1, result.path("shipments").size());
    assertEquals("120", result.at("/shipments/one/effectiveOrder/total").asText());
    assertFalse(result.at("/shipments/one/effectiveOrder").has("items"));
    assertFalse(result.at("/shipments/one").has("request")); assertFalse(result.at("/shipments/one").has("events"));
    assertFalse(result.has("products")); assertFalse(result.has("customers"));
    assertEquals(before, state); verify(business).state(); verify(db, never()).state(anyBoolean());
    verify(db, never()).state(any(JsonNode.class)); verify(jushuitan).orderListRecords(); verifyNoMoreInteractions(jushuitan);
  }

  @ParameterizedTest
  @CsvSource({"QUEUED,PENDING", "SUBMITTING,PENDING", "PENDING,PENDING", "UNKNOWN,PENDING",
      "FAILED,PENDING", "APPROVED,APPLY_BLOCKED"})
  void externalApprovalOnlyExposesTheTwoDisplayStatuses(String status, String applicationStatus) {
    order("one", "已批准", "100");
    var shipment = mapper.createObjectNode().put("orderId", "one");
    shipment.putObject("externalDifference").put("id", "current").put("fingerprint", "fp")
        .putObject("after").put("receiver_address", "private address");
    shipment.putObject("externalApproval").put("id", "approval").put("changeId", "current").put("fingerprint", "fp")
        .put("status", status).put("applicationStatus", applicationStatus).put("requestedBy", "private name")
        .put("instanceCode", "private code").put("reason", "private reason").putArray("form").add("private form");
    shipment.putArray("externalApprovalHistory").add("private history");
    shipments.add(shipment);
    var before = shipment.deepCopy();
    var row = service.list(1, 1, defaults(), reader).at("/shipments/one");
    assertEquals(mapper.createObjectNode().put("present", true), row.path("externalDifference"));
    assertEquals(mapper.createObjectNode().put("status", status).put("applicationStatus", applicationStatus),
        row.path("externalApproval"));
    assertFalse(row.has("externalApprovalHistory"));
    assertEquals(before, shipment);
  }

  @Test void financeCanFindOverpaymentsWithoutExposingErpDetailsOrChangingTheApprovedStatus() {
    var order = order("one", "已批准", "1000").put("paid", 950);
    order("two", "已批准", "500");
    var shipment = mapper.createObjectNode().put("orderId", "one").put("creditFulfillment", true).put("externalReadVerified", true);
    shipment.putObject("externalDifference").put("kind", "CONTENT").put("coreChanged", true)
        .putObject("after").put("pay_amount", "900").put("receiver_address", "private address");
    shipments.add(shipment);
    var filter = filters("", "销售订单", "", "超收待财务核对", "", "", "", "desc");
    var result = service.list(1, 15, filter, reader);
    assertEquals(List.of("one"), ids(result));
    assertEquals("已批准", result.at("/rows/0/status").asText());
    assertTrue(result.at("/options/statuses").toString().contains("超收待财务核对"));
    assertEquals(mapper.createObjectNode().put("present", true).put("financeReview", true),
        result.at("/shipments/one/externalDifference"));
    assertFalse(result.toString().contains("private address"));
    shipment.putObject("effectiveOrder").put("paid", 700).put("total", 1000);
    var csv = service.export(filter, reader);
    assertTrue(csv.contains("\"1000\",\"950\""));
    assertFalse(csv.contains("two"));
    order.put("paid", 900);
    assertTrue(ids(service.list(1, 15, filter, reader)).isEmpty());
  }

  @Test void aKnownChangeIdOrFingerprintMismatchHidesOnlyThePreviousApproval() {
    order("one", "已批准", "100");
    var shipment = mapper.createObjectNode().put("orderId", "one");
    shipments.add(shipment);
    var difference = shipment.putObject("externalDifference").put("id", "current").put("fingerprint", "fp");
    var approval = shipment.putObject("externalApproval").put("status", "PENDING");
    assertEquals("PENDING", service.list(1, 1, defaults(), reader).at("/shipments/one/externalApproval/status").asText());
    approval.put("changeId", "old").put("fingerprint", "fp");
    var row = service.list(1, 1, defaults(), reader).at("/shipments/one");
    assertFalse(row.has("externalApproval"));
    assertTrue(row.at("/externalDifference/present").asBoolean());
    approval.put("changeId", "current");
    difference.put("fingerprint", "new");
    assertFalse(service.list(1, 1, defaults(), reader).at("/shipments/one").has("externalApproval"));
    difference.remove("fingerprint");
    assertEquals("PENDING", service.list(1, 1, defaults(), reader).at("/shipments/one/externalApproval/status").asText());
  }

  @Test void paginationSortsBeforeSlicingClampsLargePagesAndKeepsDeletedRecordsHidden() {
    order("second", "已取消", "20").put("created", "2025-12-31");
    order("hidden", "草稿", "900").put("deletedAt", "2026-12-11").put("created", "2026-12-11");
    order("third", "已批准", "30").put("created", "2025-04-01");
    order("first", "草稿", "10").put("created", "2026-12-10");
    assertEquals(List.of("first", "second"), ids(service.list(1, 2, defaults(), reader)));
    var last = service.list(Integer.MAX_VALUE, 2, defaults(), reader);
    assertEquals(2, last.path("page").asInt()); assertEquals(List.of("third"), ids(last));
    assertEquals(List.of("third", "second"), ids(service.list(1, 2, filters("", "销售订单", "", "", "", "", "", "asc"), reader)));
    assertEquals(3, last.path("summary").path("orderCount").asInt());
  }

  @Test void filteredOrdersAndCsvUseCreationTimeEvenWhenUpdatesAndImportOrderDiffer() {
    order("old", "已批准", "10").put("created", "2025-04-06").put("updated", "2026-12-14").put("orderNumber", "2025-04-00000401");
    order("skip", "已批准", "10").put("created", "2026-12-14").put("owner", "其他人");
    order("today", "已批准", "10").put("created", "2026-12-11 09:30:02").put("orderNumber", "N2612110002");
    order("spring", "已批准", "10").put("created", "2026-03-09T12:20:00").put("orderNumber", "N2603090003");
    order("early", "已批准", "10").put("created", "2026-12-11T01:30:01Z").put("orderNumber", "N2612110001");
    order("outside", "已批准", "10").put("created", "2026-12-12").put("updated", "2026-12-15");
    var before = state.deepCopy();
    for (String direction : List.of("desc", "asc")) {
      var query = filters("客户", "销售订单", "客户甲", "已批准", "张三", "2026-12-11", "2026-12-14", direction);
      var expected = List.of("today", "early", "spring", "old");
      if (direction.equals("asc")) expected = expected.reversed();
      assertEquals(expected.subList(0, 2), ids(service.list(1, 2, query, reader)));
      assertEquals(expected.subList(2, 4), ids(service.list(2, 2, query, reader)));
      var numbers = List.of("N2612110002", "N2612110001", "N2603090003", "2025-04-00000401");
      assertEquals(direction.equals("asc") ? numbers.reversed() : numbers, service.export(query, reader).lines()
          .skip(1).map(line -> line.substring(1, line.indexOf('"', 1))).toList());
    }
    assertEquals(before, state);
  }

  @Test void dateOnlyAndOffsetTimesUseBeijingWithNumericSequenceTiesAndUnknownTimesLast() {
    order("missing", "草稿", "10");
    order("a", "草稿", "10").put("created", "2026-12-11").put("orderNumber", "N2612119999");
    order("b", "草稿", "10").put("created", "2026-12-10T16:00:00Z").put("orderNumber", "N26121110000");
    order("invalid", "草稿", "10").put("created", "2026-02-30");
    order("c", "草稿", "10").put("created", "2026-12-11 00:00:00.010+0800");
    order("d", "草稿", "10").put("created", "2026-12-11T00:59:59+09:00");
    var newest = List.of("c", "b", "a", "d");
    for (String direction : List.of("desc", "", "true", "asc", "false")) {
      var query = filters("", "销售订单", "", "", "", "", "", direction);
      var rows = ids(service.list(1, 20, query, reader));
      assertEquals(Set.of("asc", "false").contains(direction) ? newest.reversed() : newest, rows.subList(0, 4));
      assertEquals(Set.of("invalid", "missing"), Set.copyOf(rows.subList(4, 6)));
    }
  }

  @Test void listPreservesLegacyWorkflowCompletionAndBaselineWithoutRawHistory() {
    var source = order("completed", "已批准", "100").put("paid", "100").put("created", "2026-12-09").putObject("legacySource")
        .put("system", "legacy-feishu-crm").put("workflowCompleted", true)
        .put("originalAppApprovalStatus", "已批准").put("originalCollectionStatus", "已回款")
        .put("paidBaseline", "100.00").put("cutoffDate", "2026-12-09").put("reportingExcluded", false)
        .put("raw", "large original source".repeat(5000));
    source.putObject("fields").put("original", "large original field".repeat(5000));
    source.putArray("history").add("large original history".repeat(5000));
    source.putArray("issues").add("private original issue");
    order("unfinished", "草稿", "10").put("created", "2026-12-08").putObject("legacySource").put("system", "legacy-feishu-crm").put("workflowCompleted", false);
    order("textual", "草稿", "10").put("created", "2026-12-07").putObject("legacySource").put("system", "legacy-feishu-crm").put("workflowCompleted", "true");
    order("numeric", "草稿", "10").put("created", "2026-12-06").putObject("legacySource").put("system", "legacy-feishu-crm").put("workflowCompleted", 1);
    order("unknown", "草稿", "10").put("created", "2026-12-05").putObject("legacySource").put("system", "legacy-feishu-crm");
    var before = state.deepCopy();

    JsonNode rows = service.list(1, 20, defaults(), reader).path("rows");
    JsonNode completed = rows.get(0), displayedSource = completed.path("legacySource");
    assertTrue(displayedSource.path("workflowCompleted").isBoolean());
    assertTrue(LegacyHistoryPolicy.completed(completed));
    assertEquals("已批准", displayedSource.path("originalAppApprovalStatus").asText());
    assertEquals("已回款", displayedSource.path("originalCollectionStatus").asText());
    assertEquals("100.00", displayedSource.path("paidBaseline").asText());
    assertEquals("2026-12-09", displayedSource.path("cutoffDate").asText());
    assertFalse(displayedSource.path("reportingExcluded").asBoolean());
    assertEquals(1, displayedSource.path("issues").size());
    assertTrue(displayedSource.path("issues").get(0).isNull());
    for (String field : List.of("raw", "fields", "history")) assertFalse(displayedSource.has(field));
    assertTrue(displayedSource.toString().length() < 300);
    for (int index = 1; index < rows.size(); index++) assertFalse(LegacyHistoryPolicy.completed(rows.get(index)));
    assertFalse(rows.get(1).path("legacySource").path("workflowCompleted").asBoolean());
    assertTrue(rows.get(2).path("legacySource").path("workflowCompleted").isTextual());
    assertTrue(rows.get(3).path("legacySource").path("workflowCompleted").isNumber());
    assertFalse(rows.get(4).path("legacySource").has("workflowCompleted"));
    assertEquals(before, state);
  }

  @Test void fullJsonSearchIncludesNestedItemAndHistoryFieldsAndUsesBrowserNumberFormatting() {
    var order = order("nested", "草稿", "50");
    order.putArray("items").addObject().put("sku", "AbC-001").putObject("metadata").put("name", "嵌套商品");
    order.putObject("legacySource").put("originalId", "旧编号-123");
    order.put("floating", 1.0).put("negativeZero", -0.0).put("small", 1e-7).put("big", 1e21);
    for (String query : List.of(" abC-001 ", "METADATA", "嵌套商品", "旧编号-123", "\"floating\":1,", "\"negativezero\":0,", "1e-7", "1e+21"))
      assertEquals(List.of("nested"), ids(service.list(1, 20, filters(query, "all", "", "", "", "", "", "asc"), reader)), query);
    assertTrue(ids(service.list(1, 20, filters("\"floating\":1.0", "all", "", "", "", "", "", "asc"), reader)).isEmpty());
    assertFalse(service.list(1, 20, defaults(), reader).path("rows").get(0).has("items"));
  }

  @Test void cachedStateAndSearchUseCurrentRevisionAndDoNotCachePermissionsOrShipments() {
    var first = order("one", "草稿", "10").put("accessShopId","1").put("note","original-search");
    order("two","草稿","20").put("accessShopId","2").put("note","other-search");
    var firstActor = new Actor("reader","销售",Set.of("business.read"),false,
        new com.emie.crm.security.ShopScope("sandbox",Set.of("1")));
    var secondActor = new Actor("other","销售",Set.of("business.read"),false,
        new com.emie.crm.security.ShopScope("sandbox",Set.of("2")));
    when(business.state(anyLong())).thenAnswer(call -> call.<Long>getArgument(0) == state.path("revision").asLong()
        ? mapper.createObjectNode().put("unchanged",true).put("revision",state.path("revision").asLong()) : state.deepCopy());
    var original = filters("original-search","all","","","","","","asc");
    assertEquals(List.of("one"),ids(service.list(1,15,original,firstActor)));
    assertTrue(ids(service.list(1,15,original,secondActor)).isEmpty());
    var shipment = mapper.createObjectNode().put("orderId","one").put("status","ACCEPTED");
    shipment.putObject("effectiveOrder").put("total","15");
    shipments.add(shipment);
    assertEquals("15",service.list(1,15,original,firstActor).at("/shipments/one/effectiveOrder/total").asText());
    verify(business,times(1)).state();
    first.put("note","updated-search");
    state.put("revision",92);
    assertTrue(ids(service.list(1,15,original,firstActor)).isEmpty());
    assertEquals(List.of("one"),ids(service.list(1,15,filters("updated-search","all","","","","","","asc"),firstActor)));
    assertEquals(92,service.list(1,15,defaults(),firstActor).path("revision").asLong());
  }

  @Test void historicalRejectionIsSearchableBySourceAndSupersededNumbers() {
    var rejected = order("history-order-a", "已驳回", "60").put("orderNumber", "N2612090015")
        .put("created", "2026-12-09T22:31:00.123+08:00");
    rejected.putArray("previousOrderNumbers").add("2026-12-00014880").add("N2612100002");
    rejected.putObject("legacySource").put("system", "legacy-feishu-crm").put("reportingExcluded", true)
        .put("workflowCompleted", true).put("originalAppApprovalStatus", "已驳回").put("originalCollectionStatus", "待回款");
    for (var number : List.of("2026-12-00014880", "N2612100002", "N2612090015")) {
      var page = service.list(1, 20, filters(number, "all", "", "已驳回", "", "", "", "asc"), reader);
      assertEquals(List.of("history-order-a"), ids(page));
      var row = page.path("rows").get(0);
      assertEquals("N2612090015", row.path("orderNumber").asText());
      assertEquals("已驳回", row.path("legacySource").path("originalAppApprovalStatus").asText());
      assertTrue(row.path("legacySource").path("reportingExcluded").asBoolean());
    }
  }

  @Test void fieldFiltersIntersectKeywordTypeAndInclusiveBeijingDates() {
    order("midnight", "审批中", "10").put("note", "Target");
    order("before", "审批中", "20").put("note", "Target").put("updated", "2026-12-10T15:59:59Z");
    order("next", "审批中", "30").put("note", "Target").put("updated", "2026-12-12 00:00:00");
    order("overseas", "审批中", "40").put("type", "海外提货单").put("note", "Target");
    var matching = filters("target", "销售订单", "客户甲", "审批中", "张三", "2026-12-11", "2026-12-11", "asc");
    assertEquals(List.of("midnight"), ids(service.list(1, 20, matching, reader)));
    assertEquals(List.of("before"), ids(service.list(1, 20, filters("", "销售订单", "", "", "", "", "2026-12-10", "asc"), reader)));
    assertTrue(ids(service.list(1, 20, filters("target", "销售订单", "客户甲", "草稿", "张三", "", "", "asc"), reader)).isEmpty());
    assertTrue(ids(service.list(1, 20, filters("", "all", "", "", "", "2026-12-12", "2026-12-11", "asc"), reader)).isEmpty());
  }

  @Test void taxVisibilityPrecedesSearchPaginationSummaryOptionsAndExport() {
    order("tax-only", "审批中", "500").put("taxDeclaration", true)
        .put("customer", "退税单客户").put("owner", "退税单签单人");
    order("ordinary", "草稿", "100").put("taxDeclaration", false);
    var admin = new Actor("admin", "管理员", Set.of("business.read", "system.manage"));
    var byTaxId = filters("tax-only", "all", "", "", "", "", "", "asc");

    var full = service.list(1, 1, defaults(), overseas);
    assertEquals(List.of("tax-only"), ids(full));
    assertEquals(2, full.path("total").asInt());
    assertEquals(1, full.at("/summary/pendingCount").asInt());
    assertTrue(full.at("/options/owners").toString().contains("退税单签单人"));
    assertTrue(service.export(byTaxId, overseas).contains("tax-only"));

    for (var actor : List.of(reader, admin)) {
      var page = service.list(2, 1, defaults(), actor);
      assertEquals(List.of("ordinary"), ids(page));
      assertEquals(1, page.path("page").asInt());
      assertEquals(1, page.path("total").asInt());
      assertEquals(1, page.at("/summary/orderCount").asInt());
      assertEquals(0, page.at("/summary/pendingCount").asInt());
      assertFalse(page.path("options").toString().contains("退税单"));
      assertTrue(ids(service.list(1, 20, byTaxId, actor)).isEmpty());
      var csv = service.export(defaults(), actor);
      assertTrue(csv.contains("ordinary"));
      assertFalse(csv.contains("tax-only"));
      assertEquals(1, service.export(byTaxId, actor).lines().count());
    }
    assertEquals(List.of("tax-only"), ids(service.list(1, 1, defaults(), overseas)));
  }

  @Test void summaryFollowsTypeAndEffectiveTotalsButNotSearchAndExcludesNonReceivableOrders() {
    order("included", "审批中", "10.0049");
    order("cancel", "已取消", "1000");
    order("tax", "已批准", "2000").put("taxDeclaration", true);
    order("excluded", "草稿", "3000").putObject("legacySource").put("system", "legacy-feishu-crm").put("reportingExcluded", true);
    order("historic", "草稿", "10.005").putObject("legacySource").put("system", "legacy-feishu-crm");
    order("deleted", "草稿", "4000").put("deletedAt", "2026-12-11");
    order("overseas", "审批中", "50").put("type", "海外提货单");
    var shipment = mapper.createObjectNode().put("orderId", "included"); shipment.putObject("effectiveOrder").put("total", "20.005"); shipments.add(shipment);
    JsonNode result = service.list(1, 20, filters("does not match", "销售订单", "", "", "", "", "", "asc"), overseas);
    assertEquals(0, result.path("total").asInt()); assertEquals(5, result.at("/summary/orderCount").asInt());
    assertEquals(1, result.at("/summary/pendingCount").asInt()); assertEquals("30.02", result.at("/summary/total").asText());
    assertEquals("80.02", service.list(1, 20, filters("", "all", "", "", "", "", "", "asc"), overseas).at("/summary/total").asText());
  }

  @Test void emptyStateAndInvalidAmountsHaveExplicitSummarySemantics() {
    assertEquals("0.00", service.list(5, 20, defaults(), reader).at("/summary/total").asText());
    order("invalid", "草稿", "unparseable");
    assertTrue(service.list(1, 20, defaults(), reader).at("/summary/total").isNull());
  }

  @Test void filterOptionsRemainFullDatasetChoicesWhenThePageDoesNotMatch() {
    order("one", "草稿", "10");
    order("hidden", "已取消", "20").put("customer", "隐藏订单客户").put("owner", "隐藏负责人").put("deletedAt", "deleted");
    var result = service.list(1, 1, filters("not found", "销售订单", "", "", "", "", "", "asc"), reader);
    assertEquals(0, result.path("total").asInt());
    assertTrue(result.at("/options/customers").toString().contains("隐藏订单客户"));
    assertTrue(result.at("/options/owners").toString().contains("客户负责人"));
    assertTrue(result.at("/options/owners").toString().contains("隐藏负责人"));
    assertTrue(result.at("/options/statuses").toString().contains("已取消"));
  }

  @Test void ordinaryReadersCannotEnumerateTheAccountDirectoryThroughFilterOptions() {
    when(db.rows(contains("FROM users"), any(Object[].class))).thenReturn(List.of(Map.of("displayName", "其他启用账号")));
    when(db.rows(contains("SELECT display_name FROM user_profiles"), any(Object[].class)))
        .thenReturn(List.of(Map.of("display_name", "当前账号显示名")));
    var ordinary = service.list(1, 20, defaults(), reader).path("options").path("owners").toString();
    assertTrue(ordinary.contains("当前账号显示名")); assertFalse(ordinary.contains("其他启用账号"));
    verify(db, never()).rows(contains("FROM users"), any(Object[].class));
    var admin = new Actor("admin", "管理员", Set.of("business.read", "system.manage"));
    assertTrue(service.list(1, 20, defaults(), admin).at("/options/owners").toString().contains("其他启用账号"));
  }

  @Test void csvExportsAllFilteredRowsWithDisplayNumbersExecutionAmountsAndSpreadsheetTextEscaping() {
    var first = order("internal", "草稿", "10").put("orderNumber", "OLD-001").put("owner", "  =formula")
        .put("customer", "\uFEFF@formula").put("note", "quote \" and\nnew line"); first.put("paid", -3);
    order("second", "草稿", "20").put("owner", "-text");
    order("third", "草稿", "30").put("owner", "+text").put("note", "ordinary");
    var shipment = mapper.createObjectNode().put("orderId", "internal"); shipment.putObject("effectiveOrder").put("total", 25).put("paid", -2); shipments.add(shipment);
    assertEquals(1, service.list(1, 1, defaults(), reader).path("rows").size());
    String csv = service.export(defaults(), reader);
    assertTrue(csv.startsWith("\uFEFF\"id\",\"owner\""));
    assertTrue(csv.contains("\"OLD-001\",\"'  =formula\""));
    assertTrue(csv.contains("\"'\uFEFF@formula\",\"25\",\"-2\""));
    assertTrue(csv.contains("\"quote \"\" and\nnew line\""));
    assertTrue(csv.contains("\"second\",\"'-text\"")); assertTrue(csv.contains("\"third\",\"'+text\""));
    String filtered = service.export(filters("ordinary", "销售订单", "", "", "", "", "", "desc"), reader);
    assertTrue(filtered.contains("third")); assertFalse(filtered.contains("second"));
    first.put("note", "\u00a0=formula");
    assertTrue(service.export(defaults(), reader).contains("\"'\u00a0=formula\""));
    first.put("note", "\u3000-formula");
    assertTrue(service.export(defaults(), reader).contains("\"'\u3000-formula\""));
    verify(db, never()).state(any(JsonNode.class));
  }

  @Test void permissionAndParameterFailuresDoNotReadAnyBusinessSnapshot() {
    assertThrows(ApiException.class, () -> service.list(1, 20, defaults(), new Actor("none", "无权限", Set.of())));
    assertThrows(ApiException.class, () -> service.export(defaults(), new Actor("none", "无权限", Set.of())));
    for (int[] invalid : List.of(new int[]{0,20}, new int[]{1,0}, new int[]{1,101}))
      assertThrows(ApiException.class, () -> service.list(invalid[0], invalid[1], defaults(), reader));
    assertThrows(ApiException.class, () -> service.list(1, 20, filters("", "unknown", "", "", "", "", "", "asc"), reader));
    assertThrows(ApiException.class, () -> service.list(1, 20, filters("", "all", "", "", "", "2026-02-30", "", "asc"), reader));
    assertThrows(ApiException.class, () -> service.list(1, 20, filters("", "all", "", "", "", "", "", "random"), reader));
    verifyNoInteractions(business, jushuitan);
  }
}
