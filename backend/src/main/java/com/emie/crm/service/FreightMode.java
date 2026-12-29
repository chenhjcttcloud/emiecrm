package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

/** The CRM contract retains freight separately. Only the ERP representation changes. */
final class FreightMode {
  static final String FIELD = "freightMode";
  static final String SEPARATE = "SEPARATE";
  static final String PRODUCT = "PRODUCT";
  static final String ALLOCATED = "ALLOCATED";
  static final String SKU = "EMIE20190515001";

  private FreightMode() {}

  static String mode(JsonNode order) {
    var value = order.path(FIELD);
    if (value.isMissingNode()) return SEPARATE;
    require(value.isTextual() && Set.of(SEPARATE, PRODUCT, ALLOCATED).contains(value.asText()), "请选择有效的运费处理方式");
    return value.asText();
  }

  static String label(JsonNode order) {
    return switch (mode(order)) {
      case PRODUCT -> "运费链接商品";
      case ALLOCATED -> "分摊至商品单价";
      default -> "独立运费";
    };
  }

  static boolean same(JsonNode left, JsonNode right) {
    return mode(left).equals(mode(right));
  }

  static boolean needsProduct(JsonNode order) {
    return PRODUCT.equals(mode(order)) && BusinessService.freight(order).signum() > 0;
  }

  static boolean transformed(JsonNode order) {
    return !SEPARATE.equals(mode(order)) && BusinessService.freight(order).signum() > 0;
  }

  /** A changed ERP contract shows the freight amount explicitly whenever it can
   * still be identified from the original linked SKU. */
  static void observed(ObjectNode effective, JsonNode after, Iterable<JsonNode> products, String environment) {
    if (!transformed(effective)) return;
    boolean linked = needsProduct(effective);
    effective.remove(FIELD);
    var observedFreight = new BigDecimal(after.path("freight").asText()).setScale(2);
    effective.put("freight", observedFreight);
    if (!linked || observedFreight.signum() != 0) return;
    String productId = null;
    for (var product : products)
      if (SKU.equals(product.path("jstSku").asText()) && "jushuitan".equals(product.path("source").asText())
          && environment.equals(product.path("jstEnvironment").asText())) {
        if (productId != null) return;
        productId = product.path("id").asText();
      }
    if (productId == null) return;
    int index = -1;
    var lines = (ArrayNode) effective.path("items");
    for (int i = 0; i < lines.size(); i++) {
      if (!productId.equals(lines.get(i).path("product").asText())) continue;
      if (index != -1 || lines.get(i).path("qty").decimalValue().compareTo(BigDecimal.ONE) != 0) return;
      index = i;
    }
    if (index < 0 || lines.size() == 1) return;
    var price = lines.get(index).path("price").decimalValue();
    if (price.stripTrailingZeros().scale() > 2) return;
    lines.remove(index);
    effective.put(FIELD, PRODUCT).put("freight", price.setScale(2));
  }

  static void validate(JsonNode order, Iterable<JsonNode> products) {
    String selected = mode(order);
    require(SEPARATE.equals(selected) || JushuitanCreditPushPolicy.ordinary(order), "仅普通国内销售订单可选择运费处理方式");
    if (!needsProduct(order)) return;
    for (var product : products) {
      if (!SKU.equals(product.path("jstSku").asText())) continue;
      for (var line : order.path("items"))
        require(!product.path("id").asText().equals(line.path("product").asText()), "已选择自动运费商品，请移除手动添加的运费链接商品");
    }
  }

  static JsonNode product(Iterable<JsonNode> products, String environment) {
    JsonNode found = null;
    for (var product : products) {
      if (SKU.equals(product.path("jstSku").asText()) && "jushuitan".equals(product.path("source").asText())
          && environment.equals(product.path("jstEnvironment").asText()) && product.path("enabled").asBoolean()) {
        require(found == null, "运费链接商品存在重复 SKU，请同步核对");
        found = product;
      }
    }
    require(found != null, "运费链接商品 " + SKU + " 未启用或未同步，请先同步聚水潭商品");
    return found;
  }

  static void apply(JsonNode order, JsonNode products, ObjectNode request, boolean sandbox) {
    validate(order, products);
    var freight = BusinessService.freight(order);
    String selected = mode(order);
    if (freight.signum() == 0 || SEPARATE.equals(selected)) return;
    var items = (ArrayNode) request.path("items");
    if (PRODUCT.equals(selected)) {
      var product = product(products, sandbox ? "sandbox" : "production");
      items.addObject().put("sku_id", SKU).put("shop_sku_id", SKU).put("name", product.path("name").asText())
          .put("qty", 1).put("price", freight).put("base_price", freight).put("amount", freight);
    } else {
      allocate(items, freight);
    }
    request.put("freight", BigDecimal.ZERO);
    for (int i = 0; i < items.size(); i++)
      ((ObjectNode) items.get(i)).put("outer_oi_id", request.path("so_id").asText() + "-" + (i + 1));
  }

  private static void allocate(ArrayNode items, BigDecimal freight) {
    BigDecimal goods = BigDecimal.ZERO, quantity = BigDecimal.ZERO;
    for (var item : items) {
      goods = goods.add(item.path("amount").decimalValue());
      quantity = quantity.add(item.path("qty").decimalValue());
    }
    boolean byQuantity = goods.signum() == 0;
    BigDecimal weight = byQuantity ? quantity : goods;
    BigDecimal cumulative = BigDecimal.ZERO, distributed = BigDecimal.ZERO;
    var allocated = items.arrayNode();
    var exact = items.arrayNode();
    for (var item : items) {
      cumulative = cumulative.add(item.path(byQuantity ? "qty" : "amount").decimalValue());
      var next = freight.multiply(cumulative).divide(weight, 2, RoundingMode.HALF_UP);
      var amount = item.path("amount").decimalValue().add(next.subtract(distributed));
      var qty = item.path("qty").decimalValue();
      var price = amount.divide(qty, 6, RoundingMode.HALF_UP);
      if (qty.multiply(price).setScale(2, RoundingMode.HALF_UP).compareTo(amount) == 0)
        append(allocated, (ObjectNode) item, qty, price, amount);
      else distributeLine(allocated, (ObjectNode) item, amount);
      distributeLine(exact, (ObjectNode) item, amount);
      distributed = next;
    }
    items.removeAll();
    // Prefer one unit price per SKU row. Fall back to exact cent price groups if
    // several six-decimal approximations would change the rounded order total.
    BigDecimal represented = BigDecimal.ZERO;
    for (var line : allocated)
      represented = represented.add(line.path("qty").decimalValue().multiply(line.path("price").decimalValue()));
    items.addAll(represented.setScale(2, RoundingMode.HALF_UP).compareTo(goods.add(freight)) == 0 ? allocated : exact);
  }

  // Keep the exact cents even when a unit price cannot express the line total
  // at six decimal places. Two price groups preserve the original SKU and quantity.
  private static void distributeLine(ArrayNode result, ObjectNode item, BigDecimal amount) {
    var qty = item.path("qty").decimalValue();
    var price = amount.divide(qty, 6, RoundingMode.DOWN);
    if (price.multiply(qty).compareTo(amount) == 0) {
      append(result, item, qty, price, amount);
      return;
    }
    var cents = amount.movePointRight(2).divideAndRemainder(qty);
    var lowQty = qty.subtract(cents[1]);
    var lowPrice = cents[0].movePointLeft(2);
    var highPrice = lowPrice.add(new BigDecimal("0.01"));
    append(result, item, lowQty, lowPrice, lowQty.multiply(lowPrice));
    append(result, item, cents[1], highPrice, cents[1].multiply(highPrice));
  }

  private static void append(ArrayNode result, ObjectNode source, BigDecimal qty, BigDecimal price, BigDecimal amount) {
    if (qty.signum() == 0) return;
    var line = source.deepCopy();
    price = price.stripTrailingZeros();
    if (price.scale() < 0) price = price.setScale(0);
    line.put("qty", qty.intValueExact()).put("price", price).put("base_price", price)
        .put("amount", amount.setScale(2, RoundingMode.UNNECESSARY));
    result.add(line);
  }
}
