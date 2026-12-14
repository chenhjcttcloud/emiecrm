package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/** Validates an ERP observation for a separate credit-contract approval, never for cash settlement. */
final class ExternalCreditChange {
  private static final Set<String> APPROVAL_REASONS = Set.of(
      "CRM执行金额或收款快照不一致，需先核对原单资金",
      "含运费或订单级优惠，当前CRM明细模型不能直接采纳，请人工核对",
      "账期订单商品或金额变更须重新核对审批及应收，不能按全款差额流程直接采纳");
  private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");

  private ExternalCreditChange() {}

  static ObjectNode order(JsonNode state, String id) {
    for (var value : state.path("orders"))
      if (id.equals(value.path("id").asText())) return (ObjectNode) value;
    throw new com.emie.crm.common.exception.ApiException("原订单已不存在，请先核对");
  }

  static ObjectNode candidate(ObjectMapper mapper, JsonNode shipment, JsonNode state, String environment) {
    require(shipment.path("creditFulfillment").asBoolean(), "仅账期订单可提交此变更审批");
    require(environment.equals(shipment.path("environment").asText()), "订单绑定环境与当前环境不一致");
    require(shipment.path("externalReadVerified").asBoolean() && !shipment.has("syncError")
        && !shipment.path("busy").asBoolean(), "请先成功同步聚水潭，再提交变更审批");
    var order = order(state, shipment.path("orderId").asText());
    require("销售订单".equals(order.path("type").asText()) && !BusinessService.isTaxDeclaration(order)
        && !order.hasNonNull("deletedAt") && !LegacyHistoryPolicy.completed(order)
        && order.path("approvalDraft").path("creditFulfillment").asBoolean()
        && "已批准".equals(order.path("status").asText()), "须先完成原销售订单审批，再提交账期变更审批");
    require(!Set.of("PENDING", "UNKNOWN").contains(shipment.path("change").path("status").asText())
        && (!shipment.path("amendment").isObject()
            || Set.of("COMPLETE", "ABANDONED").contains(shipment.path("amendment").path("status").asText())),
        "请先处理正在执行的聚水潭变更");
    require(shipment.path("shipments").isEmpty() && shipment.path("lastExternalObservation").path("outbounds").isEmpty()
        && !Set.of("PARTIAL", "SHIPPED", "CANCELED", "CANCELLED").contains(shipment.path("status").asText()),
        "订单已有出库或取消记录，请人工核对仓库和售后");
    var change = shipment.path("externalDifference");
    require("CONTENT".equals(change.path("kind").asText()) && !change.path("id").asText().isBlank()
        && !change.path("fingerprint").asText().isBlank(), "未找到可审批的聚水潭内容变更");
    for (var reason : change.path("blockedReasons"))
      require(APPROVAL_REASONS.contains(reason.asText()), reason.asText("该变更须先人工核对"));
    var after = change.path("after");
    require(after.isObject() && after.path("wms_co_id").asLong() > 0
        && after.path("wms_co_id").asLong() == change.path("before").path("wms_co_id").asLong(),
        "仓库变更须先核对仓库资料，不能与本次账期变更一并采纳");
    ObjectNode effective = order.deepCopy();
    if (shipment.path("effectiveOrder").isObject()) {
      require(ApprovedCreditExecution.trusted(shipment, order), "当前执行版本缺少可信变更审批，请人工核对");
      effective = (ObjectNode) shipment.path("effectiveOrder").deepCopy();
    }
    var items = effective.putArray("items");
    BigDecimal subtotal = BigDecimal.ZERO;
    require(after.path("items").isArray() && !after.path("items").isEmpty(), "聚水潭商品明细缺失");
    for (var line : after.path("items")) {
      JsonNode product = null;
      for (var value : state.path("products")) {
        if ("jushuitan".equals(value.path("source").asText()) && environment.equals(value.path("jstEnvironment").asText())
            && value.path("jstSku").asText().equals(line.path("sku_id").asText())) {
          require(product == null, "聚水潭SKU未唯一对应CRM商品，请先核对商品"); product = value;
        }
      }
      require(product != null && product.path("enabled").asBoolean(true), "变更包含缺失或停用的CRM商品，请先核对商品");
      var qty = number(line.path("qty"), 6, "商品数量");
      var price = number(line.path("price"), 6, "商品单价");
      require(qty.signum() > 0 && qty.compareTo(new BigDecimal("1000000000")) <= 0, "商品数量无效");
      items.addObject().put("product", product.path("id").asText()).put("qty", qty).put("price", price);
      subtotal = subtotal.add(qty.multiply(price));
    }
    var freight = number(after.path("freight"), 2, "运费");
    var discount = number(after.path("free_amount"), 2, "订单优惠");
    var total = number(after.path("pay_amount"), 2, "应付金额");
    require(total.signum() > 0 && subtotal.setScale(2, java.math.RoundingMode.HALF_UP)
        .add(freight).subtract(discount).compareTo(total) == 0, "商品、运费、优惠与应付金额不一致");
    require(total.compareTo(number(order.path("paid"), 2, "实际已收金额")) >= 0,
        "新应付金额低于实际已收金额，请先核对退款，不能直接变更应收");
    effective.put("total", total).put("freight", freight).put("freeAmount", discount);
    effective.set("paid", order.path("paid").deepCopy());
    effective.put("note", after.path("remark").asText());
    var draft = effective.withObject("approvalDraft");
    for (var pair : List.of(new String[]{"receiver_name", "recipientName"}, new String[]{"receiver_state", "recipientProvince"},
        new String[]{"receiver_city", "recipientCity"}, new String[]{"receiver_district", "recipientDistrict"},
        new String[]{"receiver_address", "recipientAddress"}))
      draft.put(pair[1], after.path(pair[0]).asText());
    String mobile = after.path("receiver_mobile").asText();
    draft.put("recipientPhone", mobile.isBlank() ? after.path("receiver_phone").asText() : mobile);
    JushuitanCreditPushPolicy.validateSubmission(effective);
    return effective;
  }

  private static BigDecimal number(JsonNode value, int scale, String label) {
    try {
      var result = new BigDecimal(value.asText()).stripTrailingZeros();
      require(result.signum() >= 0 && result.scale() <= scale && result.compareTo(MAX_MONEY) <= 0, label + "无效");
      return result;
    } catch (NumberFormatException invalid) {
      throw new com.emie.crm.common.exception.ApiException(label + "无效");
    }
  }
}
