package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Set;

/** Rebuild a proposed sales contract from the current version and the live product catalogue. */
final class ApprovedOrderEdit {
  private static final BigDecimal MAX = new BigDecimal("999999999999.99");
  private static final BigDecimal MAX_QTY = new BigDecimal("1000000000");

  private ApprovedOrderEdit() {}

  static ObjectNode propose(ObjectMapper mapper, JsonNode before, JsonNode products, JsonNode input, String environment) {
    require(JushuitanCreditPushPolicy.ordinary(before) && !LegacyHistoryPolicy.imported(before)
        && "已批准".equals(before.path("status").asText()), "仅已批准的普通国内销售订单可申请修改商品和金额");
    require(Set.of("sandbox", "production").contains(environment), "请核对聚水潭商品环境");
    var lines = input.path("items");
    require(lines.isArray() && !lines.isEmpty(), "请至少选择一项商品");
    require(input.has("freight"), "请填写运费，无运费时填 0");
    var freight = BusinessService.freight(input);
    var discount = before.has("freeAmount") ? number(before.path("freeAmount"), 2, "订单优惠") : BigDecimal.ZERO;
    var paid = number(before.path("paid"), 2, "实际已收金额");
    var catalog = new HashMap<String, JsonNode>();
    var skuCounts = new HashMap<String, Integer>();
    for (var product : products) {
      if (!"jushuitan".equals(product.path("source").asText())
          || !environment.equals(product.path("jstEnvironment").asText())) continue;
      catalog.put(product.path("id").asText(), product);
      skuCounts.merge(product.path("jstSku").asText("").strip(), 1, Integer::sum);
    }
    var items = mapper.createArrayNode();
    var old = before.path("items");
    boolean changed = old.size() != lines.size() || freight.compareTo(BusinessService.freight(before)) != 0;
    BigDecimal subtotal = BigDecimal.ZERO;
    for (var line : lines) {
      require(line.isObject() && line.size() == 3 && line.path("product").isTextual()
          && line.has("qty") && line.has("price"), "商品明细只能填写商品、数量和单价");
      String id = line.path("product").asText();
      var product = catalog.get(id);
      require(!id.isBlank() && product != null && product.path("enabled").booleanValue(),
          "请从当前聚水潭环境选择已同步且启用的商品");
      String sku = product.path("jstSku").asText("");
      require(!sku.isBlank() && sku.length() <= 40 && sku.equals(sku.strip()) && skuCounts.get(sku) == 1,
          "商品 SKU 缺失、无效或重复，请核对聚水潭商品资料");
      var qty = number(line.path("qty"), 0, "商品数量");
      require(qty.signum() > 0 && qty.compareTo(MAX_QTY) <= 0, "商品数量须为正整数且不超过十亿");
      var price = number(line.path("price"), 6, "商品单价");
      var previous = old.path(items.size());
      changed |= !id.equals(previous.path("product").asText())
          || qty.compareTo(number(previous.path("qty"), 6, "原商品数量")) != 0
          || price.compareTo(number(previous.path("price"), 6, "原商品单价")) != 0;
      items.addObject().put("product", id).put("qty", qty.intValueExact()).put("price", price);
      subtotal = subtotal.add(qty.multiply(price));
    }
    require(changed, "商品、数量、单价和运费均未变化，无需重新审批");
    var total = subtotal.setScale(2, RoundingMode.HALF_UP).add(freight).subtract(discount);
    require(total.signum() > 0 && total.compareTo(MAX) <= 0, "修改后订单金额须大于零且不超过999999999999.99");
    require(total.compareTo(paid) >= 0, "修改后应付金额低于实际已收金额，请先核对退款");
    ObjectNode candidate = before.deepCopy();
    candidate.set("items", items);
    return candidate.put("freight", freight).put("total", total);
  }

  private static BigDecimal number(JsonNode value, int scale, String label) {
    String text = value.asText();
    require(text.length() <= 40 && (value.isNumber() || value.isTextual() && text.matches("[0-9]+(?:\\.[0-9]+)?")),
        label + "格式无效");
    try {
      var number = new BigDecimal(text).stripTrailingZeros();
      require(number.signum() >= 0 && number.compareTo(MAX) <= 0 && number.scale() <= scale,
          label + "超出有效范围，最多允许 " + scale + " 位小数");
      return number.scale() < 0 ? number.setScale(0) : number;
    } catch (NumberFormatException invalid) {
      throw new ApiException(label + "格式无效");
    }
  }
}
