package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** A changed credit contract is collectible only after its matching native approval was applied. */
final class ApprovedCreditExecution {
  private static final List<String> CONTRACT = List.of("id", "type", "customerId", "customer", "owner",
      "total", "items", "freight", "freeAmount", "approvalDraft", "note");

  private ApprovedCreditExecution() {}

  /** Cash, bookkeeping summaries and display timestamps never change an approved contract's identity. */
  static String executionHash(JsonNode execution) {
    var contract = JsonNodeFactory.instance.objectNode();
    for (String key : CONTRACT) if (execution.has(key)) contract.set(key, execution.path(key));
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(canonical(contract).toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }

  private static JsonNode canonical(JsonNode value) {
    if (value.isObject()) {
      var keys = new TreeMap<String, JsonNode>();
      value.fields().forEachRemaining(entry -> keys.put(entry.getKey(), entry.getValue()));
      var result = JsonNodeFactory.instance.objectNode();
      keys.forEach((key, child) -> result.set(key, canonical(child)));
      return result;
    }
    if (value.isArray()) {
      var result = JsonNodeFactory.instance.arrayNode();
      value.forEach(child -> result.add(canonical(child))); return result;
    }
    if (value.isNumber()) return JsonNodeFactory.instance.numberNode(value.decimalValue().stripTrailingZeros());
    return value;
  }

  static boolean trusted(JsonNode shipment, JsonNode order) {
    if (shipment == null || order == null || !shipment.path("creditFulfillment").asBoolean()) return false;
    var execution = shipment.path("effectiveOrder"); var approval = shipment.path("executionApproval");
    String orderId = order.path("id").asText();
    if (!execution.isObject() || orderId.isBlank() || !orderId.equals(execution.path("id").asText())
        || !orderId.equals(approval.path("orderId").asText())
        || !order.path("customerId").equals(execution.path("customerId"))
        || !order.path("type").equals(execution.path("type"))
        || !"FEISHU_EXTERNAL_CHANGE".equals(approval.path("source").asText())
        || !"APPROVED".equals(approval.path("status").asText())
        || !executionHash(execution).equals(approval.path("executionHash").asText())) return false;
    try {
      BigDecimal total = new BigDecimal(execution.path("total").asText());
      if (total.signum() <= 0 || total.stripTrailingZeros().scale() > 2
          || total.compareTo(new BigDecimal("999999999999.99")) > 0) return false;
      for (String key : List.of("freight", "freeAmount")) {
        var amount = new BigDecimal(execution.path(key).asText("0"));
        if (amount.signum() < 0 || amount.stripTrailingZeros().scale() > 2
            || amount.compareTo(new BigDecimal("999999999999.99")) > 0) return false;
      }
    } catch (NumberFormatException invalid) { return false; }
    for (String key : List.of("id", "changeId", "instanceCode", "appliedAt"))
      if (!approval.path(key).isTextual() || approval.path(key).asText().isBlank()) return false;
    for (var change : shipment.path("externalChanges")) {
      if (!approval.path("changeId").equals(change.path("id")) || !"CONFIRMED".equals(change.path("status").asText())) continue;
      var history = change.path("approval");
      if ("APPROVED".equals(history.path("status").asText())
          && approval.path("id").equals(history.path("id"))
          && approval.path("instanceCode").equals(history.path("instanceCode"))
          && approval.path("appliedAt").equals(history.path("appliedAt"))) return true;
    }
    return false;
  }

  static JsonNode effective(JsonNode shipment, JsonNode order) {
    return trusted(shipment, order) ? shipment.path("effectiveOrder") : order;
  }

  /** One bounded read per business save, rather than one query for every historical order. */
  static Map<String, BigDecimal> receiptTotals(CrmRepository db, Map<String, JsonNode> orders) {
    var result = new HashMap<String, BigDecimal>();
    for (var row : db.rows("SELECT payload FROM jst_shipments")) {
      if (row.get("payload") == null) continue;
      var shipment = db.parse(row.get("payload").toString());
      var order = orders.get(shipment.path("orderId").asText());
      if (trusted(shipment, order)) result.put(order.path("id").asText(), new BigDecimal(shipment.path("effectiveOrder").path("total").asText()));
    }
    return result;
  }
}
