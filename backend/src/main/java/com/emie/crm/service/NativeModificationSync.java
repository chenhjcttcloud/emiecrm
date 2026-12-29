package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A verified edit can authorize exactly one observed difference, never a cancellation or a replacement order. */
final class NativeModificationSync {
  static final String SOURCE = "FEISHU_NATIVE_MODIFICATION";
  private static final Set<String> WRITABLE = Set.of("WaitPay", "Question", "WaitConfirm", "WaitFConfirm");
  private static final List<String> CONTACT = List.of("receiver_name", "receiver_mobile", "receiver_state",
      "receiver_city", "receiver_district", "receiver_address");
  private NativeModificationSync() {}

  record Decision(ObjectNode effective, ObjectNode marker, ObjectNode mutation) {}

  static boolean matchesApplied(JsonNode summary, JsonNode marker) {
    if (!SOURCE.equals(marker.path("source").asText()) || !summary.path("total").isNumber()
        || summary.path("subtotalMismatch").asBoolean()) return false;
    for (String key : List.of("instanceCode", "approvedAt", "serialNumber", "status"))
      if (!summary.hasNonNull(key) || !summary.path(key).equals(marker.path(key))) return false;
    return marker.path("total").isNumber()
        && summary.path("total").decimalValue().compareTo(marker.path("total").decimalValue()) == 0;
  }

  static boolean closed(JsonNode shipment) {
    return Set.of("PARTIAL", "SHIPPED", "CANCELED", "CANCELLED").contains(shipment.path("status").asText())
        || !shipment.path("shipments").isEmpty() || !shipment.at("/lastExternalObservation/outbounds").isEmpty();
  }

  static Decision evaluate(ObjectMapper mapper, String environment, JsonNode state, ObjectNode order,
      ObjectNode approval, ObjectNode shipment, FeishuNativeModification.Verified edit) {
    var summary = edit.summary();
    var original = approval.path("orderSnapshot");
    require("已批准".equals(order.path("status").asText()) && JushuitanCreditPushPolicy.optedIn(order)
        && !LegacyHistoryPolicy.completed(order) && JushuitanCreditPushPolicy.sameApprovedContents(original, order)
        && JushuitanCreditPushPolicy.sameApprovedContents(shipment.path("snapshot"), order)
        && shipment.path("creditFulfillment").asBoolean() && shipment.path("orderId").equals(order.path("id"))
        && shipment.path("approvalUuid").equals(approval.path("uuid"))
        && environment.equals(shipment.path("environment").asText()), "原审批、订单或聚水潭绑定资料不一致，请人工核对");
    require(!shipment.hasNonNull("executionApproval") && !shipment.hasNonNull("effectiveOrder"),
        "已有执行变更，不能用另一份飞书修改覆盖，请核对变更历史");
    require(!closed(shipment), "聚水潭原单已取消或已有出库记录，请与仓库核对");
    require(shipment.path("externalReadVerified").asBoolean() && !shipment.hasNonNull("syncError")
        && !shipment.path("busy").asBoolean(), "聚水潭当前状态尚未核实，请稍后重新同步");
    var external = shipment.path("externalApproval");
    require(!external.isObject() || Set.of("REJECTED", "CANCELED", "DELETED").contains(external.path("status").asText())
        || "STALE".equals(external.path("applicationStatus").asText()), "已有独立变更审批，请先核对原申请");
    require(!shipment.hasNonNull("amendment") && !Set.of("PENDING","UNKNOWN").contains(shipment.at("/change/status").asText()),
        "聚水潭变更结果待核对，请先同步发货状态，勿重复提交");
    var orders = shipment.at("/lastExternalObservation/orders");
    var actual = orders.path(0);
    var request = shipment.path("request");
    require(orders.size() == 1 && shipment.path("oId").asLong() > 0 && actual.path("o_id").asLong() == shipment.path("oId").asLong()
        && !shipment.path("soId").asText().isBlank() && shipment.path("soId").equals(actual.path("so_id"))
        && shipment.path("soId").equals(request.path("so_id"))
        && actual.path("shop_id").asLong() > 0 && actual.path("shop_id").asLong() == request.path("shop_id").asLong()
        && actual.path("wms_co_id").asLong() > 0 && actual.path("wms_co_id").asLong() == request.path("wms_co_id").asLong(),
        "聚水潭店铺、仓库或订单编号无法唯一对应，请人工核对");
    require(WRITABLE.contains(actual.path("status").asText()), "聚水潭当前状态不允许自动变更，请先核对仓库进度");
    for (var line : actual.path("items"))
      require(!Set.of("Cancelled","Replaced","Split","Delete","Merged","SentCancelled").contains(line.path("item_status").asText())
          && line.path("src_combine_sku_id").asText("").isBlank() && !"combine".equals(line.path("sku_type").asText()),
          "聚水潭含组合装、取消或拆合明细，需人工核对");
    for (String key : CONTACT) {
      var field = actual.path(key);
      require(field.isTextual() && !field.asText().isBlank() && !field.asText().contains("*"),
          "聚水潭收件资料缺失或已脱敏，请人工核对");
    }
    require(actual.path("receiver_phone").asText("").isBlank()
        || actual.path("receiver_phone").asText().equals(request.path("receiver_phone").asText()),
        "聚水潭固定电话有变化，请人工核对");
    require(actual.path("remark").isTextual(), "聚水潭发货备注未回传，请人工核对");
    require(summary.path("total").isNumber() && !summary.path("subtotalMismatch").asBoolean(),
        "飞书金额或商品小计异常，请核对修改审批");
    require(order.path("paid").isNumber() && order.path("paid").decimalValue().signum() >= 0
        && summary.path("total").decimalValue().compareTo(order.path("paid").decimalValue()) >= 0,
        "修改金额低于实际已收金额，请先核对退款");
    var difference = shipment.path("externalDifference");
    var candidate = difference.isObject() ? ExternalCreditChange.candidate(mapper, shipment, state, environment) : null;
    var effective = NativeModificationForm.parse(mapper, edit.originalForm(), edit.modifiedForm(), original,
        state.path("products"), environment, candidate);
    require(effective.path("total").decimalValue().compareTo(summary.path("total").decimalValue()) == 0,
        "飞书修改金额与商品明细不一致");
    if (candidate == null) {
      // The gateway has no in-place item/price API. Never upload the same number twice.
      var mutation = mutation(mapper, "sandbox".equals(environment), original, effective, shipment, summary);
      return new Decision(null, null, mutation);
    }
    effective.put("status", "已批准");
    effective.set("paid", order.path("paid").deepCopy());
    // Round-trip through the application's JSON representation before granting collection rights.
    var hash = ApprovedCreditExecution.executionHash(effective);
    try {
      require(hash.equals(ApprovedCreditExecution.executionHash(mapper.readTree(mapper.writeValueAsBytes(effective)))),
          "飞书商品数量或金额超出存储精度，请人工核对");
    } catch (java.io.IOException invalid) { throw new IllegalStateException("订单执行资料无法序列化", invalid); }
    var marker = summary.deepCopy().put("id", "NATIVE-" + summary.path("instanceCode").asText())
        .put("source", SOURCE).put("orderId", order.path("id").asText()).put("applicationStatus", "APPLIED")
        .put("originalInstanceCode", approval.path("instanceCode").asText()).put("originalApprovalUuid", approval.path("uuid").asText())
        .put("changeId", difference.path("id").asText()).put("fingerprint", difference.path("fingerprint").asText())
        .put("appliedAt", CrmRepository.now()).put("executionHash", hash);
    marker.remove("message");
    return new Decision(effective, marker, null);
  }

  private static ObjectNode mutation(ObjectMapper mapper, boolean sandbox, JsonNode original, JsonNode effective,
      JsonNode shipment, JsonNode summary) {
    String instance = summary.path("instanceCode").asText();
    for (var existing : shipment.path("changes"))
      require(!instance.equals(existing.path("nativeInstanceCode").asText()), "本次飞书修改已尝试写入聚水潭，请人工核对，系统不会重复发送");
    require(!instance.equals(shipment.at("/change/nativeInstanceCode").asText()), "已发送本次修改，请核对聚水潭实际结果");
    String manual = "请在聚水潭按获批内容核对商品和金额，再同步审批状态。系统不会取消或重推原单。";
    require(original.path("items").size() == effective.path("items").size(), manual);
    for (int i = 0; i < original.path("items").size(); i++) {
      var before = original.path("items").get(i);
      var after = effective.path("items").get(i);
      require(before.path("product").equals(after.path("product")), manual);
      for (String key : List.of("qty","price"))
        require(new BigDecimal(before.path(key).asText()).compareTo(new BigDecimal(after.path(key).asText())) == 0, manual);
    }
    for (String key : List.of("total","freight","freeAmount"))
      require(new BigDecimal(original.path(key).asText("0")).compareTo(new BigDecimal(effective.path(key).asText("0"))) == 0, manual);
    var before = recipient(mapper, original);
    var after = recipient(mapper, effective);
    var request = shipment.path("request");
    for (String key : CONTACT) require(before.path(key).equals(request.path(key)), "原收件资料已有变更，请人工核对");
    require(JushuitanOrderMapper.warehouseRemark(original.path("note"), sandbox, 1000).equals(request.path("remark").asText()),
        "聚水潭发货备注已单独变更，请先核对原单");
    boolean address = !before.equals(after);
    boolean remark = !original.path("note").asText("").strip().equals(effective.path("note").asText("").strip());
    require(address || remark, "未发现可自动处理的收件或备注变更，请核对飞书和聚水潭");
    require(!address || !remark, "收件资料和备注同时修改，网关不能同时写入两项，请人工核对");
    String kind = address ? "ADDRESS" : "REMARK";
    if (remark) {
      JushuitanOrderMapper.warehouseRemark(effective.path("note"), false, 400);
      after = mapper.createObjectNode().put("remark", JushuitanOrderMapper.warehouseRemark(effective.path("note"), sandbox, 500));
    }
    String key = SOURCE + "/" + shipment.path("orderId").asText() + "/" + instance;
    var change = mapper.createObjectNode().put("id", UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString())
        .put("kind", kind).put("nativeInstanceCode", instance).put("operator", "飞书审批自动同步")
        .put("reason", "飞书已批准修改 " + summary.path("serialNumber").asText())
        .put("createdAt", CrmRepository.now()).put("status", "PENDING");
    change.set("target", after);
    change.set("before", request.deepCopy());
    return change;
  }

  private static ObjectNode recipient(ObjectMapper mapper, JsonNode order) {
    var draft = order.path("approvalDraft");
    var target = mapper.createObjectNode();
    for (var pair : List.of("name", "phone", "province", "city", "district", "address")) {
      String key = "recipient" + Character.toUpperCase(pair.charAt(0)) + pair.substring(1);
      String value = draft.path(key).asText().strip();
      require(!value.isBlank() && value.length() <= (pair.equals("address") ? 200 : 50), "收件资料不完整，请核对");
      target.put("receiver_" + switch (pair) {case "province" -> "state"; case "phone" -> "mobile"; default -> pair;}, value);
    }
    return target;
  }
}
