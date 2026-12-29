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

/** Receipt authority requires a matching, archived approval or creator confirmation. */
final class ApprovedCreditExecution {
  private static final List<String> CONTRACT = List.of("id", "type", "customerId", "customer", "owner",
      "total", "items", "freight", "freightMode", "freeAmount", "approvalDraft", "note");
  private static final List<String> AMOUNTS = List.of("total", "freight", "freeAmount");

  private ApprovedCreditExecution() {}

  /** Cash, bookkeeping summaries and display timestamps never change an approved contract's identity. */
  static String executionHash(JsonNode execution) {
    return contractHash(execution, false);
  }

  private static String contractHash(JsonNode execution, boolean excludeAmounts) {
    var contract = JsonNodeFactory.instance.objectNode();
    for (String key : CONTRACT)
      if (execution.has(key) && !(excludeAmounts && AMOUNTS.contains(key))) contract.set(key, execution.path(key));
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
    if (shipment == null || order == null) return false;
    boolean confirmation = JushuitanConfirmation.confirmed(shipment);
    if (!confirmation && !shipment.path("creditFulfillment").asBoolean()) return false;
    var execution = shipment.path("effectiveOrder"); var approval = shipment.path("executionApproval");
    String orderId = order.path("id").asText();
    boolean nativeFreight = "FEISHU_NATIVE_FREIGHT".equals(approval.path("source").asText());
    boolean nativeEdit = NativeModificationSync.SOURCE.equals(approval.path("source").asText());
    if (!execution.isObject() || orderId.isBlank() || !orderId.equals(execution.path("id").asText())
        || !orderId.equals(approval.path("orderId").asText())
        || !order.path("customerId").equals(execution.path("customerId"))
        || !order.path("type").equals(execution.path("type"))
        || (!confirmation && !nativeFreight && !nativeEdit && !"FEISHU_EXTERNAL_CHANGE".equals(approval.path("source").asText()))
        || (!confirmation && !"APPROVED".equals(approval.path("status").asText()))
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
    for (String key : List.of("id", "changeId", "appliedAt"))
      if (!approval.path(key).isTextual() || approval.path(key).asText().isBlank()) return false;
    if (confirmation) return JushuitanConfirmation.trusted(shipment, order, approval);
    if (!approval.path("instanceCode").isTextual() || approval.path("instanceCode").asText().isBlank()) return false;
    if (nativeFreight) return trustedNativeFreight(shipment, order, execution, approval);
    if (nativeEdit) return trustedNativeEdit(shipment, order, approval);
    for (var change : shipment.path("externalChanges")) {
      if (!approval.path("changeId").equals(change.path("id")) || !"CONFIRMED".equals(change.path("status").asText())) continue;
      var history = change.path("approval");
      if (!"FEISHU_EXTERNAL_CHANGE".equals(history.path("source").asText("FEISHU_EXTERNAL_CHANGE"))) return false;
      if ("APPROVED".equals(history.path("status").asText())
          && approval.path("id").equals(history.path("id"))
          && approval.path("instanceCode").equals(history.path("instanceCode"))
          && approval.path("appliedAt").equals(history.path("appliedAt"))) return true;
    }
    return false;
  }

  private static boolean trustedNativeEdit(JsonNode shipment, JsonNode order, JsonNode approval) {
    for (String key : List.of("serialNumber", "originalInstanceCode", "originalApprovalUuid", "approvedAt", "fingerprint"))
      if (!approval.path(key).isTextual() || approval.path(key).asText().isBlank()) return false;
    if (!"APPLIED".equals(approval.path("applicationStatus").asText())
        || !order.path("id").equals(shipment.path("orderId"))
        || !approval.path("originalApprovalUuid").equals(shipment.path("approvalUuid"))
        || approval.path("originalInstanceCode").equals(approval.path("instanceCode"))
        || !JushuitanCreditPushPolicy.optedIn(order)
        || !JushuitanCreditPushPolicy.sameApprovedContents(shipment.path("snapshot"), order)) return false;
    JsonNode found = null;
    for (var change : shipment.path("externalChanges")) {
      if (!approval.path("changeId").equals(change.path("id"))) continue;
      if (found != null) return false;
      found = change;
    }
    if (found == null || !"CONTENT".equals(found.path("kind").asText()) || !approval.path("total").isNumber()
        || approval.path("subtotalMismatch").asBoolean() || !"CONFIRMED".equals(found.path("status").asText()) || found.hasNonNull("supersededBy")
        || !approval.equals(found.path("approval")) || !approval.path("fingerprint").equals(found.path("fingerprint"))
        || !approval.path("appliedAt").equals(found.path("confirmedAt"))) return false;
    try {
      var execution = shipment.path("effectiveOrder");
      if (approval.path("total").decimalValue().compareTo(new BigDecimal(execution.path("total").asText())) != 0) return false;
      for (var pair : Map.of("pay_amount", "total", "freight", "freight", "free_amount", "freeAmount").entrySet())
        if (new BigDecimal(found.path("after").path(pair.getKey()).asText()).compareTo(
            new BigDecimal(execution.path(pair.getValue()).asText())) != 0) return false;
      return true;
    } catch (NumberFormatException invalid) { return false; }
  }

  /** Only an archived, manually confirmed freight adjustment can authorize this execution. */
  private static boolean trustedNativeFreight(JsonNode shipment, JsonNode order, JsonNode execution, JsonNode approval) {
    // Compare the full non-financial contract with the frozen order. Later edits of display names
    // or notes must not reduce a customer's collectible total after payments have been booked.
    var snapshot = shipment.path("snapshot");
    if (!snapshot.isObject() || !snapshot.at("/approvalDraft/creditFulfillment").booleanValue()) return false;
    for (String key : List.of("id", "type", "customerId", "owner", "items", "total", "approvalDraft"))
      if (!snapshot.hasNonNull(key) || !canonical(snapshot.path(key)).equals(canonical(order.path(key)))) return false;
    for (String key : List.of("serialNumber", "originalInstanceCode", "originalApprovalUuid", "approvedAt", "confirmedBy", "fingerprint"))
      if (!approval.path(key).isTextual() || approval.path(key).asText().isBlank()) return false;
    if (!"APPLIED".equals(approval.path("applicationStatus").asText())
        || !approval.path("originalApprovalUuid").equals(shipment.path("approvalUuid"))
        || approval.path("originalInstanceCode").equals(approval.path("instanceCode"))
        || !order.path("id").equals(shipment.path("orderId")) || !"销售订单".equals(order.path("type").asText())
        || !order.path("items").isArray() || order.path("items").isEmpty()
        || !contractHash(snapshot, true).equals(contractHash(execution, true))) return false;

    if (!shipment.path("externalChanges").isArray()) return false;
    JsonNode change = null;
    for (var entry : shipment.path("externalChanges")) {
      if (!approval.path("changeId").equals(entry.path("id"))) continue;
      if (change != null) return false;
      change = entry;
    }
    if (change == null || !"CONFIRMED".equals(change.path("status").asText()) || change.hasNonNull("supersededBy")
        || !"FREIGHT_ONLY".equals(change.path("scope").asText()) || !approval.equals(change.path("approval"))
        || !approval.path("confirmedBy").equals(change.path("confirmedBy"))
        || !approval.path("fingerprint").equals(change.path("fingerprint"))) return false;
    var before = change.path("before"); var after = change.path("after");
    if (!before.path("items").isArray() || before.path("items").isEmpty() || !before.path("items").equals(after.path("items"))
        || !before.path("wms_co_id").asText().matches("[1-9][0-9]{0,18}")
        || !before.path("wms_co_id").equals(after.path("wms_co_id"))) return false;
    try {
      var original = new BigDecimal(order.path("total").asText());
      var total = new BigDecimal(execution.path("total").asText());
      var freight = new BigDecimal(execution.path("freight").asText());
      return original.signum() > 0 && freight.signum() > 0 && total.subtract(freight).compareTo(original) == 0
          && new BigDecimal(snapshot.path("freight").asText("0")).signum() == 0
          && new BigDecimal(snapshot.path("freeAmount").asText("0")).signum() == 0
          && new BigDecimal(order.path("freight").asText("0")).signum() == 0
          && new BigDecimal(order.path("freeAmount").asText("0")).signum() == 0
          && new BigDecimal(execution.path("freeAmount").asText()).signum() == 0
          && new BigDecimal(before.path("pay_amount").asText()).compareTo(original) == 0
          && new BigDecimal(after.path("pay_amount").asText()).compareTo(total) == 0
          && new BigDecimal(before.path("freight").asText()).signum() == 0
          && new BigDecimal(after.path("freight").asText()).compareTo(freight) == 0
          && new BigDecimal(before.path("free_amount").asText()).signum() == 0
          && new BigDecimal(after.path("free_amount").asText()).signum() == 0;
    } catch (NumberFormatException invalid) { return false; }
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
