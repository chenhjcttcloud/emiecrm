package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;
import static com.emie.crm.service.FeishuChangeVerification.sameFields;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/** A proposal describes the ERP observation. It never books payments or changes the active order. */
final class ExternalCreditChange {
  private static final Set<String> APPROVAL_REASONS = Set.of(
      "CRM执行金额或收款快照不一致，需先核对原单资金",
      "含运费或订单级优惠，当前CRM明细模型不能直接采纳，请人工核对",
      "账期订单商品或金额变更须重新核对审批及应收，不能按全款差额流程直接采纳");
  private static final String SHIPPED_REASON = "已生成出库记录或已经发货，商品和金额差异需人工处理仓库/售后，不能直接采纳";
  private static final Set<String> INVALID_STATUS = Set.of("CANCELED", "CANCELLED", "Cancelled", "Canceled",
      "Split", "Merged", "Delete", "SentCancelled", "Replaced");
  private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");

  private ExternalCreditChange() {}

  static ObjectNode order(JsonNode state, String id) {
    for (var value : state.path("orders"))
      if (id.equals(value.path("id").asText())) return (ObjectNode) value;
    throw new com.emie.crm.common.exception.ApiException("原订单已不存在，请先核对");
  }

  static ObjectNode candidate(ObjectMapper mapper, JsonNode shipment, JsonNode state, String environment) {
    return prepare(mapper, shipment, state, environment, Path.CREDIT).effective();
  }

  private enum Path { CREDIT, APPROVAL, CONFIRMATION }
  record Proposal(ObjectNode effective, String mode) {}

  static Proposal proposal(ObjectMapper mapper, JsonNode shipment, JsonNode state, String environment) {
    return prepare(mapper, shipment, state, environment, Path.APPROVAL);
  }

  static ObjectNode confirmation(ObjectMapper mapper, JsonNode shipment, JsonNode state, String environment) {
    return prepare(mapper, shipment, state, environment, Path.CONFIRMATION).effective();
  }

  private static Proposal prepare(ObjectMapper mapper, JsonNode shipment, JsonNode state, String environment, Path path) {
    boolean independent = path != Path.CREDIT;
    boolean confirm = path == Path.CONFIRMATION;
    boolean previouslyConfirmed = JushuitanConfirmation.confirmed(shipment);
    boolean credit = shipment.path("creditFulfillment").asBoolean();
    require(credit || independent, "仅账期订单可提交此变更审批");
    require(environment.equals(shipment.path("environment").asText()), "订单绑定环境与当前环境不一致");
    require(shipment.path("externalReadVerified").asBoolean() && !shipment.has("syncError")
        && !shipment.path("busy").asBoolean(), "请先成功同步聚水潭，再提交变更审批");
    var order = order(state, shipment.path("orderId").asText());
    require("销售订单".equals(order.path("type").asText()) && !BusinessService.isTaxDeclaration(order)
        && !order.hasNonNull("deletedAt") && !LegacyHistoryPolicy.completed(order)
        && credit == order.at("/approvalDraft/creditFulfillment").asBoolean()
        && "已批准".equals(order.path("status").asText()), "须先完成原销售订单审批，再提交变更审批");
    require(!Set.of("PENDING", "UNKNOWN").contains(shipment.path("change").path("status").asText())
        && (!shipment.path("amendment").isObject()
            || Set.of("COMPLETE", "ABANDONED").contains(shipment.path("amendment").path("status").asText())),
        "请先处理正在执行的聚水潭变更");
    var change = shipment.path("externalDifference");
    boolean dispatched = NativeModificationSync.closed(shipment) || (independent && (
        "Sent".equals(shipment.path("nativeStatus").asText()) || "Sent".equals(change.path("upstreamStatus").asText())
        || "Sent".equals(shipment.at("/lastExternalObservation/orders/0/status").asText())));
    require(independent || !dispatched, "订单已有出库或取消记录，请人工核对仓库和售后");
    if (independent) {
      for (var status : List.of(shipment.path("status"), shipment.path("nativeStatus"), change.path("upstreamStatus"),
          shipment.at("/lastExternalObservation/orders/0/status")))
        require(!INVALID_STATUS.contains(status.asText()), "聚水潭订单已取消或拆合，请人工核对仓库和售后");
    }
    require("CONTENT".equals(change.path("kind").asText()) && !change.path("id").asText().isBlank()
        && !change.path("fingerprint").asText().isBlank(), "未找到可审批的聚水潭内容变更");
    for (var reason : change.path("blockedReasons"))
      require(APPROVAL_REASONS.contains(reason.asText()) || (dispatched && SHIPPED_REASON.equals(reason.asText())),
          reason.asText("该变更须先人工核对"));
    var after = change.path("after");
    require(after.isObject() && after.path("wms_co_id").asLong() > 0
        && after.path("wms_co_id").asLong() == change.path("before").path("wms_co_id").asLong(),
        "仓库变更须先核对仓库资料，不能与本次订单变更一并采纳");
    ObjectNode effective = order.deepCopy();
    if (shipment.path("effectiveOrder").isObject()) {
      if (credit || previouslyConfirmed) require(ApprovedCreditExecution.trusted(shipment, order), "当前执行版本缺少可信变更审批，请人工核对");
      effective = (ObjectNode) shipment.path("effectiveOrder").deepCopy();
    }
    if (!credit) {
      require(!LegacyHistoryPolicy.imported(order) && JushuitanCreditPushPolicy.ordinary(order)
          && !effective.at("/approvalDraft/creditFulfillment").asBoolean()
          && order.path("id").equals(effective.path("id")) && order.path("customerId").equals(effective.path("customerId"))
          && order.path("type").equals(effective.path("type")), "请先核对原全款销售订单及当前执行版本");
      if (!previouslyConfirmed) require(fullyPaid(order) && fullyPaid(effective), "全款订单的原应付与实际已收不一致，请先核对原单资金");
      if (confirm && !previouslyConfirmed)
        require(number(order.path("paid"), 2, "原单实收").compareTo(number(effective.path("paid"), 2, "当前实收")) == 0,
            "原单已有独立差额流水，请先交财务核对");
      require(confirm || dispatched || (change.path("blockedReasons").isEmpty() && !"BLOCKED".equals(change.path("status").asText())),
          "该全款差异无法直接核销，请先处理提示的问题");
    }
    // For a previously settled full-payment change, the receipt delta lives in the effective version.
    var paid = credit || previouslyConfirmed ? order.path("paid") : effective.path("paid");
    if (independent) verifyDifference(mapper, shipment, change, effective, state, environment);
    if (dispatched) {
      var before = (ObjectNode) change.path("before").deepCopy();
      before.set("remark", after.path("remark"));
      // Compare every field, including secondary phone, lines and freight. A zero delta is insufficient.
      if (sameFields(before, after)) {
        require(!change.path("coreChanged").asBoolean()
            && number(paid, 2, "实际已收金额").compareTo(number(effective.path("total"), 2, "应付金额")) <= 0,
            "发货备注变更不能同时调整商品、金额或收款");
        effective.set("paid", paid.deepCopy());
        effective.put("note", after.path("remark").asText());
        JushuitanCreditPushPolicy.validateSubmission(effective);
        return new Proposal(effective, "REMARK_ONLY");
      }
    }
    boolean preserveFreight = FreightMode.transformed(effective)
        && change.at("/before/items").equals(after.path("items"))
        && change.at("/before/freight").equals(after.path("freight"));
    BigDecimal subtotal = BigDecimal.ZERO;
    require(after.path("items").isArray() && !after.path("items").isEmpty(), "聚水潭商品明细缺失");
    if (!preserveFreight) {
      var items = effective.putArray("items");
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
      }
      // Adopt changed ERP prices as explicitly reviewed. Linked freight can be
      // recovered by SKU; embedded allocations cannot be inferred after a price edit.
      boolean transformed = FreightMode.transformed(effective);
      FreightMode.observed(effective, after, state.path("products"), environment);
      if (!transformed) effective.put("freight", number(after.path("freight"), 2, "运费"));
    }
    for (var line : effective.path("items"))
      subtotal = subtotal.add(number(line.path("qty"), 6, "商品数量").multiply(number(line.path("price"), 6, "商品单价")));
    var freight = number(effective.path("freight"), 2, "运费");
    var discount = number(after.path("free_amount"), 2, "订单优惠");
    var total = number(after.path("pay_amount"), 2, "应付金额");
    require(total.signum() > 0 && subtotal.setScale(2, java.math.RoundingMode.HALF_UP)
        .add(freight).subtract(discount).compareTo(total) == 0, "商品、运费、优惠与应付金额不一致");
    var collected = number(paid, 2, "实际已收金额");
    require((!confirm && (dispatched || !credit)) || total.compareTo(collected) >= 0,
        "新应付金额低于实际已收金额，请先核对退款，不能直接变更应收");
    effective.put("total", total).put("freight", freight).put("freeAmount", discount);
    // A later real receipt must be read from the CRM order, never a frozen full-payment snapshot.
    if (confirm && !credit) effective.remove("paid");
    else effective.set("paid", paid.deepCopy());
    effective.put("note", after.path("remark").asText());
    copyRecipient(effective.withObject("approvalDraft"), after);
    JushuitanCreditPushPolicy.validateSubmission(effective);
    return new Proposal(effective, dispatched ? "REVIEW_ONLY" : credit ? "EXECUTION" : "FULL_PAYMENT");
  }

  static void copyRecipient(ObjectNode draft, JsonNode after) {
    for (var pair : List.of(new String[]{"receiver_name", "recipientName"}, new String[]{"receiver_state", "recipientProvince"},
        new String[]{"receiver_city", "recipientCity"}, new String[]{"receiver_district", "recipientDistrict"},
        new String[]{"receiver_address", "recipientAddress"}))
      draft.put(pair[1], after.path(pair[0]).asText());
    String mobile = after.path("receiver_mobile").asText();
    draft.put("recipientPhone", mobile.isBlank() ? after.path("receiver_phone").asText() : mobile);
  }

  private static boolean fullyPaid(JsonNode order) {
    var total = number(order.path("total"), 2, "原单金额");
    return total.signum() > 0 && total.compareTo(number(order.path("paid"), 2, "实际已收金额")) == 0;
  }

  private static void verifyDifference(ObjectMapper mapper, JsonNode shipment, JsonNode change, JsonNode effective,
      JsonNode state, String environment) {
    var before = change.path("before");
    var after = change.path("after");
    var request = shipment.path("request");
    require(before.isObject() && before.path("remark").isTextual() && after.path("remark").isTextual()
        && !sameFields(before, after), "聚水潭发货差异无效，请重新同步");
    // Older full-payment orders selected a shop and warehouse at shipment, outside approvalDraft.
    var plannedShop = effective.at("/approvalDraft/shopId");
    var plannedWarehouse = effective.at("/approvalDraft/warehouseId");
    require(shipment.path("oId").asLong() > 0 && !shipment.path("soId").asText().isBlank()
        && shipment.path("orderId").equals(shipment.at("/snapshot/id"))
        && (!request.has("so_id") || shipment.path("soId").equals(request.path("so_id")))
        && (plannedShop.asText("").isBlank() || !request.has("shop_id") || request.path("shop_id").asLong() == plannedShop.asLong())
        && (plannedWarehouse.asText("").isBlank() || before.path("wms_co_id").asLong() == plannedWarehouse.asLong())
        && !shipment.path("warehouseMismatch").asBoolean(), "订单编号、店铺或仓库不一致，请人工核对");
    var observations = shipment.at("/lastExternalObservation/orders");
    if (!observations.isMissingNode()) {
      require(observations.isArray() && observations.size() == 1
          && observations.path(0).path("shop_id").asLong() > 0
          && observations.path(0).path("wms_co_id").asLong() == before.path("wms_co_id").asLong(),
          "请先核实聚水潭原单、店铺和仓库");
      var current = JushuitanOrderDifference.detect(mapper, shipment, observations, state.path("products"), environment);
      require(current != null && "CONTENT".equals(current.path("kind").asText())
          && sameFields(before, current.path("before")) && sameFields(after, current.path("after")),
          "最新聚水潭订单与变更内容不一致，请重新同步");
      for (var reason : current.path("blockedReasons"))
        require(APPROVAL_REASONS.contains(reason.asText()), reason.asText());
    } else {
      try {
        require(sameFields(before, JushuitanOrderDifference.canonical(mapper, request, request, false))
            && sameFields(after, JushuitanOrderDifference.canonical(mapper, after, before, false)),
            "发货快照与聚水潭差异不一致，请重新同步");
      } catch (IllegalArgumentException invalid) {
        throw new com.emie.crm.common.exception.ApiException("聚水潭商品数量、明细金额或应付合计异常，请人工核对");
      }
    }
    require(number(before.path("pay_amount"), 2, "原应付金额").compareTo(number(effective.path("total"), 2, "当前执行金额")) == 0,
        "当前执行金额与发货快照不一致，请人工核对");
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
