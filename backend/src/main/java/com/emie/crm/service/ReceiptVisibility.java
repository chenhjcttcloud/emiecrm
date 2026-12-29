package com.emie.crm.service;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Per-read projection. A single allocation grants access to its amount, but not to the batch evidence. */
final class ReceiptVisibility {
  private final CrmRepository db;
  private final Set<String> orders;
  private final Map<String, Set<String>> batches = new HashMap<>();
  private Set<String> hiddenDirectUrls;

  ReceiptVisibility(CrmRepository db, Actor actor, Set<String> visibleOrders) {
    this.db = db;
    this.orders = actor.shopRestricted() ? visibleOrders : null;
    if (orders == null || orders.isEmpty()) return;
    for (var row : db.rows("""
        SELECT id,JSON_EXTRACT(payload,'$.allocations[*].orderId') AS order_ids,
          JSON_LENGTH(payload,'$.allocations') AS allocation_count FROM feishu_receipt_approvals
        """)) {
      var ids = db.parse(Objects.toString(row.get("order_ids"), null));
      if (!ids.isArray() || ids.isEmpty() || ids.size() != ((Number) row.get("allocation_count")).intValue()) continue;
      var members = new HashSet<String>();
      for (var id : ids) members.add(id.asText(""));
      if (orders.containsAll(members)) batches.put(row.get("id").toString(), members);
    }
  }

  boolean batchVisible(JsonNode receipt) {
    String id = receipt.path("approvalId").asText("");
    return orders == null || id.isBlank() || batches.getOrDefault(id, Set.of()).contains(receipt.path("order").asText());
  }

  // Direct bookings have no approval id. Protect a common voucher when another direct
  // booking references it on an inaccessible order, including rows predating shop scope.
  boolean voucherVisible(JsonNode receipt, String url) {
    if (orders == null) return true;
    if (!receipt.path("approvalId").asText("").isBlank()) return batchVisible(receipt);
    if (hiddenDirectUrls == null) {
      hiddenDirectUrls = new HashSet<>();
      for (var row : db.rows("""
          SELECT payload FROM receipts WHERE JSON_LENGTH(payload,'$.attachments')>0
          UNION ALL SELECT payload FROM legacy_history_receipts WHERE JSON_LENGTH(payload,'$.attachments')>0
          """)) {
        var other = db.parse(row.get("payload").toString());
        if (!other.path("approvalId").asText("").isBlank() || orders.contains(other.path("order").asText())) continue;
        for (var image : other.path("attachments")) hiddenDirectUrls.add(image.path("url").asText());
      }
    }
    return !hiddenDirectUrls.contains(url);
  }

  /** Only call on a display copy. The posted ledger and backup keep the exact originals. */
  ObjectNode project(ObjectNode view) {
    if (orders == null) return view;
    if (!batchVisible(view)) {
      if (!view.path("attachments").isEmpty()) view.put("voucherRestricted", true);
      view.remove(List.of("attachments", "approvalId", "instanceCode", "receiptCategory", "paymentLineNo", "note"));
    } else if (view.path("attachments").isArray()) {
      var images = view.withArray("attachments");
      int before = images.size();
      images.removeIf(image -> !voucherVisible(view, image.path("url").asText()));
      if (images.size() != before) view.put("voucherRestricted", true);
    }
    return view;
  }
}
