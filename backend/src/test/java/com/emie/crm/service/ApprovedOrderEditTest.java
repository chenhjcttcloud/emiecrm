package com.emie.crm.service;

import static com.emie.crm.service.FeishuApprovalFixtures.MAPPER;
import static org.junit.jupiter.api.Assertions.*;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ApprovedOrderEditTest {
  private ObjectNode order;
  private ArrayNode products;
  private ObjectNode input;

  @BeforeEach void setup() throws Exception {
    order = FeishuApprovalFixtures.order().put("status", "已批准");
    order.set("approvalDraft", FeishuDomesticApprovalTemplateTest.details());
    products = FeishuApprovalFixtures.state().withArray("products");
    var first = ((ObjectNode) products.get(0)).put("jstEnvironment", "sandbox");
    products.add(first.deepCopy().put("id", "p2").put("name", "新商品").put("jstSku", "NEW-SKU"));
    input = (ObjectNode) MAPPER.readTree("""
        {"freight":"2.50","items":[{"product":"p2","qty":"2","price":"10.123456"},
          {"product":"p1","qty":1,"price":3.009},{"product":"p1","qty":"1","price":"0.004"}]}
        """);
  }

  private ObjectNode propose() {
    return ApprovedOrderEdit.propose(MAPPER, order, products, input, "sandbox");
  }

  @Test void pricingIsDerivedFromTheLinesAndOriginalDiscountWithOneRoundingStep() {
    order.put("freeAmount", 1).put("total", 23).put("paid", 5);
    var frozen = order.deepCopy();
    input.put("total", 5).put("freeAmount", 9).put("paid", 0).put("owner", "其他人").put("status", "草稿");
    var result = propose();
    assertEquals(frozen, order);
    assertEquals(3, result.path("items").size());
    assertEquals("p2", result.at("/items/0/product").asText());
    assertEquals("p1", result.at("/items/2/product").asText());
    assertEquals(0, new BigDecimal("24.76").compareTo(result.path("total").decimalValue()));
    for (String key : List.of("freeAmount", "paid", "owner", "status", "approvalDraft", "note", "approvalRequestId"))
      assertEquals(order.path(key), result.path(key));
  }

  @Test void numericFormattingIsNotAnEditButChangingOnlyFreightIs() {
    input.putArray("items").addObject().put("product", "p1").put("qty", "2.00").put("price", "12.00000");
    input.put("freight", 0);
    assertThrows(ApiException.class, this::propose);
    input.put("freight", 1);
    assertEquals(25, propose().path("total").asInt());
    input.remove("freight");
    assertThrows(ApiException.class, this::propose);
  }

  @ParameterizedTest @ValueSource(strings = {"0", "-1", "1.5", "1000000001", "x", "1e9"})
  void rejectsInvalidQuantity(String value) {
    ((ObjectNode) input.at("/items/0")).put("qty", value);
    assertThrows(ApiException.class, this::propose);
  }

  @ParameterizedTest @ValueSource(strings = {"-1", "0.0000001", "1000000000000", "NaN", ""})
  void rejectsInvalidPrice(String value) {
    ((ObjectNode) input.at("/items/0")).put("price", value);
    assertThrows(ApiException.class, this::propose);
  }

  @Test void rejectsBadMoneyInjectedFieldsAndEmptyLines() {
    input.put("freight", "2.001");
    assertThrows(ApiException.class, this::propose);
    input.put("freight", 0);
    order.put("paid", 24);
    assertThrows(ApiException.class, this::propose);
    order.put("paid", 0);
    input.putArray("items").addObject().put("product", "p2").put("qty", 1).put("price", 0);
    assertThrows(ApiException.class, this::propose);
    ((ObjectNode) input.at("/items/0")).put("price", 1).put("sku", "伪造");
    assertThrows(ApiException.class, this::propose);
    input.putArray("items");
    assertThrows(ApiException.class, this::propose);
  }

  @Test void enforcesCurrentEnabledSkuAndApprovedSalesScope() {
    var product = (ObjectNode) products.get(1);
    product.put("enabled", false);
    assertThrows(ApiException.class, this::propose);
    product.put("enabled", true).put("jstEnvironment", "production");
    assertThrows(ApiException.class, this::propose);
    product.put("jstEnvironment", "sandbox").put("jstSku", "FIXTURE-SKU");
    assertThrows(ApiException.class, this::propose);
    product.put("jstSku", "NEW-SKU");
    order.put("taxDeclaration", true);
    assertThrows(ApiException.class, this::propose);
    order.remove("taxDeclaration");
    order.put("status", "审批中");
    assertThrows(ApiException.class, this::propose);
    order.put("status", "已批准").put("type", "预收款订单");
    assertThrows(ApiException.class, this::propose);
    order.put("type", "销售订单").putObject("legacySource").put("system", LegacyHistoryPolicy.SYSTEM);
    assertThrows(ApiException.class, this::propose);
  }

  @Test void domesticTemplateShowsTheNewLinesBothTotalsAndFullBeforeAfterComparison() throws Exception {
    order.put("freeAmount", 1).put("total", 23).put("paid", 5);
    var candidate = propose();
    var frozen = candidate.deepCopy();
    var definition = FeishuDomesticApprovalTemplateTest.definition("sales");
    var form = FeishuSalesApprovalForm.buildOrderEdit(MAPPER, definition, order, candidate, products, "客户换货", "", true);
    assertEquals(frozen, candidate);
    for (String id : List.of("fixture-field-7", "fixture-field-8"))
      assertEquals(0, new BigDecimal("24.76").compareTo(value(form, id).decimalValue()));
    assertEquals(3, value(form, "fixture-field-10").size());
    var note = value(form, "fixture-field-9").asText();
    for (String expected : List.of("客户换货", "原订单审批", "聚水潭订单核对一致", "原应付 23", "应付 24.76",
        "实际已收 5", "FIXTURE-SKU", "NEW-SKU", "单价 12", "单价 10.123456", "运费 2.50", "订单优惠不变 1"))
      assertTrue(note.contains(expected), expected);
  }

  @Test void requiresAVerifiableNoteAndExplainsWhenNoErpOrderIsBound() throws Exception {
    var definition = FeishuApprovalFixtures.definition();
    var form = FeishuSalesApprovalForm.buildOrderEdit(MAPPER, definition, order, propose(), products, "调整数量", "", false);
    assertTrue(value(form, "note").asText().contains("不会自动发货"));
    definition.withArray("form").remove(4);
    definition.withArray("form").addObject().put("id", "orderId").put("name", "订单编号").put("type", "input");
    assertThrows(ApiException.class, () -> FeishuSalesApprovalForm.buildOrderEdit(MAPPER, definition, order, propose(),
        products, "调整数量", "", false));
  }

  private static JsonNode value(JsonNode form, String id) {
    for (var field : form) if (field.path("id").asText().equals(id)) return field.path("value");
    return fail("Missing widget " + id);
  }
}
