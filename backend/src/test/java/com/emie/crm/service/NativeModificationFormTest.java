package com.emie.crm.service;

import static org.junit.jupiter.api.Assertions.*;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NativeModificationFormTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private ObjectNode order;
  private ArrayNode products, original, changed;

  /** Add the labels and ext.currency returned by Feishu to the actual submission payload. */
  static ArrayNode form(JsonNode order, JsonNode products) throws Exception {
    JsonNode definition;
    try (var stream = NativeModificationFormTest.class.getResourceAsStream("/feishu/domestic-sales-definition.json")) {
      definition = MAPPER.readTree(stream);
    }
    ObjectNode input = order.path("approvalDraft").deepCopy();
    var discounts = input.putArray("discounts");
    for (var item : order.path("items"))
      discounts.add(item.has("approvalDiscount") ? item.path("approvalDiscount") : MAPPER.getNodeFactory().numberNode(0));
    var form = FeishuSalesApprovalForm.build(MAPPER, definition, order, products, input);
    for (int i = 0; i < form.size(); i++) {
      var field = (ObjectNode) form.get(i);
      var widget = definition.path("form").get(i);
      field.set("name", widget.path("name"));
      if (field.has("currency")) field.putObject("ext").set("currency", field.remove("currency"));
      if ("radioV2".equals(field.path("type").asText())) {
        field.putObject("option").put("key", field.path("value").asText()).put("text", "销售订单");
        field.put("value", "销售订单");
      }
      if ("fieldList".equals(field.path("type").asText()))
        for (var row : field.path("value"))
          for (int j = 0; j < row.size(); j++)
            ((ObjectNode) row.get(j)).set("name", widget.path("children").get(j).path("name"));
    }
    return form;
  }

  @BeforeEach void setup() throws Exception {
    order = FeishuApprovalFixtures.order().put("status", "已批准");
    order.putObject("approvalDraft").put("creditFulfillment", true).put("shopId", "1").put("shopName", "测试店")
        .put("recipientName", "原收件人").put("recipientPhone", "13800000000").put("recipientProvince", "北京市")
        .put("recipientCity", "北京市").put("recipientDistrict", "朝阳区").put("recipientAddress", "测试路1号");
    products = FeishuApprovalFixtures.state().withArray("products");
    ((ObjectNode) products.get(0)).put("jstEnvironment", "sandbox");
    original = form(order, products);
    changed = original.deepCopy();
  }

  private ObjectNode field(int i) { return (ObjectNode) changed.get(i); }
  private ArrayNode rows() { return (ArrayNode) field(9).path("value"); }
  private ObjectNode cell(int i) { return (ObjectNode) rows().get(0).get(i); }
  private void total(String total) { field(6).put("value", total); field(7).put("value", total); }
  private ObjectNode parse(JsonNode candidate) {
    return NativeModificationForm.parse(MAPPER, original, changed, order, products, "sandbox", candidate);
  }
  private ObjectNode candidate() { return order.deepCopy().put("freight", 0).put("freeAmount", 0); }

  @Test void duplicateJsonKeysAndTrailingTokensCannotDisguiseASecondValue() {
    var originalText = MAPPER.valueToTree(original.toString());
    var json = changed.toString();
    for (String text : List.of(json + " []", json.replaceFirst("\"value\":", "\"value\":false,\"value\":"),
        json.replace("12,", "12.00000000000000000001,"))) {
      assertNotEquals(json, text);
      assertThrows(ApiException.class, () -> NativeModificationForm.parse(MAPPER, originalText,
          MAPPER.valueToTree(text), order, products, "sandbox", null));
    }
  }

  @Test void contactIdentityMustRemainStableAndDiscountCannotChangeInAnAddressOnlyEdit() {
    for (var form : List.of(original, changed)) {
      var owner = (ObjectNode) form.get(1);
      owner.put("type", "contact").putArray("value").addObject().put("open_id", "ou_sales");
    }
    field(3).put("value", "新收件人");
    assertEquals("新收件人", parse(null).at("/approvalDraft/recipientName").asText());
    cell(4).put("value", 1);
    assertThrows(ApiException.class, () -> parse(null));
    cell(4).put("value", 0);
    ((ObjectNode) field(1).at("/value/0")).put("open_id", "ou_other");
    assertThrows(ApiException.class, () -> parse(null));
  }

  @Test void recipientOnlyChangePreservesOriginalShippingWithOrWithoutAnExplicitWidget() throws Exception {
    order.put("total", 27.25).put("freight", 3.25);
    original = form(order, products); changed = original.deepCopy();
    field(3).put("value", "新收件人");
    assertEquals(new BigDecimal("3.25"), parse(null).path("freight").decimalValue());
    for (var form : List.of(original, changed))
      form.addObject().put("name", "运费").put("id", "freight").put("type", "number").put("value", 3.25);
    assertEquals(new BigDecimal("27.25"), parse(null).path("total").decimalValue());
    ((ObjectNode) original.get(10)).put("value", 0);
    assertThrows(ApiException.class, () -> parse(null));
  }

  @Test void optionalFreightFieldAndCurrencyMustMatchTheErpBreakdown() {
    for (var form : List.of(original, changed))
      form.addObject().put("name", "运费").put("id", "freight").put("type", "amount").put("currency", "CNY").put("value", 0);
    total("26");
    field(10).put("value", 2);
    var erp = candidate().put("freight", 2).put("total", 26);
    assertEquals(2, parse(erp).path("freight").asInt());
    erp.put("freight", 3).put("freeAmount", 1);
    assertThrows(ApiException.class, () -> parse(erp));
    field(10).put("currency", "USD");
    assertThrows(ApiException.class, () -> parse(null));
  }

  @Test void readsNativeJsonStringsAndPreservesOriginalOrderAndForm() throws Exception {
    var before = order.deepCopy();
    cell(2).put("value", "3"); cell(3).put("value", "12.345678");
    cell(4).put("value", "0.5"); cell(5).put("value", "37.04"); total("37.04");
    field(3).put("value", "新收件人"); field(4).put("value", "13900000000");
    field(5).put("value", "北京市朝阳区测试路2号");
    field(8).put("value", field(8).path("value").asText().replace("订单备注", "新备注\n第二行"));
    var submitted = changed.deepCopy();
    var execution = NativeModificationForm.parse(MAPPER, MAPPER.valueToTree(original.toString()),
        MAPPER.valueToTree(changed.toString()), order, products, "sandbox", null);
    assertEquals("新收件人", execution.at("/approvalDraft/recipientName").asText());
    assertEquals("13900000000", execution.at("/approvalDraft/recipientPhone").asText());
    assertEquals("测试路2号", execution.at("/approvalDraft/recipientAddress").asText());
    assertEquals("新备注\n第二行", execution.path("note").asText());
    assertEquals(new BigDecimal("37.04"), execution.path("total").decimalValue());
    assertEquals(new BigDecimal("12.345678"), execution.at("/items/0/price").decimalValue());
    assertEquals(new BigDecimal("0.5"), execution.at("/approvalDraft/discounts/0").decimalValue());
    assertEquals(0, execution.path("paid").asInt());
    assertEquals(before, order); assertEquals(submitted, changed); assertEquals(form(order, products), original);
  }

  @Test void doesNotInferFreightFromDifferenceOrConflateFreightWithPrice() {
    total("26");
    assertThrows(ApiException.class, () -> parse(null));
    var erp = candidate().put("total", 26).put("freight", 2).put("note", "【CRM沙箱测试，禁止实际发货】订单备注");
    var result = parse(erp);
    assertEquals(2, result.path("freight").asInt());
    assertEquals(12, result.at("/items/0/price").asInt());
    assertEquals("订单备注", result.path("note").asText());
    cell(3).put("value", 13); cell(5).put("value", 26);
    assertThrows(ApiException.class, () -> parse(erp));
    assertEquals(0, parse(null).path("freight").asInt());
    cell(5).put("value", 24);
    assertThrows(ApiException.class, () -> parse(erp));
  }

  @Test void acceptsOnlyAnExactErpMatchForRegionChangesMerchandiseAndDiscount() {
    var erp = candidate().put("total", 22).put("freeAmount", 2);
    erp.withObject("approvalDraft").put("recipientDistrict", "海淀区");
    field(5).put("value", "北京市海淀区测试路1号");
    assertThrows(ApiException.class, () -> parse(null));
    total("22");
    assertEquals("海淀区", parse(erp).at("/approvalDraft/recipientDistrict").asText());
    for (String key : List.of("recipientName", "recipientPhone", "recipientAddress", "recipientDistrict")) {
      var stale = erp.deepCopy();
      stale.withObject("approvalDraft").put(key, "不同");
      assertThrows(ApiException.class, () -> parse(stale));
    }
    assertThrows(ApiException.class, () -> parse(erp.deepCopy().put("note", "不同")));
    for (String key : List.of("product", "qty", "price")) {
      var stale = erp.deepCopy();
      ((ObjectNode) stale.at("/items/0")).put(key, "1");
      assertThrows(ApiException.class, () -> parse(stale));
    }
  }

  @Test void groupsOnlyForErpComparisonAndRoundsTheOrderOnce() {
    cell(2).put("value", 1); cell(3).put("value", "1.005"); cell(5).put("value", "1.01");
    rows().add(rows().get(0).deepCopy());
    total("2.01");
    var erp = candidate().put("total", new BigDecimal("2.01"));
    ((ObjectNode) erp.at("/items/0")).put("price", "1.005000");
    assertEquals(2, parse(erp).path("items").size());
    total("2.02");
    assertThrows(ApiException.class, () -> parse(null));
  }

  @Test void newSkuMustMatchOneEnabledProductInTheSameEnvironmentIncludingName() {
    var product = ((ObjectNode) products.get(0)).deepCopy().put("id", "p2").put("jstSku", "NEW").put("name", "新商品");
    products.add(product);
    cell(1).put("value", "NEW");
    assertThrows(ApiException.class, () -> parse(null));
    cell(0).put("value", "新商品");
    assertEquals("p2", parse(null).at("/items/0/product").asText());
    product.put("enabled", false);
    assertThrows(ApiException.class, () -> parse(null));
    product.put("enabled", true).put("jstEnvironment", "production");
    assertThrows(ApiException.class, () -> parse(null));
    product.put("jstEnvironment", "sandbox");
    products.add(product.deepCopy().put("id", "p3"));
    assertThrows(ApiException.class, () -> parse(null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"duplicate", "duplicateLine", "unknown", "missing", "id", "type", "owner", "customer",
      "currency", "conflict", "total", "prefix", "name", "model", "zero", "fractional", "precision", "negative",
      "discount", "masked", "oldTotal", "oldItems", "orderNumber", "structure"})
  void rejectsAmbiguityAndUnsupportedChanges(String error) {
    switch (error) {
      case "duplicate" -> changed.add(field(6).deepCopy().put("id", "new"));
      case "duplicateLine" -> ((ArrayNode) rows().get(0)).add(cell(1).deepCopy());
      case "unknown" -> changed.add(field(6).deepCopy().put("id", "new").put("name", "其他收费"));
      case "missing" -> ((ArrayNode) rows().get(0)).remove(4);
      case "id" -> cell(2).put("id", "new");
      case "type" -> field(0).put("value", "海外提货单");
      case "owner" -> field(1).put("value", "其他签单人");
      case "customer" -> field(2).put("value", "其他客户");
      case "currency" -> field(7).remove("ext");
      case "conflict" -> field(7).put("currency", "USD");
      case "total" -> field(6).put("value", 25);
      case "prefix" -> field(8).put("value", "CRM 订单：o1\n去掉了系统说明");
      case "name" -> cell(0).put("value", "另一商品");
      case "model" -> {
        var model = MAPPER.createObjectNode().put("id", "model").put("name", "规格型号").put("type", "input");
        ((ArrayNode) original.at("/9/value/0")).add(model.deepCopy().put("value", "黑色"));
        ((ArrayNode) rows().get(0)).add(model.put("value", "白色"));
      }
      case "zero" -> cell(2).put("value", 0);
      case "fractional" -> { cell(2).put("value", 1.5); cell(3).put("value", 16); }
      case "precision" -> cell(3).put("value", "12.0000001");
      case "negative" -> cell(3).put("value", -12);
      case "discount" -> cell(4).put("value", "无");
      case "masked" -> field(4).put("value", "138****0000");
      case "oldTotal" -> order.put("total", 30);
      case "oldItems" -> ((ObjectNode) order.at("/items/0")).put("product", "p2");
      case "orderNumber" -> order.put("id", "another-order");
      case "structure" -> field(9).put("value", "[]");
    }
    assertThrows(ApiException.class, () -> parse(null));
  }
}
