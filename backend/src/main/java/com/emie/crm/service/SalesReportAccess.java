package com.emie.crm.service;

import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Only orders in the report's authorized snapshot can establish a shop association. */
final class SalesReportAccess {
  private SalesReportAccess() {}

  static boolean receiptVisible(Actor actor, JsonNode receipt, Set<String> hiddenIds, Map<String, JsonNode> visibleOrders) {
    String orderId = receipt.path("order").asText("");
    // Company reports retain unlinked history. Scoped users need a positive match.
    return actor.shopRestricted() ? !orderId.isBlank() && visibleOrders.containsKey(orderId) : !hiddenIds.contains(orderId);
  }

  static String customerId(JsonNode record, Map<String, String> uniqueNames) {
    String id = record.path("customerId").asText();
    return id.isBlank() ? uniqueNames.getOrDefault(record.path("customer").asText(), "") : id;
  }

  static void limitCustomers(Actor actor, Collection<JsonNode> visibleOrders,
                             Map<String, JsonNode> customers, Map<String, String> uniqueNames) {
    if (!actor.shopRestricted() && actor.permissions().contains("business.read")) return;
    // Resolve names before pruning. A duplicate across two shops is still ambiguous.
    var ids = new HashSet<String>();
    for (var order : visibleOrders) ids.add(customerId(order, uniqueNames));
    ids.remove("");
    customers.keySet().retainAll(ids);
    uniqueNames.values().retainAll(ids);
  }
}
