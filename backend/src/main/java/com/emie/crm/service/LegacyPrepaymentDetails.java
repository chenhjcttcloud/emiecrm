package com.emie.crm.service;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;

/** Display-only source records. An imported record never becomes an order or a receipt. */
final class LegacyPrepaymentDetails {
  private static final String FILES = "/api/legacy/history/prepayments/files/";
  private static final String SELECT = """
      SELECT s.record_id, s.order_number, s.payload, a.id AS archive_id
      FROM legacy_prepayment_sources s LEFT JOIN legacy_history_records a
        ON a.table_id='legacy_advance_20261214' AND a.table_name='旧CRM预收款核对'
        AND a.record_id=s.record_id
      """;

  private LegacyPrepaymentDetails() {}

  static void attach(CrmRepository db, JsonNode state, Actor actor, List<ObjectNode> visible) {
    var sources = db.rows(SELECT);
    if (sources.isEmpty()) return;
    Map<String, ObjectNode> archived = new HashMap<>();
    for (var row : visible) archived.put(row.path("id").asText(), row);
    Map<String, JsonNode> nativeOrders = new HashMap<>();
    Set<String> ambiguous = new HashSet<>();
    for (var order : state.path("orders")) {
      String appId = order.at("/legacySource/appRecordId").asText("");
      if (!appId.isEmpty() && nativeOrders.put(appId, order) != null) ambiguous.add(appId);
    }
    for (var source : sources) {
      var data = db.parse(source.get("payload").toString());
      String id = data.path("recordId").asText("");
      String number = data.path("orderNumber").asText("");
      String archiveId = data.path("archiveId").textValue();
      if (archiveId == null || !id.matches("[0-9]{1,128}") || !id.equals(source.get("record_id"))
          || number.isBlank() || !number.equals(source.get("order_number"))
          || !"已批准".equals(data.path("status").textValue())) continue;

      ObjectNode row;
      if (archiveId.isEmpty()) {
        // One historical order already has a CRM id and an issued number. Its
        // original advance and the native merchandise total are distinct fields.
        var order = nativeOrders.get(id);
        if (order == null || ambiguous.contains(id) || source.get("archive_id") != null
            || !LegacyHistoryViews.historical(order) || order.hasNonNull("deletedAt")
            || !"预收款订单".equals(order.path("type").textValue()) || !OrderNumbers.aliases(order).contains(number)
            || !TaxOrderAccess.visible(order, actor)) continue;
        row = db.object().put("id", LegacyPrepayments.PREFIX + "original-" + id)
            .put("nativeOrderId", order.path("id").asText()).put("orderNumber", OrderNumbers.display(order))
            .put("type", "预收款订单").put("archiveOnly", true);
        visible.add(row);
      } else {
        row = archived.get(LegacyPrepayments.PREFIX + archiveId);
        if (row == null || !archiveId.equals(source.get("archive_id"))
            || !number.equals(row.path("orderNumber").textValue())) continue;
      }
      row.put("sourceNumber", number);
      copyScalars(data, row, "owner", "customer", "note", "method", "total", "status", "collectionStatus", "created", "updated");
      var original = data.path("originalRecord");
      amount(row, "orderTotal", original.path("package_24cc4e__c__rollup_aadhz2aqm5ykg8cc"));
      amount(row, "collectedTotal", original.path("package_24cc4e__c__rollup_aadh7tfoluqca0a6"));
      var items = row.putArray("items");
      for (var item : data.path("items"))
        copyScalars(item, items.addObject(), "name", "sku", "code", "model", "qty", "price", "total");
      var payments = row.putArray("paymentDetails");
      for (var payment : data.path("paymentDetails"))
        copyScalars(payment, payments.addObject(), "method", "receiptDate", "amount", "note");
      var files = row.putArray("attachments");
      for (var file : data.path("attachments")) {
        var attachment = files.addObject();
        copyScalars(file, attachment, "name", "type", "size", "sha256");
        attachment.put("url", FILES + id + "/" + files.size());
      }
    }
  }

  private static void copyScalars(JsonNode source, ObjectNode result, String... fields) {
    for (String key : fields) {
      JsonNode value = source.path(key);
      if (value.isValueNode()) result.set(key, value);
    }
  }

  private static void amount(ObjectNode row, String field, JsonNode value) {
    if (value.isNumber()) row.set(field, value);
    else row.putNull(field);
  }

  // Resolve the URL against the same filtered projection as the list. Never
  // grant access based on a matching filename, shared image hash or signer.
  static AssetService.Asset image(CrmRepository db, List<ObjectNode> visible, String id, int line) {
    String url = FILES + id + "/" + line;
    for (var row : visible) {
      var file = row.path("attachments").path(line - 1);
      if (!url.equals(file.path("url").textValue())) continue;
      String type = file.path("type").asText("");
      if (!type.equals("image/png") && !type.equals("image/jpeg")) break;
      var bytes = db.rows("""
          SELECT content FROM legacy_prepayment_files
          WHERE record_id=? AND line_no=? AND OCTET_LENGTH(content)=? AND SHA2(content,256)=?
          """, id, line, file.path("size").asLong(), file.path("sha256").asText());
      if (bytes.size() == 1) return new AssetService.Asset(type, (byte[]) bytes.getFirst().get("content"));
      break;
    }
    throw new ApiException(404, "原图不存在");
  }
}
