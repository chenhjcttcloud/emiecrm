package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads the domestic sales template only after the native instance chain has been verified. */
final class NativeModificationForm {
  private static final Set<String> HEADER = Set.of("订单类型", "签单人", "客户名称", "收货人", "收货电话",
      "收货地址", "订单总金额", "应付金额", "备注", "商品清单");
  private static final Set<String> OPTIONAL = Set.of("订单编号", "CRM订单编号", "运费", "订单优惠");
  private static final Set<String> LINE = Set.of("商品名称", "SKU", "数量", "单价", "折扣", "小计");
  private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");
  private static final BigDecimal MAX_QTY = new BigDecimal("1000000000");
  private static final String BAD_FORM = "飞书修改表单字段缺失、重复或模板已变化，请人工核对";
  private static final String BAD_ORIGINAL = "飞书原审批表单与原订单不一致，请人工核对";
  private static final String BAD_ERP = "飞书修改内容与聚水潭当前订单不一致，请人工核对";

  private NativeModificationForm() {}

  /** erpCandidate, if present, is a separately validated ExternalCreditChange.candidate. */
  static ObjectNode parse(ObjectMapper mapper, JsonNode originalForm, JsonNode modifiedForm,
      JsonNode orderSnapshot, JsonNode products, String environment, JsonNode erpCandidate) {
    require(orderSnapshot != null && JushuitanCreditPushPolicy.optedIn(orderSnapshot)
        && !orderSnapshot.path("id").asText().isBlank() && !orderSnapshot.path("customerId").asText().isBlank()
        && orderSnapshot.path("items").isArray() && !orderSnapshot.path("items").isEmpty(), BAD_ORIGINAL);
    require(products != null && products.isArray() && ("sandbox".equals(environment) || "production".equals(environment)),
        "聚水潭商品目录或环境无效");
    var original = fields(read(mapper, originalForm), false);
    var changed = fields(read(mapper, modifiedForm), false);
    sameWidgets(original, changed);
    verifyIdentity(original, changed, orderSnapshot);
    if (erpCandidate != null) {
      for (String key : List.of("id", "customerId", "type", "owner"))
        require(orderSnapshot.path(key).equals(erpCandidate.path(key)), BAD_ERP);
    }
    ObjectNode result = orderSnapshot.deepCopy();
    recipients(original, changed, result, erpCandidate);
    note(original, changed, result, erpCandidate, "sandbox".equals(environment));

    Map<String, JsonNode> catalog = new HashMap<>();
    for (var product : products) {
      if (!environment.equals(product.path("jstEnvironment").asText())
          || !"jushuitan".equals(product.path("source").asText())) continue;
      String sku = product.path("jstSku").asText().strip();
      if (!sku.isBlank()) catalog.merge(sku, product, (left, right) -> mapper.nullNode());
    }
    var schema = fields(original.get("商品清单").path("value").path(0), true);
    Map<String, Description> names = new HashMap<>();
    var before = merchandise(original, schema, catalog, names, orderSnapshot, null);
    var originalTotal = total(original);
    var originalFreight = BusinessService.freight(orderSnapshot);
    require(originalTotal.compareTo(decimal(orderSnapshot.path("total"), "订单总金额", 2)) == 0
        && before.subtotal().add(originalFreight).compareTo(originalTotal) == 0, BAD_ORIGINAL);
    if (original.containsKey("运费")) require(number(original, "运费", 2).compareTo(originalFreight) == 0, BAD_ORIGINAL);
    if (original.containsKey("订单优惠")) require(number(original, "订单优惠", 2).signum() == 0, BAD_ORIGINAL);
    var after = merchandise(changed, schema, catalog, names, orderSnapshot, result);
    var total = total(changed);
    var freight = erpCandidate == null && !changed.containsKey("运费")
        ? originalFreight : adjustment(changed, erpCandidate, "运费", "freight");
    var discount = adjustment(changed, erpCandidate, "订单优惠", "freeAmount");
    require(freight.signum() == 0 || discount.signum() == 0 || changed.containsKey("运费") || changed.containsKey("订单优惠"),
        "聚水潭同时有运费和优惠，飞书未单列金额，请核对费用明细");
    require(after.subtotal().add(freight).subtract(discount).compareTo(total) == 0,
        "飞书商品合计与应付金额不一致，请核对运费和订单优惠");
    if (erpCandidate != null) {
      require(total.compareTo(decimal(erpCandidate.path("total"), "聚水潭应付金额", 2)) == 0
          && grouped(result).equals(grouped(erpCandidate)), BAD_ERP);
    } else if (grouped(orderSnapshot).equals(grouped(result))) {
      require(before.discounts().equals(after.discounts()), "飞书商品折扣已变化，请先核对商品及金额");
    }
    result.put("total", total).put("freight", freight).put("freeAmount", discount);
    JushuitanCreditPushPolicy.validateDraft(result);
    JushuitanCreditPushPolicy.validateSubmission(result);
    return result;
  }

  private static JsonNode read(ObjectMapper mapper, JsonNode form) {
    if (form != null && form.isTextual()) {
      try {
        return mapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS,
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .readTree(form.textValue());
      } catch (JsonProcessingException invalid) { throw new ApiException(BAD_FORM); }
    }
    return form;
  }

  private static Map<String, JsonNode> fields(JsonNode fields, boolean row) {
    require(fields != null && fields.isArray(), BAD_FORM);
    var required = row ? LINE : HEADER;
    var ids = new HashSet<String>();
    Map<String, JsonNode> result = new HashMap<>();
    for (var widget : fields) {
      String name = widget.path("name").asText().strip();
      String id = widget.path("id").asText();
      require(widget.path("id").isTextual() && !id.isBlank() && ids.add(id) && result.put(name, widget) == null, BAD_FORM);
      require(required.contains(name) || (row ? "规格型号".equals(name) : OPTIONAL.contains(name)), BAD_FORM);
      String type = widget.path("type").asText();
      boolean valid = switch (name) {
        case "订单总金额", "应付金额" -> "amount".equals(type);
        case "数量", "单价", "折扣", "小计", "运费", "订单优惠" -> "number".equals(type) || "amount".equals(type);
        case "商品清单" -> "fieldList".equals(type) && widget.path("value").isArray() && !widget.path("value").isEmpty();
        case "订单类型" -> "radioV2".equals(type) || "input".equals(type);
        case "签单人" -> "contact".equals(type) || "input".equals(type);
        default -> "input".equals(type) || "textarea".equals(type);
      };
      require(valid, BAD_FORM);
    }
    require(result.keySet().containsAll(required), BAD_FORM);
    return result;
  }

  private static void sameWidgets(Map<String, JsonNode> before, Map<String, JsonNode> after) {
    require(before.keySet().equals(after.keySet()), BAD_FORM);
    before.forEach((name, field) -> {
      var current = after.get(name);
      require(field.path("id").equals(current.path("id")) && field.path("type").equals(current.path("type")), BAD_FORM);
    });
  }

  private static void verifyIdentity(Map<String, JsonNode> original, Map<String, JsonNode> changed, JsonNode order) {
    for (String key : List.of("订单类型", "签单人", "客户名称", "订单编号", "CRM订单编号")) {
      if (!original.containsKey(key)) continue;
      var field = original.get(key);
      for (String attribute : List.of("value", "option", "open_ids"))
        require(field.path(attribute).equals(changed.get(key).path(attribute)), "飞书修改涉及订单编号、类型、签单人或客户，请人工核对");
      if ("contact".equals(field.path("type").asText())) {
        var ids = field.has("open_ids") ? field.path("open_ids") : field.path("value");
        var member = ids.path(0);
        var openId = member.isObject() ? member.path("open_id") : member;
        require(ids.isArray() && ids.size() == 1 && openId.isTextual() && !openId.textValue().isBlank(), BAD_ORIGINAL);
      } else if ("radioV2".equals(field.path("type").asText())) {
        // The API can return the option key or expand it to the display label.
        String value = text(original, key);
        var option = field.path("option");
        require("销售订单".equals(option.path("text").asText("销售订单"))
            && ("销售订单".equals(value) || value.equals(option.path("key").asText(option.path("value").asText()))
                || (option.isMissingNode() && value.matches("[A-Za-z0-9_-]+"))), BAD_ORIGINAL);
      } else {
        String expected = switch (key) {
          case "订单类型" -> order.path("type").asText();
          case "签单人" -> order.path("owner").asText();
          case "客户名称" -> order.path("customer").asText();
          default -> OrderNumbers.display(order);
        };
        require(expected.equals(text(original, key)), BAD_ORIGINAL);
      }
    }
  }

  private static void recipients(Map<String, JsonNode> original, Map<String, JsonNode> changed,
      ObjectNode result, JsonNode candidate) {
    var draft = result.withObject("approvalDraft");
    for (var pair : Map.of("收货人", "recipientName", "收货电话", "recipientPhone").entrySet()) {
      String key = pair.getValue();
      require(draft.path(key).asText().strip().equals(text(original, pair.getKey())), BAD_ORIGINAL);
      String value = text(changed, pair.getKey());
      require(!value.contains("*"), "飞书收货资料已脱敏，请人工核对");
      if (candidate != null) require(candidate.path("approvalDraft").path(key).asText().equals(value), BAD_ERP);
      draft.put(key, value);
    }
    String previous = JushuitanCreditPushPolicy.fullAddress(draft);
    require(previous.equals(text(original, "收货地址")), BAD_ORIGINAL);
    String address = text(changed, "收货地址");
    require(!address.contains("*"), "飞书收货地址已脱敏，请人工核对");
    if (candidate != null) {
      var recipient = candidate.path("approvalDraft");
      require(address.equals(JushuitanCreditPushPolicy.fullAddress(recipient)), BAD_ERP);
      for (String key : List.of("recipientProvince", "recipientCity", "recipientDistrict", "recipientAddress")) {
        if (recipient.has(key)) draft.set(key, recipient.path(key).deepCopy()); else draft.remove(key);
      }
    } else if (!previous.equals(address)) {
      String region = JushuitanCreditPushPolicy.fullAddress(draft.deepCopy().put("recipientAddress", ""));
      require(!region.isBlank() && address.startsWith(region), "飞书收货地址的省市区发生变化，请先核对聚水潭收货资料");
      draft.put("recipientAddress", address.substring(region.length()));
    }
  }

  private static void note(Map<String, JsonNode> original, Map<String, JsonNode> changed,
      ObjectNode result, JsonNode candidate, boolean sandbox) {
    String previous = text(original, "备注");
    String oldNote = result.path("note").asText("");
    String suffix = oldNote.isBlank() ? "" : "\n" + oldNote;
    require(previous.endsWith(suffix), BAD_ORIGINAL);
    String prefix = previous.substring(0, previous.length() - suffix.length());
    String identifier = "CRM 订单：" + OrderNumbers.display(result);
    require(prefix.equals(identifier) || prefix.startsWith(identifier + "\n"), BAD_ORIGINAL);
    String current = text(changed, "备注");
    require(current.equals(prefix) || current.startsWith(prefix + "\n"), "飞书备注中的原订单、仓库或发货说明已修改，请人工核对");
    String updated = current.equals(prefix) ? "" : current.substring(prefix.length() + 1);
    result.put("note", updated);
    String remark = JushuitanOrderMapper.warehouseRemark(result.path("note"), sandbox, 1000);
    if (candidate != null) {
      String actual = candidate.path("note").asText("");
      require(remark.equals(actual) || (sandbox && updated.strip().equals(actual)), BAD_ERP);
    }
  }

  private record Description(String name, String model) {}
  private record Merchandise(BigDecimal subtotal, List<BigDecimal> discounts) {}

  private static Merchandise merchandise(Map<String, JsonNode> form, Map<String, JsonNode> schema,
      Map<String, JsonNode> catalog, Map<String, Description> names, JsonNode snapshot, ObjectNode result) {
    var rows = form.get("商品清单").path("value");
    var saved = snapshot.path("items");
    var items = result == null ? null : result.putArray("items");
    var discounts = new ArrayList<BigDecimal>();
    var savedDiscounts = snapshot.at("/approvalDraft/discounts");
    if (result == null) require(rows.size() == saved.size() && (savedDiscounts.isMissingNode()
        || (savedDiscounts.isArray() && savedDiscounts.size() == saved.size())), BAD_ORIGINAL);
    BigDecimal sum = BigDecimal.ZERO;
    for (int i = 0; i < rows.size(); i++) {
      var row = fields(rows.get(i), true);
      sameWidgets(schema, row);
      String sku = text(row, "SKU");
      var product = catalog.get(sku);
      require(sku.length() <= 40 && product != null && product.isObject() && product.path("enabled").booleanValue()
          && product.path("id").isTextual() && !product.path("id").asText().isBlank(), "飞书商品 SKU 未唯一匹配当前环境已启用的聚水潭商品");
      var description = new Description(text(row, "商品名称"), row.containsKey("规格型号") ? text(row, "规格型号") : "");
      var qty = number(row, "数量", 0);
      var price = number(row, "单价", 6);
      var discount = number(row, "折扣", 6);
      discounts.add(discount);
      require(qty.signum() > 0 && qty.compareTo(MAX_QTY) <= 0, "飞书商品数量无效");
      var exact = qty.multiply(price);
      require(exact.setScale(2, RoundingMode.HALF_UP).compareTo(number(row, "小计", 2)) == 0,
          "飞书商品数量乘以单价与小计不一致，请人工核对");
      sum = sum.add(exact);
      if (result == null) {
        var line = saved.get(i);
        require(line.path("product").equals(product.path("id"))
            && qty.compareTo(decimal(line.path("qty"), "数量", 0)) == 0
            && price.compareTo(decimal(line.path("price"), "单价", 6)) == 0, BAD_ORIGINAL);
        if (line.has("approvalDiscount")) {
          var value = line.path("approvalDiscount");
          var savedDiscount = value.isTextual() && value.asText().isBlank() ? BigDecimal.ZERO : decimal(value, "折扣", 6);
          require(discount.compareTo(savedDiscount) == 0, BAD_ORIGINAL);
        }
        if (savedDiscounts.has(i)) require(discount.compareTo(decimal(savedDiscounts.get(i), "折扣", 6)) == 0, BAD_ORIGINAL);
        require(description.equals(names.computeIfAbsent(sku, key -> description)), BAD_ORIGINAL);
      } else {
        var expected = names.getOrDefault(sku, new Description(product.path("name").asText(),
            row.containsKey("规格型号") ? product.path("model").asText() : ""));
        require(expected.equals(description), "飞书商品名称或规格与 SKU 不一致，请人工核对");
        var item = items.addObject().put("product", product.path("id").asText()).put("qty", qty).put("price", price);
        if (saved.path(i).has("approvalDiscount") || discount.signum() != 0) item.put("approvalDiscount", discount);
      }
    }
    if (result != null) {
      var applied = result.withObject("approvalDraft").putArray("discounts");
      discounts.forEach(applied::add);
    }
    return new Merchandise(sum.setScale(2, RoundingMode.HALF_UP), discounts);
  }

  /** ERP combines repeated SKU/price pairs. Preserve individual native form lines in the execution. */
  private record ProductPrice(String product, BigDecimal price) {}
  private static Map<ProductPrice, BigDecimal> grouped(JsonNode order) {
    var groups = new HashMap<ProductPrice, BigDecimal>();
    for (var item : order.path("items")) {
      var key = new ProductPrice(item.path("product").asText(), decimal(item.path("price"), "单价", 6));
      groups.merge(key, decimal(item.path("qty"), "数量", 0), BigDecimal::add);
    }
    return groups;
  }

  private static String text(Map<String, JsonNode> fields, String key) {
    var value = fields.get(key).path("value");
    require(value.isTextual() && !value.textValue().isBlank() && value.textValue().length() <= 5000, BAD_FORM);
    return value.textValue();
  }

  private static BigDecimal total(Map<String, JsonNode> form) {
    var total = number(form, "订单总金额", 2);
    require(total.signum() > 0 && total.compareTo(number(form, "应付金额", 2)) == 0,
        "飞书订单总金额与应付金额缺失或不一致");
    return total;
  }

  private static BigDecimal adjustment(Map<String, JsonNode> changed, JsonNode candidate, String name, String key) {
    var amount = candidate == null ? BigDecimal.ZERO : decimal(candidate.path(key), name, 2);
    if (!changed.containsKey(name)) return amount;
    var explicit = number(changed, name, 2);
    require(candidate == null || amount.compareTo(explicit) == 0, BAD_ERP);
    return explicit;
  }

  private static BigDecimal number(Map<String, JsonNode> fields, String key, int scale) {
    var widget = fields.get(key);
    var currency = widget.path("currency");
    var ext = widget.path("ext").path("currency");
    if ("amount".equals(widget.path("type").asText()) || !currency.isMissingNode() || !ext.isMissingNode())
      require((!currency.isMissingNode() || !ext.isMissingNode())
          && (currency.isMissingNode() || "CNY".equals(currency.asText()))
          && (ext.isMissingNode() || "CNY".equals(ext.asText())), "飞书修改金额币种缺失或不是人民币");
    return decimal(widget.path("value"), key, scale);
  }

  private static BigDecimal decimal(JsonNode value, String key, int scale) {
    String error = "飞书修改的" + key + "格式或精度无效";
    require(value.isNumber() || (value.isTextual() && value.textValue().matches("[0-9]{1,12}(?:\\.[0-9]{1,12})?")), error);
    require(!value.isFloatingPointNumber() || Double.isFinite(value.doubleValue()), error);
    var n = (value.isNumber() ? value.decimalValue() : new BigDecimal(value.textValue())).stripTrailingZeros();
    require(n.signum() >= 0 && n.scale() <= scale && n.compareTo(MAX_MONEY) <= 0, error);
    return n.scale() < 0 ? n.setScale(0) : n;
  }
}
