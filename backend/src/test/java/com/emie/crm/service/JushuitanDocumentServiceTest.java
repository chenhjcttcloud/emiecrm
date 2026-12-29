package com.emie.crm.service;

import static com.emie.crm.service.JushuitanDocumentService.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class JushuitanDocumentServiceTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final CrmRepository db = mock(CrmRepository.class);
  private final JushuitanClient client = mock(JushuitanClient.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final JushuitanDocumentService service = new JushuitanDocumentService(db, client, transactions, "production");
  private final Actor actor = new Actor("sales", "销售", Set.of("business.read", "business.write"));

  private JsonNode json(String raw) throws Exception {
    return mapper.readTree(raw);
  }

  private SettlementBuyer buyer() throws Exception {
    return service.settlementBuyer(json("""
        [{"id":"c1","name":"客户甲"}]
        """), "c1");
  }

  private void orderExists() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单"}]}
        """);
    when(db.state(false)).thenReturn(state);
    when(db.state(true)).thenReturn(state);
  }

  @Test void taxOrderCannotBeManuallyLinkedToDomesticSalesOrPurchaseDocuments() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单","status":"草稿","taxDeclaration":true}]}
        """);
    when(db.state(anyBoolean())).thenReturn(state);
    assertEquals(404, assertThrows(ApiException.class, () -> service.get("crm-1", actor)).status());
    assertEquals(404, assertThrows(ApiException.class, () -> service.linkSale("crm-1", mapper.createObjectNode(), actor)).status());
    var overseas = new Actor(actor.name(), actor.role(), actor.permissions(), true);
    assertTrue(assertThrows(ApiException.class, () -> service.linkSale("crm-1", mapper.createObjectNode(), overseas))
        .getMessage().contains("国内不能"));
    assertTrue(assertThrows(ApiException.class, () -> service.linkPurchase("crm-1", mapper.createObjectNode(), overseas))
        .getMessage().contains("国内不能"));
    verifyNoInteractions(client);
  }

  @Test void completedHistoryCannotLinkOrUnlinkSalesOrPurchaseDocuments() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单","status":"已批准",
          "legacySource":{"system":"legacy-feishu-crm","workflowCompleted":true}}]}
        """);
    when(db.state(anyBoolean())).thenReturn(state);
    for (boolean remove : List.of(false, true)) {
      var body = mapper.createObjectNode().put("remove", remove).put("shopId", "7").put("oId", "12").put("poId", "31");
      assertTrue(assertThrows(ApiException.class, () -> service.linkSale("crm-1", body, actor))
          .getMessage().contains("流程已完成"));
      assertTrue(assertThrows(ApiException.class, () -> service.linkPurchase("crm-1", body, actor))
          .getMessage().contains("流程已完成"));
    }
    verifyNoInteractions(client, transactions);
    verify(db, never()).jdbc();
    verify(db, never()).audit(anyString(), anyString(), any());
  }

  @Test void queriesKnownSplitOrdersAndKeepsIndividualPermissionFailures() throws Exception {
    orderExists();
    String shipment = """
        {"environment":"production","oId":9007199254740993,"soId":"online-1","request":{"shop_id":7},
         "lastExternalObservation":{"orders":[
           {"shop_id":7,"so_id":"online-1","o_id":9007199254740994},
           {"shop_id":7,"so_id":"other","o_id":9},
           {"shop_id":8,"so_id":"online-1","o_id":10}]}}
        """;
    when(db.rows("SELECT payload FROM jst_shipments WHERE order_id=?", "crm-1"))
        .thenReturn(List.of(Map.of("payload", shipment)));
    when(db.parse(shipment)).thenReturn(json(shipment));
    when(db.rows(PURCHASES_BY_ORDER, "production", "crm-1")).thenReturn(List.of(Map.of("po_id", "31")));

    var allowedOutbound = json("""
        {"code":0,"data":{"datas":[
          {"shop_id":7,"o_id":9007199254740994,"io_id":15,"status":"Confirmed","io_date":"2026-11-01",
           "warehouse":"A仓","receiver_name":"Do not return","items":[{"sku_id":"A","name":"商品","qty":2}]},
          {"shop_id":8,"o_id":9007199254740993,"io_id":16},
          {"shop_id":7,"o_id":9,"io_id":17}]}}
        """);
    when(client.query(eq(OUTBOUND), anyMap())).thenReturn(allowedOutbound);
    when(client.query(eq(RETURNS), anyMap())).thenReturn(json("""
        {"code":190,"msg":"sensitive vendor message"}
        """));
    when(client.query(eq(PURCHASE), anyMap())).thenReturn(json("""
        {"code":0,"data":{"datas":[{"po_id":31,"seller":"供应商","source_o_id":7,"items":[{"sku_id":"A","qty":8}]},
                                 {"po_id":32,"seller":"other"}]}}
        """));
    when(client.query(eq(PURCHASE_IN), anyMap())).thenReturn(json("""
        {"code":190,"msg":"sensitive vendor message"}
        """));

    var result = service.get("crm-1", actor);
    assertEquals("9007199254740993", result.salesOrder().id());
    assertEquals("shipment", result.salesOrder().source());
    assertEquals(List.of("15"), result.outbound().rows().stream().map(Document::id).toList());
    assertEquals("商品", result.outbound().rows().getFirst().items().getFirst().name());
    assertTrue(result.returns().error().contains("未开通"));
    assertEquals(List.of("31"), result.purchases().stream().map(Purchase::id).toList());
    assertEquals("7", result.purchases().getFirst().sourceOrderId());
    assertTrue(result.purchases().getFirst().receipts().error().contains("未开通"));
    assertFalse(mapper.writeValueAsString(result).contains("sensitive"));
    assertFalse(mapper.writeValueAsString(result).contains("Do not return"));
    verify(client).query(RETURNS, Map.of("shop_id", "7", "o_ids", List.of("9007199254740993", "9007199254740994"),
        "page_index", 1, "page_size", 50));
  }

  @Test void settlementPickerUsesShipmentDatesAndExcludesUnavailableOrders() throws Exception {
    var current = json("""
        {"code":0,"data":{"orders":[
          {"shop_id":7,"o_id":11,"so_id":"a","shop_buyer_id":"客户甲","send_date":"2026-10-01 00:00:00","status":"Sent","pay_amount":20,
           "logistics_company":"原销售单物流","l_id":"SALE-11"},
          {"shop_id":7,"o_id":12,"so_id":"b","shop_buyer_id":"客户甲","send_date":"2026-10-02","status":"Sent"},
          {"shop_id":8,"o_id":13,"so_id":"c","shop_buyer_id":"客户甲","send_date":"2026-10-02","status":"Sent"},
          {"shop_id":7,"o_id":14,"so_id":"d","shop_buyer_id":"客户甲","send_date":"2026-09-30","status":"Sent"},
          {"shop_id":7,"o_id":15,"so_id":"e","shop_buyer_id":"客户甲","send_date":"2026-10-01","status":"Cancelled"},
          {"shop_id":7,"o_id":17,"so_id":"g","shop_buyer_id":"客户甲分店","send_date":"2026-10-01","status":"Sent"},
          {"shop_id":7,"o_id":18,"so_id":"h","receiver_name":"客户甲","send_date":"2026-10-01","status":"Sent"}]}}
        """);
    var archived = json("""
        {"code":0,"data":{"orders":[
          {"shop_id":7,"o_id":16,"so_id":"f","shop_buyer_id":"客户甲","send_date":"2026-10-08 23:59:59","status":"Sent","pay_amount":30},
          {"shop_id":7,"o_id":19,"so_id":"i","shop_buyer_id":"客户乙","send_date":"2026-10-08","status":"Sent"},
          {"shop_id":7,"o_id":20,"so_id":"j","shop_buyer_id":"客户甲","send_date":"2026-10-09","status":"Sent"}]}}
        """);
    var empty = json("{\"code\":0,\"data\":{\"orders\":[]}}");
    when(client.query(eq(SALES), anyMap())).thenReturn(current, current, empty, archived);
    when(db.rows(contains("FROM jst_document_sales"), eq("production"), eq(""), eq("12"), eq("7"), eq("b")))
        .thenReturn(List.of(Map.of("order_id", "existing")));

    var sales = service.settlementCandidates(json("7"), LocalDate.parse("2026-10-01"), LocalDate.parse("2026-10-08"), buyer());

    assertEquals(List.of("16", "11"), sales.stream().map(Sale::id).toList());
    assertFalse(mapper.writeValueAsString(sales).contains("客户甲"));
    assertEquals("原销售单物流",sales.get(1).logisticsCompany());assertEquals("SALE-11",sales.get(1).trackingNumber());
    verify(client,never()).query(eq(OUTBOUND),anyMap());
    verify(client).query(SALES, Map.of("shop_id", 7L, "date_type", 3, "status", "Sent",
        "modified_begin", "2026-10-08 00:00:00", "modified_end", "2026-10-08 23:59:59",
        "archive", true, "page_index", 1, "page_size", 50));
  }

  @Test void settlementRequiresAnExistingUnambiguousCustomerBeforeQueryingTheErp() throws Exception {
    var settlements = new JushuitanSettlementService(db, service, transactions, mock(FeishuSalesApprovalService.class));
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.customers()).thenReturn(json("""
        [{"id":"a","name":"同名"},{"id":"b","name":"同名"}]
        """));
    var request = (ObjectNode) json("""
        {"shopId":7,"cycle":"day","periodStart":"2026-10-01","periodEnd":"2026-10-01","customer":"同名"}
        """);
    assertThrows(ApiException.class, () -> settlements.candidates(request, actor));
    for (String id : List.of("", "missing", "a"))
      assertThrows(ApiException.class, () -> settlements.candidates(request.put("customerId", id), actor));
    verifyNoInteractions(client);
  }

  @Test void settlementUsesTheNarrowedShipmentRangeAndStoredCustomerEvenWhenErpReturnsMoreRows() throws Exception {
    var settlements = new JushuitanSettlementService(db, service, transactions, mock(FeishuSalesApprovalService.class));
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.customers()).thenReturn(json("""
        [{"id":"a","name":"公司（甲）"},{"id":"b","name":"公司（乙）"}]
        """));
    var request = json("""
        {"shopId":"7","customerId":"a","customer":"公司（乙）","cycle":"month",
         "periodStart":"2026-10-01","periodEnd":"2026-10-31","searchStart":"2026-10-14","searchEnd":"2026-10-15"}
        """);
    when(client.query(eq(SALES), anyMap())).thenReturn(json("""
        {"code":0,"data":{"orders":[
          {"shop_id":7,"o_id":11,"so_id":"a","shop_buyer_id":"公司（甲）","send_date":"2026-10-13","status":"Sent"},
          {"shop_id":7,"o_id":12,"so_id":"b","shop_buyer_id":"公司（乙）","send_date":"2026-10-14","status":"Sent"},
          {"shop_id":7,"o_id":13,"so_id":"c","shop_buyer_id":"公司（甲）","send_date":"2026-10-15","status":"Sent"},
          {"shop_id":7,"o_id":14,"so_id":"d","shop_buyer_id":"公司（甲）","send_date":"2026-10-16","status":"Sent"}]}}
        """));
    assertEquals(List.of("13"), settlements.candidates(request, actor).stream().map(Sale::id).toList());
    verify(client, times(2)).query(eq(SALES), argThat(filters ->
        "2026-10-14 00:00:00".equals(((Map<?, ?>) filters).get("modified_begin"))
        && "2026-10-15 23:59:59".equals(((Map<?, ?>) filters).get("modified_end"))));
  }

  @Test void buyerLinksAreAuthoritativeAndScopedByTypeAndEnvironment() throws Exception {
    var customers = json("""
        [{"id":"a","name":"同名","externalLinks":[
           {"system":"jushuitan","environment":"production","type":"buyer","id":"00123"},
           {"system":"jushuitan","environment":"production","type":"buyer","id":"456"}]},
         {"id":"b","name":"同名"},
         {"id":"c","name":"客户丙","externalLinks":[
           {"system":"jushuitan","environment":"sandbox","type":"buyer","id":"789"},
           {"system":"jushuitan","environment":"production","type":"offline","id":"789"}]}]
        """);
    var linked = service.settlementBuyer(customers, "a");
    assertTrue(linked.matches(json("{\"buyer_id\":\"00123\",\"shop_buyer_id\":\"旧名称\"}")));
    assertTrue(linked.matches(json("{\"buyer_id\":456}")));
    assertFalse(linked.matches(json("{\"buyer_id\":123,\"shop_buyer_id\":\"同名\"}")));
    assertFalse(linked.matches(json("{\"shop_buyer_id\":\"同名\"}")));
    var unlinked = service.settlementBuyer(customers, "c");
    assertTrue(unlinked.matches(json("{\"buyer_id\":789,\"shop_buyer_id\":\"客户丙\"}")));
    assertFalse(unlinked.matches(json("{\"buyer_id\":789,\"shop_buyer_id\":\"客户乙\"}")));
    assertFalse(unlinked.matches(json("{\"buyer_id\":456,\"shop_buyer_id\":\"客户丙\"}")));
  }

  @Test void exactSaleVerificationRejectsMismatchedShopWithoutWriting() throws Exception {
    orderExists();
    when(client.query(eq(SALES), anyMap())).thenReturn(json("""
        {"code":0,"data":{"orders":[{"shop_id":8,"o_id":12,"so_id":"x"}]}}
        """));
    var body = json("""
        {"shopId":"7","oId":"12"}
        """);

    assertThrows(ApiException.class, () -> service.linkSale("crm-1", body, actor));

    verify(client).query(SALES, Map.of("shop_id", 7L, "o_ids", List.of(12L), "page_index", 1, "page_size", 50));
    verify(client).query(SALES, Map.of("shop_id", 7L, "o_ids", List.of(12L), "archive", true, "page_index", 1, "page_size", 50));
    verify(db, never()).jdbc();
  }

  @Test void settlementLogisticsSurviveVerificationMetadataAndLegacySnapshotsRemainReadable() throws Exception {
    when(client.query(eq(SALES),anyMap())).thenReturn(json("""
      {"code":0,"data":{"orders":[{"shop_id":7,"o_id":12,"so_id":"online-12","status":"Sent",
       "send_date":"2026-10-01 10:00:00","pay_amount":20,"logistics_company":"原始承运商","l_id":"000012345ABC",
       "items":[{"sku_id":"SKU-12","name":"已发货商品","qty":1}]}]}}
      """));
    var sale=service.verifySales(json("[{\"shopId\":7,\"oId\":12}]")).getFirst();
    assertEquals("原始承运商",sale.logisticsCompany());assertEquals("000012345ABC",sale.trackingNumber());
    var metadata=mapper.valueToTree(saleMetadata(sale));
    var restored=withMetadata(new Sale(sale.id(),sale.shopId(),sale.soId(),"manual"),metadata);
    assertEquals(sale,restored);assertEquals("000012345ABC",metadata.path("trackingNumber").asText());
    var old=withMetadata(new Sale("12","7","online-12","manual"),json("{\"status\":\"Sent\",\"items\":[]}"));
    assertNull(old.logisticsCompany());assertNull(old.trackingNumber());
    assertFalse(saleMetadata(old).containsKey("logisticsCompany"));assertFalse(saleMetadata(old).containsKey("trackingNumber"));
    assertThrows(ApiException.class,()->withMetadata(new Sale("12","7","online-12","manual"),json("{\"trackingNumber\":123}")));
    verify(client,never()).query(eq(OUTBOUND),anyMap());
  }

  @Test void linkedSettlementShowsEachRealOutboundPackageWithoutCombiningOrInventingTrackingNumbers() throws Exception {
    orderExists();
    when(db.rows(SALES_BY_ORDER,"production","crm-1")).thenReturn(List.of(
        Map.of("shop_id","7","o_id","12","so_id","online-12"),Map.of("shop_id","7","o_id","13","so_id","online-13")));
    when(client.query(eq(OUTBOUND),anyMap())).thenReturn(json("""
      {"code":0,"data":{"datas":[
       {"shop_id":7,"o_id":12,"io_id":101,"status":"Confirmed","io_date":"2026-10-01 10:00:00","wms_co_id":4,
        "logistics_company":"包裹甲物流","l_id":"PKG-A","items":[{"sku_id":"A","qty":1}]},
       {"shop_id":7,"o_id":12,"io_id":102,"status":"Confirmed","io_date":"2026-10-01 11:00:00","wms_co_id":4,
        "logistics_company":"包裹乙物流","l_id":"PKG-B","items":[{"sku_id":"B","qty":1}]},
       {"shop_id":7,"o_id":13,"io_id":103,"status":"Confirmed","io_date":"2026-10-01 12:00:00","warehouse":"原发货仓",
        "logistics_company":"包裹丙物流","l_id":"PKG-C","items":[{"sku_id":"C","qty":2}]},
       {"shop_id":8,"o_id":12,"io_id":104,"logistics_company":"不得混入","l_id":"OTHER-SHOP"}]}}
      """));
    when(client.query(eq(RETURNS),anyMap())).thenReturn(json("{\"code\":0,\"data\":{\"datas\":[]}}"));
    var result=service.get("crm-1",actor);
    assertEquals(List.of("101","102","103"),result.outbound().rows().stream().map(Document::id).toList());
    assertEquals(List.of("PKG-A","PKG-B","PKG-C"),result.outbound().rows().stream().map(Document::trackingNumber).toList());
    assertEquals(List.of("12","12","13"),result.outbound().rows().stream().map(Document::saleId).toList());
    assertEquals("包裹乙物流",result.outbound().rows().get(1).company());assertEquals("原发货仓",result.outbound().rows().get(2).warehouse());
    assertEquals("4",result.outbound().rows().get(0).warehouse());assertNull(result.salesOrder().trackingNumber());
    verify(client,never()).upload(any());verify(db,never()).jdbc();
  }

  @Test void exactPurchaseVerificationRejectsMismatchedNumberWithoutWriting() throws Exception {
    orderExists();
    when(client.query(eq(PURCHASE), anyMap())).thenReturn(json("""
        {"code":0,"data":{"datas":[{"po_id":32}]}}
        """));
    var body = json("""
        {"poId":"31"}
        """);

    assertThrows(ApiException.class, () -> service.linkPurchase("crm-1", body, actor));

    verify(client).query(PURCHASE, Map.of("po_ids", List.of("31"), "page_index", 1, "page_size", 50));
    verify(db, never()).jdbc();
  }

  @Test void settlementVerificationBatchesByShopAndChecksShipmentPeriod() throws Exception {
    var current = Map.of("shop_id", 7L, "o_ids", List.of(12L, 13L), "page_index", 1, "page_size", 50);
    var archive = Map.of("shop_id", 7L, "o_ids", List.of(13L), "archive", true, "page_index", 1, "page_size", 50);
    when(client.query(SALES, current)).thenReturn(json("""
        {"code":0,"data":{"orders":[
          {"shop_id":7,"o_id":12,"so_id":"online-12","status":"Sent","send_date":"2026-10-31 18:30:00","pay_amount":"12.30",
           "wms_co_id":4,"receiver_name":"Do not return","items":[{"sku_id":"A","name":"子单商品","qty":1}]},
          {"shop_id":8,"o_id":13,"so_id":"other","status":"Sent","send_date":"2026-10-01"}
        ]}}
        """));
    when(client.query(SALES, archive)).thenReturn(json("""
        {"code":0,"data":{"orders":[{"shop_id":7,"o_id":13,"so_id":"online-13","status":"Sent",
                                    "send_date":"2026-10-01T09:00:00","pay_amount":20.01}]}}
        """));

    var sales = service.verifySales(json("""
        [{"shopId":"7","oId":"12"},{"shopId":"7","oId":"13"}]
        """));

    assertEquals(List.of("12", "13"), sales.stream().map(Sale::id).toList());
    assertEquals("2026-10-31", sales.getFirst().shippedOn());
    assertEquals("4", sales.getFirst().warehouseId());
    assertEquals("A", sales.getFirst().items().getFirst().sku());
    assertEquals(new BigDecimal("32.31"), totalAmount(sales));
    assertFalse(mapper.writeValueAsString(sales).contains("Do not return"));
    requireSettlementPeriod(sales, json("""
        {"periodStart":"2026-10-01","periodEnd":"2026-10-31"}
        """));
    assertThrows(ApiException.class, () -> requireSettlementPeriod(sales, json("""
        {"periodStart":"2026-11-01","periodEnd":"2026-11-30"}
        """)));
  }

  @Test void paidSettlementRelinkRejectsStaleClientsAndRequiresFinanceForAmountNeutralChanges() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单","source":"jushuitan-settlement","paid":"20.00",
                    "settlement":{"periodStart":"2026-10-01","periodEnd":"2026-10-31"}}]}
        """);
    when(db.state(false)).thenReturn(state);
    when(db.state(true)).thenReturn(state);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    var persisted = """
        {"shippedOn":"2026-10-01","status":"Sent","amount":"20.00","items":[]}
        """;
    when(db.parse(persisted)).thenReturn(json(persisted));
    when(db.rows(SALES_BY_ORDER, "production", "crm-1")).thenReturn(List.of(
        Map.of("shop_id", "7", "o_id", "12", "so_id", "online-12", "sale_metadata", persisted)));
    var orders = json("""
        {"code":0,"data":{"orders":[{"shop_id":7,"o_id":13,"so_id":"online-13","status":"Sent",
                                    "send_date":"2026-10-04","pay_amount":20.00}]}}
        """);
    when(client.query(eq(SALES), anyMap())).thenReturn(orders);
    var stale = json("""
        {"previousSales":[],"sales":[{"shopId":"7","oId":"13"}],"customerConfirmed":true}
        """);
    var replace = json("""
        {"previousSales":[{"shopId":"7","oId":"12"}],"sales":[{"shopId":"7","oId":"13"}],"customerConfirmed":true}
        """);
    assertEquals(409, assertThrows(ApiException.class, () -> service.replaceSettlementSales("crm-1", stale, actor)).status());
    assertEquals(403, assertThrows(ApiException.class, () -> service.replaceSettlementSales("crm-1", replace, actor)).status());
    verify(db, never()).jdbc();

    var finance = new Actor("finance", "财务", Set.of("business.read", "business.write", "payment.write"));
    var changedAmount = orders.deepCopy();
    ((ObjectNode) changedAmount.path("data").path("orders").get(0)).put("pay_amount", "20.01");
    when(client.query(eq(SALES), anyMap())).thenReturn(changedAmount);
    assertThrows(ApiException.class, () -> service.replaceSettlementSales("crm-1", replace, finance));
    verify(db, never()).jdbc();

    when(client.query(eq(SALES), anyMap())).thenReturn(orders);
    var jdbc = mock(JdbcTemplate.class);
    when(db.jdbc()).thenReturn(jdbc);
    when(db.tree(any())).thenAnswer(invocation -> mapper.valueToTree(invocation.getArgument(0)));
    when(db.encode(any())).thenAnswer(invocation -> mapper.writeValueAsString(invocation.getArgument(0)));
    when(db.object()).thenAnswer(invocation -> mapper.createObjectNode());
    service.replaceSettlementSales("crm-1", replace, finance);
    verify(jdbc).update("DELETE FROM jst_document_sales WHERE environment=? AND order_id=? AND o_id=?",
        "production", "crm-1", "12");
    verify(db).audit(eq("finance"), eq("更新聚水潭销售子单关联"),
        argThat(detail -> detail.path("before").get(0).path("id").asText().equals("12")
            && detail.path("after").get(0).path("id").asText().equals("13")));
  }

  @Test void pendingSettlementRelinkCannotSilentlyChangeTheFinancialBaseline() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单","source":"jushuitan-settlement",
                    "status":"审批中","total":"20.00","paid":"0.00",
                    "settlement":{"periodStart":"2026-10-01","periodEnd":"2026-10-31","erpAmount":20.00}}]}
        """);
    when(db.state(false)).thenReturn(state);
    when(db.state(true)).thenReturn(state);
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    String persisted = """
        {"shippedOn":"2026-10-01","status":"Sent","amount":"20.00","items":[]}
        """;
    when(db.parse(persisted)).thenReturn(json(persisted));
    when(db.rows(SALES_BY_ORDER, "production", "crm-1")).thenReturn(List.of(
        Map.of("shop_id", "7", "o_id", "12", "so_id", "online-12", "sale_metadata", persisted)));
    when(client.query(eq(SALES), anyMap())).thenReturn(json("""
        {"code":0,"data":{"orders":[{"shop_id":7,"o_id":13,"so_id":"online-13","status":"Sent",
                                    "send_date":"2026-10-04","pay_amount":21.00}]}}
        """));
    when(db.jdbc()).thenReturn(mock(JdbcTemplate.class));
    when(db.tree(any())).thenAnswer(invocation -> mapper.valueToTree(invocation.getArgument(0)));
    when(db.encode(any())).thenAnswer(invocation -> mapper.writeValueAsString(invocation.getArgument(0)));
    when(db.object()).thenAnswer(invocation -> mapper.createObjectNode());
    var replacement = json("""
        {"previousSales":[{"shopId":"7","oId":"12"}],"sales":[{"shopId":"7","oId":"13"}],"customerConfirmed":true}
        """);

    var error = assertThrows(ApiException.class, () -> service.replaceSettlementSales("crm-1", replacement, actor));

    assertTrue(error.getMessage().contains("合计一致"));
    verify(db, never()).jdbc();
    verify(db, never()).state(any(JsonNode.class));
    verify(db, never()).audit(anyString(), anyString(), any(JsonNode.class));
    assertEquals("20.00", state.path("orders").get(0).path("total").asText());
  }

  @Test void settlementBackupCannotRemoveAnExistingChild() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单","source":"jushuitan-settlement",
                    "settlement":{"periodStart":"2026-10-01","periodEnd":"2026-10-31"}}]}
        """);
    var orders = Map.of("crm-1", state.path("orders").get(0));
    var links = json("""
        {"sales":[{"environment":"production","orderId":"crm-1","shopId":"7","oId":"12","soId":"A",
                   "metadata":{"shippedOn":"2026-10-01","status":"Sent","amount":"20.00"}}],"purchases":[]}
        """);
    String persisted = "{\"shippedOn\":\"2026-10-01\",\"status\":\"Sent\",\"amount\":\"20.00\"}";
    when(db.parse(persisted)).thenReturn(json(persisted));
    when(db.rows(contains("sale_metadata AS metadata"))).thenReturn(List.of(
        Map.of("environment", "production", "orderId", "crm-1", "shopId", "7", "oId", "12", "soId", "A", "metadata", persisted),
        Map.of("environment", "production", "orderId", "crm-1", "shopId", "7", "oId", "13", "soId", "B", "metadata", persisted)));
    when(db.encode(any())).thenAnswer(invocation -> mapper.writeValueAsString(invocation.getArgument(0)));

    assertThrows(ApiException.class, () -> JushuitanDocumentBackup.restoreLinks(db, links, orders, List.of(), state));
    verify(db, never()).jdbc();
  }

  @Test void removingPurchaseWorksWithoutContactingGateway() throws Exception {
    orderExists();
    var jdbc = mock(JdbcTemplate.class);
    when(db.jdbc()).thenReturn(jdbc);
    when(db.object()).thenAnswer(invocation -> mapper.createObjectNode());
    when(db.rows(PURCHASES_BY_ORDER, "production", "crm-1")).thenReturn(List.of(Map.of("po_id", "31")));
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

    service.linkPurchase("crm-1", json("""
        {"poId":"31","remove":true}
        """), actor);

    verify(jdbc).update("DELETE FROM jst_document_purchases WHERE environment=? AND order_id=? AND po_id=?",
        "production", "crm-1", "31");
    verify(db).audit(eq("sales"), eq("解除聚水潭采购单关联"), any(JsonNode.class));
    verifyNoInteractions(client);
  }

  @Test void canceledOrDeletedOrdersRemainReadableButCannotChangeDocumentLinks() throws Exception {
    for (boolean deleted : List.of(false, true)) {
      var state = (ObjectNode) json("""
          {"orders":[{"id":"crm-1","type":"销售订单","status":"已取消"}]}
          """);
      if (deleted) ((ObjectNode) state.path("orders").get(0)).put("deletedAt", "2026-11-23T00:00:00Z");
      when(db.state(false)).thenReturn(state);
      when(db.state(true)).thenReturn(state);
      assertThrows(ApiException.class, () -> service.linkSale("crm-1", json("{\"remove\":true}"), actor));
      assertThrows(ApiException.class, () -> service.linkPurchase("crm-1", json("{\"poId\":\"31\",\"remove\":true}"), actor));
      assertNotNull(service.get("crm-1", actor));
    }
    verifyNoInteractions(client);
    verify(db, never()).jdbc();
  }

  @Test void documentLinkMutationsRecheckCancellationAfterTakingTheStateLock() throws Exception {
    orderExists();
    when(db.state(true)).thenReturn(json("""
        {"orders":[{"id":"crm-1","type":"销售订单","status":"已取消"}]}
        """));
    when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    assertThrows(ApiException.class, () -> service.linkSale("crm-1", json("{\"remove\":true}"), actor));
    assertThrows(ApiException.class, () -> service.linkPurchase("crm-1", json("{\"poId\":\"31\",\"remove\":true}"), actor));
    verifyNoInteractions(client);
    verify(db, never()).jdbc();
  }
  @Test void offlineShopIdentifierDoesNotWeakenDocumentOrWarehouseIdentifiers() throws Exception {
    for (String valid : List.of("0", "\"0\"", "7", "\"9223372036854775807\""))
      assertFalse(shopIdentifier(json(valid)).isEmpty(), valid);
    for (String invalid : List.of("null", "false", "{}", "[]", "-1", "0.0", "\"00\"", "\"abc\"", "9223372036854775808"))
      assertEquals("", shopIdentifier(json(invalid)), invalid);
    assertEquals("", identifier(json("0")));
    assertEquals("", identifier(json("\"0\"")));
    assertEquals("7", identifier(json("7")));
    var identity = new Sale("12", "0", "offline-12", "manual");
    assertThrows(ApiException.class, () -> withMetadata(identity, json("{\"warehouseId\":0}")));
  }

  @Test void offlineCandidatesSendTheExplicitFilterAndNeverAdmitOtherOrMissingShops() throws Exception {
    when(client.query(eq(SALES), anyMap())).thenReturn(json("""
        {"code":0,"data":{"orders":[
          {"shop_id":0,"o_id":11,"so_id":"offline-11","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-11-01","pay_amount":"10.00"},
          {"shop_id":7,"o_id":12,"so_id":"other-shop","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-11-01"},
          {"o_id":13,"so_id":"missing-shop","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-11-01"},
          {"shop_id":false,"o_id":14,"so_id":"invalid-shop","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-11-01"},
          {"shop_id":0.0,"o_id":15,"so_id":"fractional-shop","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-11-01"},
          {"shop_id":0,"o_id":0,"so_id":"invalid-order","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-11-01"},
          {"shop_id":0,"o_id":16,"so_id":"wrong-date","shop_buyer_id":"客户甲","status":"Sent","send_date":"2026-10-31"},
          {"shop_id":0,"o_id":17,"so_id":"canceled","shop_buyer_id":"客户甲","status":"Cancelled","send_date":"2026-11-01"}
        ]}}
        """));
    var result = service.settlementCandidates(json("\"0\""), LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-01"), buyer());
    assertEquals(List.of("11"), result.stream().map(Sale::id).toList());
    assertEquals("0", result.getFirst().shopId());
    verify(client, times(2)).query(eq(SALES), argThat(request -> {
      var values = (Map<?, ?>) request;
      return Long.valueOf(0).equals(values.get("shop_id")) && Boolean.TRUE.equals(values.get("is_offline_shop"));
    }));
    verify(db, never()).jdbc();
  }

  @Test void offlineVerificationUsesExactShopAndOrderAndKeepsOnlineRequestsUnchanged() throws Exception {
    when(client.query(eq(SALES), anyMap())).thenReturn(json("""
        {"code":0,"data":{"orders":[
          {"shop_id":0,"o_id":12,"so_id":"offline-12","status":"Sent","send_date":"2026-11-01","pay_amount":"10.00"},
          {"shop_id":7,"o_id":12,"so_id":"wrong-shop-same-order","status":"Sent","send_date":"2026-11-01"},
          {"o_id":12,"so_id":"missing-shop-same-order","status":"Sent","send_date":"2026-11-01"},
          {"shop_id":0,"o_id":99,"so_id":"unrequested-order","status":"Sent","send_date":"2026-11-01"},
          {"shop_id":7,"o_id":13,"so_id":"online-13","status":"Sent","send_date":"2026-11-01","pay_amount":"20.00"}
        ]}}
        """));
    var result = service.verifySales(json("""
        [{"shopId":0,"oId":"12"},{"shopId":"7","oId":"13"}]
        """));
    assertEquals(List.of("0", "7"), result.stream().map(Sale::shopId).toList());
    assertEquals(List.of("12", "13"), result.stream().map(Sale::id).toList());
    assertEquals(new BigDecimal("30.00"), totalAmount(result));
    verify(client).query(SALES, Map.of("shop_id", 0L, "is_offline_shop", true, "o_ids", List.of(12L), "page_index", 1, "page_size", 50));
    verify(client).query(SALES, Map.of("shop_id", 7L, "o_ids", List.of(13L), "page_index", 1, "page_size", 50));
    verify(db, never()).jdbc();
  }

  @Test void offlineShopDoesNotAllowZeroDocumentIdsOrInvalidShopCoercion() throws Exception {
    for (String invalid : List.of("-1", "null", "false", "0.0", "\"missing\""))
      assertThrows(ApiException.class, () -> service.settlementCandidates(json(invalid), LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-01"), buyer()));
    assertThrows(ApiException.class, () -> service.verifySales(json("[{\"shopId\":0,\"oId\":0}]")));
    verifyNoInteractions(client);
    verify(db, never()).jdbc();
  }

  @Test void exactOfflineLinkUsesTheSameSafeSalesFilter() throws Exception {
    orderExists();
    when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    var jdbc = mock(JdbcTemplate.class);
    when(db.jdbc()).thenReturn(jdbc);
    when(db.object()).thenAnswer(call -> mapper.createObjectNode());
    when(db.tree(any())).thenAnswer(call -> mapper.valueToTree(call.getArgument(0)));
    when(client.query(eq(SALES), anyMap())).thenReturn(json("""
        {"code":0,"data":{"orders":[{"shop_id":0,"o_id":12,"so_id":"offline-12"},
                                     {"shop_id":7,"o_id":12,"so_id":"other-shop"}]}}
        """));
    service.linkSale("crm-1", json("{\"shopId\":0,\"oId\":12}"), actor);
    verify(client).query(SALES, Map.of("shop_id", 0L, "is_offline_shop", true, "o_ids", List.of(12L), "page_index", 1, "page_size", 50));
    verify(jdbc).update("INSERT INTO jst_document_sales(environment,order_id,shop_id,o_id,so_id) VALUES(?,?,?,?,?)",
        "production", "crm-1", "0", "12", "offline-12");
  }

  @Test void offlineDocumentQueriesRetainExactShopAndInternalOrderScope() throws Exception {
    orderExists();
    when(db.rows(SALES_BY_ORDER, "production", "crm-1")).thenReturn(List.of(Map.of("shop_id", "0", "o_id", "12", "so_id", "offline-12")));
    var reply = json("""
        {"code":0,"data":{"datas":[{"shop_id":0,"o_id":12,"io_id":101},
          {"shop_id":7,"o_id":12,"io_id":102},{"o_id":12,"io_id":103},{"shop_id":0,"o_id":13,"io_id":104}]}}
        """ );
    when(client.query(eq(OUTBOUND), anyMap())).thenReturn(reply);
    when(client.query(eq(RETURNS), anyMap())).thenReturn(reply);
    var result = service.get("crm-1", new Actor("viewer", "查看", Set.of("business.read")));
    assertEquals(List.of("101"), result.outbound().rows().stream().map(Document::id).toList());
    assertEquals(List.of("101"), result.returns().rows().stream().map(Document::id).toList());
    verify(client).query(OUTBOUND, Map.of("shop_id", 0L, "is_offline_shop", true, "o_ids", List.of(12L), "archive", false, "page_index", 1, "page_size", 50));
    verify(client).query(RETURNS, Map.of("shop_id", "0", "o_ids", List.of("12"), "page_index", 1, "page_size", 50));
  }

  @Test void offlineBackupRoundTripPreservesSettlementSnapshotAndRejectsChanges() throws Exception {
    var state = json("""
        {"orders":[{"id":"crm-1","type":"销售订单","source":"jushuitan-settlement",
          "settlement":{"periodStart":"2026-11-01","periodEnd":"2026-11-30"}}]}
        """);
    String metadata = "{\"shippedOn\":\"2026-11-01\",\"status\":\"Sent\",\"amount\":\"10.00\",\"items\":[]}";
    when(db.parse(metadata)).thenReturn(json(metadata));
    when(db.encode(any())).thenAnswer(call -> mapper.writeValueAsString(call.getArgument(0)));
    when(db.rows(contains("sale_metadata AS metadata"))).thenReturn(List.of(Map.of(
        "environment", "production", "orderId", "crm-1", "shopId", "0", "oId", "12", "soId", "offline-12", "metadata", metadata)));
    var links = mapper.valueToTree(JushuitanDocumentBackup.exportLinks(db));
    var jdbc = mock(JdbcTemplate.class);
    when(db.jdbc()).thenReturn(jdbc);
    JushuitanDocumentBackup.restoreLinks(db, links, Map.of("crm-1", state.path("orders").get(0)), List.of(), state);
    verify(jdbc).batchUpdate(eq("INSERT INTO jst_document_sales(environment,order_id,shop_id,o_id,so_id,sale_metadata) VALUES(?,?,?,?,?,?)"),
        org.mockito.ArgumentMatchers.<List<Object[]>>argThat(rows -> rows.size() == 1 && "0".equals(rows.getFirst()[2]) && "12".equals(rows.getFirst()[3])));
    reset(jdbc);
    ((ObjectNode) links.path("sales").get(0)).put("shopId", "7");
    assertThrows(ApiException.class, () -> JushuitanDocumentBackup.restoreLinks(db, links,
        Map.of("crm-1", state.path("orders").get(0)), List.of(), state));
    verifyNoInteractions(jdbc);
  }

  @Test void offlineBackupCannotReuseAShipmentOnlineNumberOrZeroOrderNumber() throws Exception {
    orderExists();
    var orders = Map.of("crm-1", db.state(false).path("orders").get(0));
    var state = db.state(false);
    var links = json("""
        {"sales":[{"environment":"production","orderId":"crm-1","shopId":0,"oId":12,"soId":"offline-A"}],"purchases":[]}
        """);
    var shipment = json("""
        {"environment":"production","orderId":"other-order","request":{"shop_id":0},"oId":99,"soId":"offline-A"}
        """);
    assertThrows(ApiException.class, () -> JushuitanDocumentBackup.restoreLinks(db, links, orders, List.of(shipment), state));
    ((ObjectNode) links.path("sales").get(0)).put("oId", 0);
    assertThrows(ApiException.class, () -> JushuitanDocumentBackup.restoreLinks(db, links, orders, List.of(), state));
    verify(db, never()).jdbc();
  }

}
