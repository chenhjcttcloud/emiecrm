package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Merchandise and amount changes first observed in JST. No Feishu decision or payment is implied. */
final class JushuitanConfirmation {
  static final String SOURCE = "JUSHUITAN_CONFIRMED";
  static final String CONFIRM = "JST_CONFIRM";
  static final String REVIEW = "JST_REVIEW";

  private JushuitanConfirmation() {}

  static boolean confirmed(JsonNode shipment) {
    return SOURCE.equals(shipment.at("/executionApproval/source").asText());
  }

  static boolean merchandiseChange(JsonNode shipment) {
    var change = shipment.path("externalDifference");
    return "CONTENT".equals(change.path("kind").asText()) && change.path("coreChanged").asBoolean();
  }

  // Retain the original workflow for a request already sent or authorized, including CRM edits.
  static boolean applies(JsonNode shipment) {
    if (!merchandiseChange(shipment)) return false;
    var approval = shipment.path("externalApproval");
    if (!approval.isObject()) return true;
    String status = approval.path("status").asText();
    String application = approval.path("applicationStatus").asText();
    if (Set.of("QUEUED", "SUBMITTING", "UNKNOWN", "PENDING").contains(status)) return false;
    if ("APPROVED".equals(status) && !Set.of("APPLIED", "STALE").contains(application)) {
      if (!Set.of("REVIEWED", "AUTHORIZED").contains(application)) return false;
      if ("SHIPMENT_ACTION".equals(approval.path("approvalMode").asText()))
        return !approval.path("baselineEditVersion").equals(shipment.path("editVersion"));
      return !approval.path("changeId").equals(shipment.at("/externalDifference/id"));
    }
    return true;
  }

  static BigDecimal excess(JsonNode shipment, JsonNode order) {
    if (!applies(shipment) || !shipment.path("externalReadVerified").asBoolean() || shipment.has("syncError")) return BigDecimal.ZERO;
    try {
      var current = shipment.path("effectiveOrder");
      var paid = !shipment.path("creditFulfillment").asBoolean() && !confirmed(shipment) && current.hasNonNull("paid")
          ? current.path("paid") : order.path("paid");
      var total = new BigDecimal(shipment.at("/externalDifference/after/pay_amount").asText());
      return new BigDecimal(paid.asText()).subtract(total).max(BigDecimal.ZERO);
    } catch (NumberFormatException invalid) { return BigDecimal.ZERO; }
  }

  static ObjectNode candidate(ObjectMapper mapper, JsonNode record, JsonNode state, String env) {
    require(applies(record), "变更状态已更新，请重新核对");
    require(record.path("externalReadVerified").asBoolean() && !record.has("syncError") && !record.path("busy").asBoolean(),
        "聚水潭订单尚未成功读取，请重新核对聚水潭");
    var order = ExternalCreditChange.order(state, record.path("orderId").asText());
    require("已批准".equals(order.path("status").asText()), "请先完成原销售订单审批");
    require(JushuitanCreditPushPolicy.ordinary(order)
        && JushuitanCreditPushPolicy.sameApprovedContents(record.path("snapshot"), order),
        "原销售订单与发货快照不一致，请先核对原单");
    var excess = excess(record, order);
    if (excess.signum() > 0)
      throw new ApiException("新应付低于实收，超收 ¥" + excess.stripTrailingZeros().toPlainString() + "，待财务核对。应收和实收暂不变。");
    require(record.at("/lastExternalObservation/orders").isArray()
        && record.at("/lastExternalObservation/outbounds").isArray(), "请重新核对聚水潭订单和出库明细");
    var effective = ExternalCreditChange.confirmation(mapper, record, state, env);
    verifyOutbounds(record);
    return effective;
  }

  private static void verifyOutbounds(JsonNode record) {
    var outs = record.at("/lastExternalObservation/outbounds");
    String issue = "出库单与聚水潭订单的商品或数量不一致，请先联系仓库核对";
    if (outs.isEmpty()) {
      require(!NativeModificationSync.closed(record) && !"Sent".equals(record.path("nativeStatus").asText()),
          "订单已有发货状态，缺少出库明细，请先联系仓库核对");
      return;
    }
    var ids = new HashSet<String>();
    var quantities = new HashMap<String, BigDecimal>();
    for (var out : outs) {
      String id = out.path("io_id").asText("");
      require(!id.isBlank() && ids.add(id) && out.path("o_id").asLong() == record.path("oId").asLong()
          && Set.of("OuterConfirming", "Confirmed", "Archive").contains(out.path("status").asText())
          && out.path("items").isArray() && !out.path("items").isEmpty(), "出库单号、状态或明细异常，请先联系仓库核对");
      for (var item : out.path("items")) {
        String sku = item.path("sku_id").asText("");
        var qty = item.path("qty");
        require(!sku.isBlank() && qty.isNumber() && qty.decimalValue().signum() > 0
            && qty.decimalValue().stripTrailingZeros().scale() <= 0, issue);
        quantities.merge(sku, qty.decimalValue(), BigDecimal::add);
      }
    }
    for (var item : record.at("/externalDifference/after/items"))
      quantities.merge(item.path("sku_id").asText(), new BigDecimal(item.path("qty").asText()).negate(), BigDecimal::add);
    require(quantities.values().stream().allMatch(value -> value.signum() == 0), issue);
  }

  static ObjectNode marker(ObjectMapper mapper, JsonNode shipment, JsonNode original, JsonNode effective, String actor) {
    var difference = shipment.path("externalDifference");
    return mapper.createObjectNode().put("id", "JST-" + UUID.randomUUID()).put("source", SOURCE)
        .put("status", "CONFIRMED").put("confirmedBy", actor).put("appliedAt", CrmRepository.now())
        .put("orderId", shipment.path("orderId").asText()).put("changeId", difference.path("id").asText())
        .put("fingerprint", difference.path("fingerprint").asText()).put("version", shipment.path("editVersion").asText())
        .put("originalApprovalUuid", original.path("uuid").asText()).put("originalInstanceCode", original.path("instanceCode").asText())
        .put("environment", shipment.path("environment").asText()).put("soId", shipment.path("soId").asText())
        .put("oId", shipment.path("oId").asLong()).put("shopId", shipment.at("/request/shop_id").asLong())
        .put("observedHash", OrderEditorService.token(difference.path("after")))
        .put("executionHash", ApprovedCreditExecution.executionHash(effective));
  }

  static boolean trusted(JsonNode shipment, JsonNode order, JsonNode marker) {
    for (String key : List.of("version", "fingerprint", "confirmedBy", "originalApprovalUuid", "originalInstanceCode", "soId", "environment"))
      if (!marker.path(key).isTextual() || marker.path(key).asText().isBlank()) return false;
    if (!"CONFIRMED".equals(marker.path("status").asText()) || !order.path("id").equals(shipment.path("orderId"))
        || !JushuitanCreditPushPolicy.ordinary(order) || !JushuitanCreditPushPolicy.sameApprovedContents(shipment.path("snapshot"), order)
        || shipment.path("creditFulfillment").asBoolean() != JushuitanCreditPushPolicy.optedIn(order)
        || (shipment.path("creditFulfillment").asBoolean() && !marker.path("originalApprovalUuid").equals(shipment.path("approvalUuid")))
        || !marker.path("environment").equals(shipment.path("environment")) || !marker.path("soId").equals(shipment.path("soId"))
        || marker.path("oId").asLong() <= 0 || marker.path("oId").asLong() != shipment.path("oId").asLong()
        || marker.path("shopId").asLong() <= 0 || marker.path("shopId").asLong() != shipment.at("/request/shop_id").asLong()) return false;
    JsonNode found = null;
    for (var change : shipment.path("externalChanges")) {
      if (!marker.path("changeId").equals(change.path("id"))) continue;
      if (found != null) return false;
      found = change;
    }
    if (found == null || !"CONTENT".equals(found.path("kind").asText()) || !found.path("coreChanged").asBoolean()
        || !"CONFIRMED".equals(found.path("status").asText()) || found.hasNonNull("supersededBy")
        || !marker.equals(found.path("approval")) || !marker.path("fingerprint").equals(found.path("fingerprint"))
        || !marker.path("confirmedBy").equals(found.path("confirmedBy")) || !marker.path("appliedAt").equals(found.path("confirmedAt"))
        || !marker.path("observedHash").asText().equals(OrderEditorService.token(found.path("after")))
        || !marker.path("executionHash").asText().equals(ApprovedCreditExecution.executionHash(found.path("effectiveOrder")))) return false;
    try {
      var execution = shipment.path("effectiveOrder");
      for (var pair : Map.of("pay_amount", "total", "freight", "freight", "free_amount", "freeAmount").entrySet()) {
        var expected = new BigDecimal(execution.path(pair.getValue()).asText());
        // Linked and allocated freight is carried by the JST lines, with zero separate freight.
        if ("freight".equals(pair.getKey()) && FreightMode.transformed(execution)) expected = BigDecimal.ZERO;
        if (new BigDecimal(found.path("after").path(pair.getKey()).asText()).compareTo(expected) != 0) return false;
      }
      return true;
    } catch (NumberFormatException invalid) { return false; }
  }
}
