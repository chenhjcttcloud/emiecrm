package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** Display projections only. Financial posting always reads the native receipts table. */
final class LegacyHistoryViews {
  private LegacyHistoryViews() {}

  static boolean historical(JsonNode order) {
    return order != null && "legacy-feishu-crm".equals(order.path("legacySource").path("system").asText());
  }

  static boolean reportingExcluded(JsonNode order) {
    return historical(order) && order.path("legacySource").path("reportingExcluded").asBoolean();
  }

  static boolean reportable(JsonNode order) {
    return !reportingExcluded(order) && ("已批准".equals(order.path("status").asText()) || historical(order));
  }

  static List<JsonNode> receipts(CrmRepository db) {
    var receipts = new ArrayList<JsonNode>(db.documents("receipts", false, 0));
    receipts.addAll(LegacyHistoryPolicy.historyReceipts(db));
    return receipts;
  }
}
