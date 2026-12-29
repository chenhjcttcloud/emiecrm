package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.FeishuApprovalClient;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/** A native Feishu edit is a separate instance, even when the displayed serial number is unchanged. */
final class FeishuNativeModification {
  private static final String INVALID = "飞书修改审批与原订单的关联无法核实，请核对审批实例";
  private static final long WINDOW = Duration.ofDays(30).toMillis();
  private static final Set<String> STOPPED = Set.of("REJECTED", "CANCELED", "DELETED");

  private FeishuNativeModification() {}

  // Keep both verified forms in memory only. The list endpoint exposes just the summary.
  record Verified(ObjectNode summary, JsonNode originalForm, JsonNode modifiedForm) {}

  static ObjectNode find(FeishuApprovalClient client, ObjectMapper mapper, JsonNode record, JsonNode original) {
    var edit = verify(client, mapper, record, original);
    return edit == null ? null : edit.summary();
  }

  static Verified verify(FeishuApprovalClient client, ObjectMapper mapper, JsonNode record, JsonNode original) {
    String serial = original.path("serial_number").asText("");
    long start = original.path("start_time").asLong();
    long now = System.currentTimeMillis();
    require(!serial.isBlank() && start > 0 && start < now
        && !record.path("uuid").asText().isBlank()
        && record.path("uuid").asText().equalsIgnoreCase(original.path("uuid").asText())
        && record.path("openId").equals(original.path("open_id"))
        && record.path("approvalCode").equals(original.path("approval_code"))
        && record.path("instanceCode").equals(original.path("instance_code"))
        && Set.of("APPROVED", "MODIFIED").contains(original.path("status").asText())
        && !original.path("reverted").asBoolean(), INVALID);

    // Search summaries are hints only. The original instance does not point forward to its edit.
    var instances = client.searchInstances(record.path("approvalCode").asText(), record.path("openId").asText(),
        Math.max(start, now - WINDOW), now);
    String root = record.path("instanceCode").asText();
    String approvedCode = null, pendingCode = null;
    for (var entry : instances) {
      String id = entry.path("code").asText();
      if (!serial.equals(entry.path("serial_id").asText()) || root.equals(id)) continue;
      String status = entry.path("status").asText();
      if ("pending".equalsIgnoreCase(status)) {
        require(pendingCode == null, "飞书返回多笔审核中的修改审批，请核对后再同步");
        pendingCode = id;
      } else if ("approved".equalsIgnoreCase(status)) {
        require(approvedCode == null, "飞书返回多笔已通过的修改审批，请核对后再同步");
        approvedCode = id;
      }
    }
    var previous = record.path("nativeModification");
    var pending = record.path("nativeModificationPending");
    // A search page can omit an in-flight edit (including one older than 30 days).
    // Never fall back to applying its predecessor until we know how the edit ended.
    if (pending.isObject() && pendingCode == null) pendingCode = pending.path("instanceCode").asText();
    String code = pendingCode != null ? pendingCode : approvedCode;
    if (code == null) {
      if (!previous.isObject()) return null;
      // A previously verified edit may now be outside the search window.
      code = previous.path("instanceCode").asText();
    }

    // Native edits have no CRM request UUID. Verify every link back to the original UUID instead.
    var seen = new HashSet<String>();
    JsonNode latest = null;
    long upper = now;
    while (!root.equals(code)) {
      require(!code.isBlank() && seen.add(code) && seen.size() <= 8, INVALID);
      var edit = client.instance(code);
      require(edit != null, INVALID);
      long submitted = edit.path("start_time").asLong(), approved = edit.path("end_time").asLong();
      require(code.equals(edit.path("instance_code").asText())
          && serial.equals(edit.path("serial_number").asText())
          && record.path("approvalCode").equals(edit.path("approval_code"))
          && record.path("openId").equals(edit.path("open_id"))
          && submitted > start && submitted <= upper, INVALID);
      String status = edit.path("status").asText();
      if (latest == null && pendingCode != null && "PENDING".equals(status)) {
        require(!edit.path("reverted").asBoolean() && Set.of("", "0").contains(edit.path("end_time").asText("")), INVALID);
      } else if (latest == null && pendingCode != null && STOPPED.contains(status)) {
        require(approved == 0 || (approved >= submitted && approved <= upper), INVALID);
      } else {
        require(!edit.path("reverted").asBoolean() && ("APPROVED".equals(status)
            || (latest != null && "MODIFIED".equals(status)))
            && approved >= submitted && approved <= upper, INVALID);
      }
      if (latest == null) latest = edit;
      upper = submitted;
      code = edit.path("modified_instance_code").asText("");
    }
    require(latest != null && upper >= original.path("end_time").asLong(), INVALID);
    String status = latest.path("status").asText();
    String instance = latest.path("instance_code").asText();
    long submitted = latest.path("start_time").asLong();
    String submittedAt = Instant.ofEpochMilli(submitted).toString();
    if (pending.isObject()) {
      require(serial.equals(pending.path("serialNumber").asText()), INVALID);
      if (instance.equals(pending.path("instanceCode").asText())) {
        require(submittedAt.equals(pending.path("submittedAt").asText()), INVALID);
      } else {
        // Only a newer verified edit may supersede the displayed pending instance.
        require("PENDING".equals(status) && submitted > Instant.parse(pending.path("submittedAt").asText()).toEpochMilli(), INVALID);
      }
    }
    if (!"APPROVED".equals(status)) {
      if (previous.hasNonNull("approvedAt"))
        require(submitted >= Instant.parse(previous.path("approvedAt").asText()).toEpochMilli()
            && !instance.equals(previous.path("instanceCode").asText())
            && seen.contains(previous.path("instanceCode").asText()), INVALID);
      var notice = mapper.createObjectNode().put("status", status).put("serialNumber", serial)
          .put("instanceCode", instance).put("submittedAt", submittedAt);
      return new Verified(notice, null, null);
    }
    if (previous.hasNonNull("approvedAt")) {
      long saved = Instant.parse(previous.path("approvedAt").asText()).toEpochMilli();
      require(latest.path("end_time").asLong() > saved || previous.path("instanceCode").equals(latest.path("instance_code")),
          "飞书返回了更早的修改审批，请稍后核对");
    }
    var summary = mapper.createObjectNode().put("status", "APPROVED").put("serialNumber", serial)
        .put("instanceCode", latest.path("instance_code").asText())
        .put("approvedAt", Instant.ofEpochMilli(latest.path("end_time").asLong()).toString());
    JsonNode form = latest.path("form");
    if (form.isTextual()) {
      try { form = mapper.readTree(form.textValue()); }
      catch (JsonProcessingException invalid) { throw new ApiException("飞书修改审批表单读取失败，请重试"); }
    }
    require(form != null && form.isArray(), "飞书修改审批缺少表单，请核对原申请");
    BigDecimal total = amount(form, "订单总金额"), payable = amount(form, "应付金额");
    if (total != null && payable != null && total.compareTo(payable) == 0) {
      summary.put("total", total);
    } else summary.putNull("total");
    if (inconsistentSubtotal(form)) summary.put("subtotalMismatch", true);
    return new Verified(summary, original.path("form"), latest.path("form"));
  }

  private static BigDecimal amount(JsonNode form, String name) {
    BigDecimal result = null;
    for (var field : form) {
      if (!name.equals(field.path("name").asText())) continue;
      if (result != null || !"amount".equals(field.path("type").asText())
          || !"CNY".equals(field.path("currency").asText(field.at("/ext/currency").asText()))) return null;
      result = decimal(field.path("value"));
      if (result == null || result.scale() > 2) return null;
    }
    return result;
  }

  private static BigDecimal decimal(JsonNode value) {
    String raw = value.asText("");
    if (!raw.matches("[0-9]{1,12}(\\.[0-9]{1,6})?")) return null;
    return new BigDecimal(raw).stripTrailingZeros();
  }

  private static boolean inconsistentSubtotal(JsonNode form) {
    for (var field : form) {
      if (!"商品清单".equals(field.path("name").asText())) continue;
      for (var line : field.path("value")) {
        BigDecimal qty = null, price = null, subtotal = null;
        for (var cell : line) {
          switch (cell.path("name").asText()) {
            case "数量" -> qty = decimal(cell.path("value"));
            case "单价" -> price = decimal(cell.path("value"));
            case "小计" -> subtotal = decimal(cell.path("value"));
          }
        }
        if (qty != null && price != null && subtotal != null
            && qty.multiply(price).setScale(2, RoundingMode.HALF_UP).compareTo(subtotal) != 0) return true;
      }
    }
    return false;
  }

  /** The native form has no frozen ERP difference or freight allocation. It cannot grant collection rights. */
  static void reconcile(ObjectNode summary, JsonNode shipment, JsonNode order) {
    if (shipment != null && ApprovedCreditExecution.trusted(shipment, order)
        && NativeModificationSync.matchesApplied(summary, shipment.path("executionApproval"))) {
      if (shipment.hasNonNull("externalDifference") || shipment.hasNonNull("syncError"))
        summary.put("applicationStatus", "REVIEW").put("message", "本次修改已同步，聚水潭出现新差异或查询异常，请核对最新订单。");
      else summary.put("applicationStatus", "APPLIED").put("message", "已核对聚水潭并自动更新当前执行内容和应收，实收不变。");
      return;
    }
    boolean matchedExecution = shipment != null && shipment.path("externalReadVerified").booleanValue()
        && !shipment.hasNonNull("syncError") && !shipment.hasNonNull("externalDifference")
        && summary.path("total").isNumber() && ApprovedCreditExecution.trusted(shipment, order)
        && summary.path("total").decimalValue().compareTo(new BigDecimal(shipment.at("/effectiveOrder/total").asText())) == 0;
    // Only a separately recorded freight correction can resolve this exact edit despite cancellation or a stale subtotal.
    if (matchedExecution && sameFreightApproval(summary, shipment.path("executionApproval"))) {
      summary.put("applicationStatus", "MATCHED").put("message", "飞书修改已通过。已按确认的运费更新应收，实收不变，保留聚水潭原发货状态。");
      return;
    }
    StringBuilder message = new StringBuilder("飞书修改已通过。");
    if (shipment != null && Set.of("CANCELLED", "CANCELED").contains(shipment.path("status").asText()))
      message.append("聚水潭原单已取消。");
    else if (shipment != null && (!shipment.path("shipments").isEmpty()
        || !shipment.at("/lastExternalObservation/outbounds").isEmpty()))
      message.append("聚水潭已有出库记录。");
    if (!summary.hasNonNull("total")) message.append("飞书总额和应付金额缺失、币种不符或金额不一致。");
    if (summary.path("subtotalMismatch").asBoolean()) message.append("飞书商品数量乘以单价与小计不一致。");
    if (matchedExecution && "FEISHU_EXTERNAL_CHANGE".equals(shipment.at("/executionApproval/source").asText())
        && !summary.path("subtotalMismatch").asBoolean()
        && !Set.of("CANCELLED", "CANCELED").contains(shipment.path("status").asText())) {
      summary.put("applicationStatus", "MATCHED").put("message", "当前执行金额与飞书修改金额一致，应收依据为独立变更审批。");
      return;
    }
    summary.put("applicationStatus", "REVIEW").put("message", message.append("应收暂未变更，请核对聚水潭订单及变更审批。").toString());
  }

  private static boolean sameFreightApproval(JsonNode summary, JsonNode marker) {
    if (!"FEISHU_NATIVE_FREIGHT".equals(marker.path("source").asText())
        || !"APPROVED".equals(summary.path("status").asText())) return false;
    for (String key : Set.of("instanceCode", "serialNumber", "approvedAt")) {
      var value = marker.path(key);
      if (!value.isTextual() || value.textValue().isBlank() || !value.equals(summary.path(key))) return false;
    }
    return true;
  }
}
