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
    when(jushuitan.list()).thenAnswer(call -> List.copyOf(shipments));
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
    verify(db, never()).state(any(JsonNode.class)); verify(jushuitan).list(); verifyNoMoreInteractions(jushuitan);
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
