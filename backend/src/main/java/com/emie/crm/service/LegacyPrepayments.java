package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Read-only rows from the old CRM. Only their access assignments share a table with live orders. */
final class LegacyPrepayments {
  static final String PREFIX = "legacy-prepayment-";
  static final String SELECT = """
      SELECT id, record_id, payload FROM legacy_history_records
      WHERE table_name='旧CRM预收款核对' AND table_id='legacy_advance_20261214' ORDER BY record_id
      """;

  private LegacyPrepayments() {}

  static List<ObjectNode> read(CrmRepository db, JsonNode state) {
    var records = db.rows(SELECT);
    if (records.isEmpty()) return List.of();

    // Include hidden and deleted orders. An archive copy must never bypass a business
    // order's more restrictive visibility, even if it has since been renumbered.
    var numbers = new HashSet<String>();
    var appIds = new HashSet<String>();
    for (var order : state.path("orders")) {
      numbers.add(order.path("id").asText(""));
      numbers.add(OrderNumbers.display(order));
      numbers.addAll(OrderNumbers.aliases(order));
      appIds.add(order.at("/legacySource/appRecordId").asText(""));
    }
    var results = new ArrayList<ObjectNode>();
    for (var record : records) {
      var payload = db.parse(record.get("payload").toString());
      var values = payload.path("values");
      var number = values.path("订单编号").asText("").strip();
      String id = PREFIX + record.get("id");
      if (!payload.path("archiveOnly").isBoolean() || !payload.path("archiveOnly").booleanValue()
          || !"NONE".equals(payload.path("postingEffect").asText())
          || !payload.path("targetId").asText("").isBlank()
          || !"已批准".equals(values.path("审批状态").asText())
          || number.isEmpty() || numbers.contains(id) || appIds.contains(record.get("record_id").toString())
          || !numbers.add(number)) continue;

      // Allowlist display fields. Unknown payment status and missing amounts are not zeroes.
      var row = db.object().put("id", id).put("archiveOnly", true).put("orderNumber", number)
          .put("type", "预收款订单").put("owner", values.path("签单人").asText(""))
          .put("customer", values.path("客户名称").asText(""))
          .put("status", values.path("审批状态").asText())
          .put("collectionStatus", values.path("回款状态").asText(""))
          .put("created", values.path("创建时间").asText(""));
      var amount = values.path("预收款金额");
      if (amount.isNumber()) row.put("total", amount.decimalValue());
      else row.putNull("total");
      results.add(row);
    }
    return results;
  }
}
