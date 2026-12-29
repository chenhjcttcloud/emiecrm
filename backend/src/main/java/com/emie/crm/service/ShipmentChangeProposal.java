package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Set;

/** Rebuilds exactly the shipment action being approved without persisting or dispatching it. */
record ShipmentChangeProposal(ObjectNode change, ObjectNode effective, ObjectNode beforeOrder, ObjectNode action) {
  private static final Set<String> EDITABLE = Set.of("WaitPay", "Question", "WaitConfirm", "WaitFConfirm");
  private static final BigDecimal MAX_MONEY = new BigDecimal("999999999999.99");

  static ShipmentChangeProposal build(ObjectMapper mapper, JsonNode state, ObjectNode shipment, JsonNode input,
      String environment) {
    String kind = input.path("kind").asText();
    boolean amend = "AMEND".equals(kind);
    require(amend || Set.of("ADDRESS", "REMARK", "CANCEL").contains(kind), "请选择发货变更操作");
    String reason = input.path("reason").asText("").trim();
    require(input.path("reason").isTextual() && !reason.isBlank() && reason.length() <= (amend ? 160 : 200),
        amend ? "请填写变更原因（不超过160字）" : "请填写变更原因（不超过200字）");
    String version = shipment.path("editVersion").asText(shipment.path("updatedAt").asText());
    require(!version.isBlank() && version.equals(input.path("version").textValue()), "订单进度已变化，请关闭后重新打开再操作");
    require(!amend || !input.has("manualCancellation") || input.path("manualCancellation").isBoolean(), "取消方式无效");
    boolean manual = amend && input.path("manualCancellation").asBoolean();
    verifyShipment(mapper, state, shipment, environment, kind, manual);
    var beforeOrder = currentOrder(state, shipment);
    var request = shipment.path("request");
    var before = canonical(mapper, request);
    var originalTotal = number(beforeOrder.path("total"), 2);
    require(originalTotal.signum() > 0 && originalTotal.compareTo(number(before.path("pay_amount"), 2)) == 0,
        "当前执行金额与发货快照不一致，请人工核对");
    var effective = beforeOrder.deepCopy();
    var after = before.deepCopy();
    var action = mapper.createObjectNode().put("kind", kind).put("version", version).put("reason", reason);
    boolean sandbox = "sandbox".equals(environment);
    String label;
    switch (kind) {
      case "ADDRESS" -> {
        var recipient = action.putObject("recipient");
        for (var field : JushuitanService.RECIPIENT_FIELDS.entrySet()) {
          var raw = input.path("recipient").path(field.getKey());
          String text = raw.asText("").trim();
          require(raw.isTextual() && !text.isBlank() && text.length() <= (field.getKey().equals("address") ? 200 : 50),
              "请完整填写收件信息");
          recipient.put(field.getKey(), text);
          after.put(field.getValue(), text);
        }
        require(after.path("receiver_mobile").asText().matches("[0-9+() -]{7,30}"), "收件电话格式无效");
        label = "变更收件信息";
      }
      case "REMARK" -> {
        require(input.path("remark").isTextual(), "请填写发货备注，清空备注可提交空文本");
        action.put("remark", JushuitanOrderMapper.warehouseRemark(input.path("remark"), false, 400));
        after.put("remark", JushuitanOrderMapper.warehouseRemark(action.path("remark"), sandbox, 500));
        label = "变更发货备注";
      }
      case "CANCEL" -> label = "取消聚水潭发货订单，不自动退款或创建新单";
      case "AMEND" -> {
        require(!shipment.path("creditFulfillment").asBoolean(), "账期订单不支持全款换单，请核对审批及应收");
        action.put("manualCancellation", manual);
        after = replacement(mapper, state, input, action, request, effective, sandbox);
        label = (manual ? "核对已手工取消的旧单" : "取消旧发货单") + "，按差额补收或退款后推送关联变更单";
      }
      default -> throw new ApiException("无法识别发货变更操作");
    }
    require(amend || "CANCEL".equals(kind) || !before.equals(after), "发货内容没有变化，请核对后再申请");
    var change = mapper.createObjectNode().put("approvalMode", "SHIPMENT_ACTION").put("kind", kind)
        .put("actionLabel", label).put("reason", reason)
        .put("difference", number(effective.path("total"), 2).subtract(originalTotal));
    change.set("before", before);
    change.set("after", after);
    // Hash only durable business data. A later query timestamp or regenerated ERP request date is irrelevant.
    var data = mapper.createObjectNode().put("environment", environment).put("soId", shipment.path("soId").asText())
        .put("oId", shipment.path("oId").asLong()).put("shopId", request.path("shop_id").asLong())
        .put("orderNumber", OrderNumbers.display(beforeOrder)).put("paid", number(beforeOrder.path("paid"), 2))
        .put("contract", ApprovedCreditExecution.executionHash(beforeOrder));
    data.set("action", action);
    data.set("change", change);
    String fingerprint = OrderEditorService.token(data);
    change.put("fingerprint", fingerprint).put("id", "CRM-" + fingerprint.substring(4, 28));
    return new ShipmentChangeProposal(change, effective, beforeOrder, action);
  }

  static void verifyShipment(ObjectMapper mapper, JsonNode state, ObjectNode shipment, String environment,
      String kind, boolean manual) {
    require(Set.of("production", "sandbox").contains(environment) && environment.equals(shipment.path("environment").asText()),
        "订单绑定环境与当前环境不一致");
    require(shipment.path("externalReadVerified").asBoolean() && !shipment.hasNonNull("syncError")
        && !shipment.path("busy").asBoolean(), "请先成功同步聚水潭，再提交变更审批");
    require(!shipment.hasNonNull("externalDifference"), "存在聚水潭外部变更，请先同步并确认差异");
    require(!Set.of("PENDING", "UNKNOWN").contains(shipment.at("/change/status").asText())
        && (!shipment.path("amendment").isObject()
            || Set.of("COMPLETE", "ABANDONED").contains(shipment.at("/amendment/status").asText())),
        "请先处理正在执行的聚水潭变更");
    require(shipment.path("shipments").isEmpty() && shipment.at("/lastExternalObservation/outbounds").isEmpty()
        && !Set.of("PARTIAL", "SHIPPED").contains(shipment.path("status").asText()), "订单已出库或发货，请先核对仓库");
    var orders = shipment.at("/lastExternalObservation/orders");
    var actual = orders.path(0);
    var request = shipment.path("request");
    require(orders.isArray() && orders.size() == 1 && shipment.path("oId").asLong() > 0
        && !shipment.path("soId").asText().isBlank() && shipment.path("soId").equals(request.path("so_id"))
        && request.path("shop_id").asLong() > 0 && request.path("wms_co_id").asLong() > 0
        && actual.path("shop_id").asLong() == request.path("shop_id").asLong()
        && actual.path("wms_co_id").asLong() == request.path("wms_co_id").asLong()
        && !shipment.path("warehouseMismatch").asBoolean()
        && JushuitanOrderDifference.detect(mapper, shipment, orders, state.path("products"), environment) == null,
        "聚水潭单号、店铺、仓库或订单内容与发货快照不一致，请先同步核对");
    String status = actual.path("status").asText();
    boolean cancel = "CANCEL".equals(kind) || "AMEND".equals(kind);
    require(!shipment.hasNonNull("nativeStatus") || status.equals(shipment.path("nativeStatus").asText()), "请重新同步聚水潭状态");
    require(manual ? "Cancelled".equals(status) && "CANCELLED".equals(shipment.path("status").asText())
        : Set.of("ACCEPTED", "EXCEPTION").contains(shipment.path("status").asText())
            && (EDITABLE.contains(status) || cancel && Set.of("Delivering", "WaitOuterSent").contains(status)),
        manual ? "请先在聚水潭手工取消旧单，并同步核对取消状态" : "聚水潭当前状态不允许该变更，请先处理仓库流程");
    for (var line : actual.path("items")) {
      if (JushuitanOrderDifference.replacedHistory(line)) continue;
      String itemStatus = line.path("item_status").asText();
      require(!Set.of("Replaced", "Split", "Delete", "Merged", "SentCancelled").contains(itemStatus)
          && (manual || !"Cancelled".equals(itemStatus))
          && line.path("src_combine_sku_id").asText("").isBlank() && !"combine".equals(line.path("sku_type").asText()),
          "聚水潭含组合装、取消或拆合明细，需人工核对");
    }
  }

  static ObjectNode currentOrder(JsonNode state, ObjectNode shipment) {
    var order = ExternalCreditChange.order(state, shipment.path("orderId").asText());
    boolean credit = shipment.path("creditFulfillment").asBoolean();
    require(JushuitanCreditPushPolicy.ordinary(order) && !LegacyHistoryPolicy.imported(order)
        && "已批准".equals(order.path("status").asText()) && credit == JushuitanCreditPushPolicy.optedIn(order)
        && order.path("id").equals(shipment.at("/snapshot/id"))
        && order.path("customerId").equals(shipment.at("/snapshot/customerId")), "请先核对原销售订单及审批状态");
    boolean confirmed = JushuitanConfirmation.confirmed(shipment);
    var execution = shipment.path("effectiveOrder");
    if (confirmed || (credit && execution.isObject()))
      require(ApprovedCreditExecution.trusted(shipment, order), "当前执行版本缺少可信变更凭据，请先核对");
    ObjectNode before = (execution.isObject() ? execution : credit ? order : shipment.path("snapshot")).deepCopy();
    require(order.path("id").equals(before.path("id")) && order.path("customerId").equals(before.path("customerId"))
        && JushuitanCreditPushPolicy.ordinary(before) && credit == JushuitanCreditPushPolicy.optedIn(before),
        "原销售订单与当前执行版本不匹配");
    if (credit || confirmed) before.set("paid", order.path("paid").deepCopy());
    var total = number(before.path("total"), 2);
    var paid = number(before.path("paid"), 2);
    require(credit ? paid.compareTo(total) <= 0 : paid.compareTo(total) == 0, "请先核对原单实际收款");
    // Legacy full-payment adjustments booked separate deltas against the original paid order.
    if (!credit && !confirmed)
      require(number(order.path("paid"), 2).compareTo(number(order.path("total"), 2)) == 0, "请先核对原单实际收款");
    return before;
  }

  private static ObjectNode replacement(ObjectMapper mapper, JsonNode state, JsonNode input, ObjectNode action,
      JsonNode request, ObjectNode effective, boolean sandbox) {
    var warehouse = input.has("warehouseId") ? input.path("warehouseId") : request.path("wms_co_id");
    require(warehouse.isIntegralNumber() && warehouse.canConvertToLong() && warehouse.asLong() > 0, "请选择新单发货仓库");
    action.set("warehouseId", warehouse.canConvertToInt() ? mapper.getNodeFactory().numberNode(warehouse.asInt())
        : mapper.getNodeFactory().numberNode(warehouse.asLong()));
    var lines = input.path("items");
    var mappings = input.path("mappings");
    require(lines.isArray() && !lines.isEmpty() && mappings.isArray() && lines.size() == mappings.size(), "请逐项核对商品SKU");
    var items = action.putArray("items");
    var skus = action.putArray("mappings");
    BigDecimal total = BigDecimal.ZERO;
    for (int i = 0; i < lines.size(); i++) {
      var line = lines.path(i);
      var qty = number(line.path("qty"), 0);
      var price = number(line.path("price"), 6);
      require(qty.signum() > 0 && qty.compareTo(new BigDecimal("1000000000")) <= 0, "聚水潭发货数量须为正整数");
      String product = line.path("product").asText("");
      String sku = mappings.path(i).path("skuId").asText("");
      require(!product.isBlank() && !sku.isBlank(), "请逐项核对商品及SKU");
      items.addObject().put("product", product).put("qty", qty.intValueExact()).put("price", price.toPlainString());
      skus.addObject().put("skuId", sku);
      total = total.add(qty.multiply(price));
    }
    total = total.setScale(2, RoundingMode.HALF_UP).add(BusinessService.freight(effective));
    require(total.signum() > 0 && total.compareTo(MAX_MONEY) <= 0, "变更后订单金额无效或超限");
    effective.put("total", total).set("items", items.deepCopy());
    var requestInput = mapper.createObjectNode().put("shopId", request.path("shop_id").asLong())
        .put("warehouseId", warehouse.asLong());
    var recipient = requestInput.putObject("recipient");
    JushuitanService.RECIPIENT_FIELDS.forEach((key, field) -> recipient.set(key, request.path(field)));
    requestInput.set("items", skus);
    // Only the eventual ERP payload assumes settlement. The approval always displays the cash already received.
    var settled = effective.deepCopy().put("paid", total);
    return canonical(mapper, JushuitanOrderMapper.build(mapper, settled, state.path("products"), requestInput,
        request.path("so_id").asText(), sandbox));
  }

  private static ObjectNode canonical(ObjectMapper mapper, JsonNode value) {
    try { return JushuitanOrderDifference.canonical(mapper, value, value, false); }
    catch (IllegalArgumentException invalid) { throw new ApiException("发货商品数量、明细金额或总额异常，请人工核对"); }
  }

  private static BigDecimal number(JsonNode value, int scale) {
    try {
      var number = new BigDecimal(value.asText()).stripTrailingZeros();
      require(number.signum() >= 0 && number.scale() <= scale && number.compareTo(MAX_MONEY) <= 0,
          "商品数量或金额无效");
      return number;
    } catch (NumberFormatException invalid) {
      throw new ApiException("商品数量或金额无效");
    }
  }
}
