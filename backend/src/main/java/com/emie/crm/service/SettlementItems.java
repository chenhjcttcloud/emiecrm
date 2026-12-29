package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.math.BigDecimal;
import java.util.*;

/** Read-only projection. Never turn ERP quantities into priced CRM order lines. */
final class SettlementItems {
  private SettlementItems() {}

  static Map<String, ArrayNode> load(CrmRepository db, String environment, Actor actor, Collection<JsonNode> orders) {
    var ids = new LinkedHashSet<String>();
    for (var order : orders) {
      if (JushuitanDocumentService.isSettlement(order) && actor.scope().allowsOrder(order)
          && environment.equals(order.at("/settlement/environment").asText(environment)))
        ids.add(order.path("id").asText());
    }
    var result = new HashMap<String, ArrayNode>();
    if (ids.isEmpty()) return result;
    var arguments = new ArrayList<String>();
    arguments.add(environment);
    arguments.addAll(ids);
    var denied = new HashSet<String>();
    String sql = """
        SELECT order_id,shop_id,so_id,o_id,sale_metadata FROM jst_document_sales
        WHERE environment=? AND order_id IN (%s) ORDER BY order_id,shop_id,o_id
        """.formatted(String.join(",", Collections.nCopies(ids.size(), "?")));
    for (var row : db.rows(sql, arguments.toArray())) {
      String id = row.get("order_id").toString();
      if (!actor.scope().allows(environment, Objects.toString(row.get("shop_id"), ""))) {
        denied.add(id);
        continue;
      }
      if (row.get("sale_metadata") == null) continue;
      var sale = db.parse(row.get("sale_metadata").toString());
      if (!sale.path("items").isArray()) continue;
      String number = Objects.toString(row.get("so_id"), "");
      if (number.isBlank()) number = Objects.toString(row.get("o_id"), "");
      for (var item : sale.path("items")) {
        String name = item.path("name").asText(""), sku = item.path("sku").asText("");
        String qty = item.path("quantity").asText("");
        if ((name.isBlank() && sku.isBlank()) || !qty.matches("[0-9]{1,20}([.][0-9]{1,6})?")) continue;
        var quantity = new BigDecimal(qty);
        if (quantity.signum() <= 0) continue;
        result.computeIfAbsent(id, key -> db.array()).addObject()
            .put("name", name.isBlank() ? sku : name).put("sku", sku)
            .put("qty", quantity.stripTrailingZeros().toPlainString())
            .put("soId", number).put("shippedOn", sale.path("shippedOn").asText(""));
      }
    }
    denied.forEach(result::remove);
    return result;
  }
}
