package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Server-owned provenance and action gates. Imported receipts never participate in live credit. */
public final class LegacyHistoryPolicy {
  public static final String SYSTEM = "legacy-feishu-crm";
  public static final String POLICY_SELECT = "SELECT order_id,payload FROM legacy_history_order_policy";
  private static final List<String> CONTRACT = List.of("id", "orderNumber", "type", "customerId", "owner",
      "items", "total", "created", "paymentDetails", "legacySource", "taxDeclaration", "source", "deletedAt");
  private LegacyHistoryPolicy() {}

  public static boolean imported(JsonNode order) {
    return order != null && SYSTEM.equals(order.path("legacySource").path("system").asText());
  }

  public static boolean completed(JsonNode order) {
    return imported(order) && order.path("legacySource").path("workflowCompleted").isBoolean()
        && order.path("legacySource").path("workflowCompleted").booleanValue();
  }

  public static ObjectNode policy(CrmRepository db, String id) {
    var rows = db.rows(POLICY_SELECT + " WHERE order_id=?", id);
    return rows.isEmpty() ? null : (ObjectNode) db.parse(rows.getFirst().get("payload").toString());
  }

  private static void requireOpen(JsonNode order) {
    require(!completed(order), "历史订单流程已完成，仅供查阅，不能继续审批、收款或发货");
  }

  private static ObjectNode openContract(CrmRepository db, JsonNode order) {
    requireOpen(order);
    ObjectNode policy = policy(db, order.path("id").asText());
    require(policy != null, "历史订单缺少来源核对记录，不能流转");
    require(contractMatches(order, policy.path("baseline")), "历史订单合同或来源已变化，请重新核对");
    return policy;
  }

  private static boolean approvalReady(JsonNode policy) {
    return policy.path("approvalReady").asBoolean() && !hasBlockingIssues(policy.path("issues"));
  }

  public static void requireApprovalReady(CrmRepository db, JsonNode order) {
    if (!imported(order)) return;
    require(approvalReady(openContract(db, order)) && validFinancialContract(order),
        "历史订单须先核实客户、商品、金额及独立来源，再发起真实审批");
  }

  // An archived product can identify a receivable without being a currently shippable ERP SKU.
  private static boolean canCollectWithHistoricalProducts(JsonNode order, JsonNode policy) {
    var source = order.path("legacySource");
    var issues = policy.path("issues");
    if (!issues.isArray() || issues.isEmpty()) return false;
    for (var issue : issues) {
      String code = issue.isTextual() ? issue.asText() : issue.path("code").asText();
      if (!"productUnverified".equals(code)) return false;
    }
    return "已批准".equals(policy.path("baseline").path("status").asText())
        && "已批准".equals(source.path("originalAppApprovalStatus").asText())
        && "待回款".equals(source.path("originalCollectionStatus").asText())
        && BooleanNode.FALSE.equals(source.path("workflowCompleted"))
        && !policy.path("workflowCompleted").asBoolean() && !source.path("reportingExcluded").asBoolean()
        && !order.path("customerId").asText("").isBlank()
        && decimal(order.path("paid")).compareTo(decimal(order.path("total"))) < 0
        && decimal(source.path("paidBaseline")).compareTo(decimal(policy.path("baselinePaid"))) == 0;
  }

  public static void requireReceiptReady(CrmRepository db, JsonNode order) {
    if (!imported(order)) return;
    requireReceiptTerms(order, openContract(db, order));
  }

  private static void requireReceiptTerms(JsonNode order, JsonNode policy) {
    require("已批准".equals(order.path("status").asText()), "历史订单须通过真实审批后才能登记新增收款");
    require((approvalReady(policy) || canCollectWithHistoricalProducts(order, policy)) && validFinancialContract(order),
        "历史订单 " + order.path("orderNumber").asText() + " 暂不能收款，请核对原审批和回款状态、客户、商品明细、金额及来源");
    require(decimal(order.path("paid")).compareTo(decimal(policy.path("baselinePaid"))) >= 0,
        "历史已收基线不能减少或重放");
  }

  public static void requireShipmentReady(CrmRepository db, JsonNode order) {
    requireApprovalReady(db, order);
    if (!imported(order)) return;
    ObjectNode policy = policy(db, order.path("id").asText());
    require(policy.path("shipmentVerified").asBoolean()
        && policy.path("independentOrderConfirmed").asBoolean()
        && policy.path("noPreviousShipmentConfirmed").asBoolean()
        && policy.path("noExistingErpOrderConfirmed").asBoolean(),
        "历史订单尚未核实原ERP单及已发数量，不能再次推单或发货");
  }

  public static boolean contractMatches(JsonNode order, JsonNode baseline) {
    if (!order.isObject() || !baseline.isObject()) return false;
    for (String field : CONTRACT) if (!same(order.path(field), baseline.path(field))) return false;
    return true;
  }

  public static boolean same(JsonNode left, JsonNode right) {
    return left.equals((a, b) -> a.isNumber() && b.isNumber()
        ? a.decimalValue().compareTo(b.decimalValue()) : a.equals(b) ? 0 : 1, right);
  }

  public static BigDecimal decimal(JsonNode value) {
    String raw = value.asText();
    require(raw.length() <= 40 && raw.matches("[0-9]+(?:\\.[0-9]+)?"), "历史订单金额待核实");
    return new BigDecimal(raw);
  }

  public static boolean validFinancialContract(JsonNode order) {
    try {
      BigDecimal total = decimal(order.path("total")), paid = decimal(order.path("paid"));
      if (total.stripTrailingZeros().scale() > 2 || paid.stripTrailingZeros().scale() > 2
          || total.compareTo(new BigDecimal("999999999999.99")) > 0 || paid.compareTo(total) > 0) return false;
      boolean prepayment = "预收款订单".equals(order.path("type").asText());
      if (!order.path("items").isArray() || (!prepayment && order.path("items").isEmpty())) return false;
      BigDecimal sum = BigDecimal.ZERO;
      for (var line : order.path("items")) {
        BigDecimal qty = decimal(line.path("qty")), price = decimal(line.path("price"));
        if (line.path("product").asText().isBlank() || qty.signum() <= 0
            || qty.stripTrailingZeros().scale() > 6 || qty.compareTo(new BigDecimal("1000000000")) > 0
            || price.stripTrailingZeros().scale() > 6
            || price.compareTo(new BigDecimal("999999999999.99")) > 0) return false;
        sum = sum.add(qty.multiply(price));
      }
      return prepayment || sum.setScale(2, java.math.RoundingMode.HALF_UP).compareTo(total) == 0;
    } catch (RuntimeException invalid) { return false; }
  }

  public static String issueCode(JsonNode issue) {
    return issue.isTextual() ? issue.asText() : issue.path("code").asText(issue.path("message").asText());
  }

  public static boolean hasBlockingIssues(JsonNode issues) {
    for (var issue : issues) {
      String code = issueCode(issue).toUpperCase(Locale.ROOT);
      if (code.contains("SHIPMENT") || code.contains("ERP_UNKNOWN") || code.contains("ERP_UNVERIFIED")
          || code.contains("APPROVAL_MISSING") || code.contains("HISTORICAL_APPROVAL")) continue;
      return true;
    }
    return false;
  }

  /** Returns unchanged imported contracts that may retain source precision/overpayments for viewing. */
  public static Set<String> protectStateSave(CrmRepository db, JsonNode old, JsonNode next) {
    return protectStateSave(db, old, next, false);
  }

  static Set<String> protectStateSave(CrmRepository db, JsonNode old, JsonNode next, boolean allowReceipts) {
    Map<String, JsonNode> before = index(old.path("orders")), after = index(next.path("orders"));
    Map<String, JsonNode> policies = new HashMap<>();
    for (var row : db.rows(POLICY_SELECT)) policies.put(row.get("order_id").toString(), db.parse(row.get("payload").toString()));
    for (var order : next.path("orders"))
      require(!imported(order) || policies.containsKey(order.path("id").asText()), "历史来源只能通过专用迁移写入");
    Set<String> unchanged = new HashSet<>();
    for (var entry : policies.entrySet()) {
      String id = entry.getKey(); JsonNode previous = before.get(id), order = after.get(id), policy = entry.getValue();
      require(previous != null && order != null, "历史来源订单不能移除或通过恢复覆盖");
      require(contractMatches(previous, policy.path("baseline")) && contractMatches(order, policy.path("baseline")),
          "历史来源、合同及已收基线只能通过专用核对入口维护");
      boolean sameStatus = same(previous.path("status"), order.path("status"));
      if (sameStatus && same(previous.path("paid"), order.path("paid"))) {
        unchanged.add(id); continue;
      }
      // Check the locked order before adding the payment. Keep it in the normal receipt ledger path.
      if (allowReceipts && sameStatus && "已批准".equals(previous.path("status").asText())
          && decimal(order.path("paid")).compareTo(decimal(previous.path("paid"))) > 0) {
        requireOpen(previous);
        requireReceiptTerms(previous, policy);
        require(validFinancialContract(order), "历史订单本次收款金额无效或超过未收金额");
        continue;
      }
      requireApprovalReady(db, order);
      require(decimal(order.path("paid")).compareTo(decimal(policy.path("baselinePaid"))) >= 0,
          "不能减少历史已收基线");
    }
    return unchanged;
  }

  private static Map<String, JsonNode> index(JsonNode records) {
    Map<String, JsonNode> result = new HashMap<>();
    records.forEach(record -> result.put(record.path("id").asText(), record)); return result;
  }

  public static List<JsonNode> historyReceipts(CrmRepository db) {
    return db.rows("SELECT payload FROM legacy_history_receipts ORDER BY id").stream()
        .map(row -> db.parse(row.get("payload").toString())).toList();
  }

  public static JsonNode backup(CrmRepository db) {
    // Raw history is preserved by MySQL backups. A business JSON restore must refer to the
    // same server archive, rather than downloading/reposting its entire 100+ MiB payload.
    var result = db.object().put("version", 2).put("mode", "server-archive-manifest").put("rawRecordsIncluded", false);
    var tables = result.putArray("tables"); var batches = result.putArray("batches");
    String[][] definitions = {
        {"legacy_history_batches", "source_sha256,input_sha256", "source_sha256"},
        {"legacy_history_records", "id,base_token,table_id,record_id,table_name", "id"},
        {"legacy_history_receipts", "id,base_token,table_id,record_id", "id"},
        {"legacy_history_order_policy", "order_id", "order_id"}
    };
    for (var definition : definitions) {
      var rows = db.rows("SELECT " + definition[1] + ",SHA2(payload,256) AS payload_sha256 FROM "
          + definition[0] + " ORDER BY " + definition[2]);
      MessageDigest digest = sha256();
      for (var row : rows) {
        for (String key : definition[1].split(",")) {
          require(row.get(key) != null, "历史归档身份字段缺失，不能生成恢复清单");
          hashValue(digest, row.get(key).toString());
        }
        String payloadHash = Objects.toString(row.get("payload_sha256"), "");
        require(payloadHash.matches("[a-fA-F0-9]{64}"), "历史归档内容校验值无效");
        hashValue(digest, payloadHash.toLowerCase(Locale.ROOT));
        if (definition[0].equals("legacy_history_batches")) batches.addObject()
            .put("sourceSha256", row.get("source_sha256").toString())
            .put("inputSha256", row.get("input_sha256").toString()).put("payloadSha256", payloadHash.toLowerCase(Locale.ROOT));
      }
      tables.addObject().put("table", definition[0]).put("rowCount", rows.size())
          .put("sha256", HexFormat.of().formatHex(digest.digest()));
    }
    return result;
  }

  private static MessageDigest sha256() {
    try { return MessageDigest.getInstance("SHA-256"); }
    catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }
  private static void hashValue(MessageDigest digest, String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array()); digest.update(bytes);
  }

  public static void protectRestore(CrmRepository db, JsonNode saved) {
    JsonNode current = backup(db);
    boolean empty = true;
    for (var table : current.path("tables")) if (table.path("rowCount").asLong() != 0) empty = false;
    if (empty && (saved.isMissingNode() || saved.isNull())) return;
    require(saved.isObject() && "server-archive-manifest".equals(saved.path("mode").asText()) && same(current, saved),
        "备份遗漏、归档不在本库或历史来源/资金基线已变化，不能恢复；完整历史请使用MySQL全库备份");
  }
}
