package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Explicit, transactional history migration; never restores a whole database or dispatches integrations. */
@Service
public class LegacyHistoryService {
  private final CrmRepository db;
  @Value("${CRM_FEISHU_APP_ID:}") private String feishuAppId = "";
  public LegacyHistoryService(CrmRepository db) { this.db = db; }

  @Transactional(readOnly = true)
  public List<ObjectNode> prepayments(Actor actor) {
    actor.require("business.read");
    var scope = actor.scope();
    // Restricted scopes already carry the current environment's assignments. Company
    // readers load only the archive labels here, without expanding their actor snapshot.
    var shops = new HashMap<String, String>();
    if (actor.shopRestricted()) {
      scope.assignments().forEach((id, shop) -> {
        if (id.startsWith(LegacyPrepayments.PREFIX) && scope.allows(shop)) shops.put(id, shop);
      });
    } else if (scope.enabled()) {
      for (var entry : db.rows("SELECT order_id,shop_id FROM order_shop_assignments WHERE environment=? AND order_id LIKE ?",
          scope.environment(), LegacyPrepayments.PREFIX + "%"))
        shops.put(entry.get("order_id").toString(), entry.get("shop_id").toString());
    }
    var state = db.state(false);
    var rows = LegacyPrepayments.read(db, state);
    var visible = new ArrayList<ObjectNode>();
    for (var row : rows) {
      String shop = shops.get(row.path("id").asText());
      if (actor.shopRestricted() && (shop == null || !scope.allowsOrder(row))) continue;
      if (shop != null && scope.shops().containsKey(shop)) row.put("accessShopName", scope.shops().get(shop));
      visible.add(row);
    }
    LegacyPrepaymentDetails.attach(db, state, actor, visible);
    return visible;
  }

  @Transactional(readOnly = true)
  public AssetService.Asset prepaymentFile(Actor actor, String recordId, int line) {
    actor.require("business.read");
    return LegacyPrepaymentDetails.image(db, prepayments(actor), recordId, line);
  }

  private static final Set<String> TYPES = Set.of("销售订单", "预收款订单", "海外提货单");
  private record Plan(ObjectNode next, ArrayNode records, ArrayNode receipts, ArrayNode policies,
                      ArrayNode targets, String base, String sourceSha, ObjectNode summary) {}

  private static String value(JsonNode node, String first, String second) {
    return node.path(first).asText(node.path(second).asText());
  }
  private static String identifier(String value) {
    require(value != null && value.matches("[A-Za-z0-9_-]{1,128}"), "历史来源标识无效"); return value;
  }
  private static long expectedRevision(JsonNode input) {
    JsonNode revision = input.has("expectedRevision") ? input.path("expectedRevision")
        : input.path("target").has("expectedRevision") ? input.path("target").path("expectedRevision")
        : input.path("target").path("revision");
    require(revision.isIntegralNumber() && revision.canConvertToLong() && revision.asLong() >= 0,
        "历史迁移须绑定明确业务版本"); return revision.asLong();
  }
  private static void authorize(Actor actor) {
    actor.require("system.manage"); actor.require("business.read"); actor.require("business.write"); actor.require("payment.write");
  }

  @Transactional(readOnly = true)
  public ObjectNode preview(JsonNode input, String inputSha, Actor actor) {
    authorize(actor); return prepare(input, inputSha, db.state(false), false).summary();
  }

  @Transactional
  public ObjectNode commit(JsonNode input, String inputSha, Actor actor) {
    authorize(actor);
    ObjectNode current = current(true);
    String sourceSha = input.path("source").path("sha256").asText();
    var existing = db.rows("SELECT input_sha256,payload FROM legacy_history_batches WHERE source_sha256=? FOR UPDATE", sourceSha);
    if (!existing.isEmpty()) {
      require(inputSha.equals(existing.getFirst().get("input_sha256")), "同一来源已迁入，但输入包已改变，不能重复提交");
      return storedSummary(db.parse(existing.getFirst().get("payload").toString())).put("alreadyImported", true);
    }
    // Match the scope-before-target lock order used by normal sales-target writes.
    db.rows("SELECT id FROM sales_target_scope WHERE id=1 FOR UPDATE");
    Plan plan = prepare(input, inputSha, current, true);
    require(plan.summary().path("alreadyImported").asBoolean() == false, "迁移批次状态已变化，请重新预览");
    List<Object[]> records = new ArrayList<>(), receipts = new ArrayList<>(), policies = new ArrayList<>();
    for (var record : plan.records()) records.add(new Object[]{record.path("id").asText(), plan.base(),
        record.path("tableId").asText(), record.path("recordId").asText(), record.path("tableName").asText(), db.encode(record.path("payload"))});
    for (var receipt : plan.receipts()) {
      var source = receipt.path("legacySource");
      receipts.add(new Object[]{receipt.path("id").asText(), plan.base(), source.path("tableId").asText(),
          source.path("recordId").asText(), db.encode(receipt)});
    }
    for (var policy : plan.policies()) policies.add(new Object[]{policy.path("orderId").asText(), db.encode(policy)});
    batches("INSERT INTO legacy_history_records(id,base_token,table_id,record_id,table_name,payload) VALUES(?,?,?,?,?,?)", records);
    batches("INSERT INTO legacy_history_receipts(id,base_token,table_id,record_id,payload) VALUES(?,?,?,?,?)", receipts);
    batches("INSERT INTO legacy_history_order_policy(order_id,payload) VALUES(?,?)", policies);
    for (var target : plan.targets()) {
      String month = target.path("month").asText(), owner = target.path("owner").asText();
      require(db.rows("SELECT month_key FROM sales_targets WHERE month_key=? AND owner=? FOR UPDATE", month, owner).isEmpty(),
          "目标月份/人员已有数据，须重新核对，整批未写入");
      db.jdbc().update("INSERT INTO sales_targets(month_key,owner,amount,revision,updated_at,updated_by) VALUES(?,?,?,1,?,?)",
          month, owner, new BigDecimal(target.path("amount").asText()), CrmRepository.now(), actor.name());
    }
    db.state(plan.next());
    var result = plan.summary().deepCopy().put("committedAt", CrmRepository.now());
    var batchPayload = db.object(); batchPayload.set("summary", result.deepCopy());
    batchPayload.set("source", input.path("source").deepCopy());
    batchPayload.set("tables", (input.path("tableMetadata").isArray() ? input.path("tableMetadata") : input.path("tables")).deepCopy());
    db.jdbc().update("INSERT INTO legacy_history_batches(source_sha256,input_sha256,payload) VALUES(?,?,?)",
        plan.sourceSha(), inputSha, db.encode(batchPayload));
    db.audit(actor.name(), "迁入旧CRM完整历史（历史资金已包含既有期初，不重复记账）", result);
    return result;
  }

  private void batches(String sql, List<Object[]> values) {
    for (int offset = 0; offset < values.size(); offset += 250)
      db.jdbc().batchUpdate(sql, values.subList(offset, Math.min(offset + 250, values.size())));
  }

  private static ObjectNode storedSummary(JsonNode payload) {
    return (payload.path("summary").isObject() ? (ObjectNode)payload.path("summary") : (ObjectNode)payload).deepCopy();
  }

  private ObjectNode current(boolean lock) {
    JsonNode state = db.state(lock);
    require(state.isObject() && state.path("customers").isArray() && state.path("products").isArray()
        && state.path("orders").isArray(), "业务状态尚未初始化"); return (ObjectNode)state;
  }

  private Plan prepare(JsonNode input, String inputSha, JsonNode state, boolean lock) {
    require(input.isObject() && input.path("source").isObject() && input.path("projections").isObject(), "历史迁移输入格式无效");
    require(inputSha != null && inputSha.matches("[a-f0-9]{64}"), "输入包校验值无效");
    var source = input.path("source");
    String base = identifier(value(source, "baseToken", "baseId"));
    String sourceSha = source.path("sha256").asText();
    require(sourceSha.matches("[a-f0-9]{64}"), "历史来源校验值无效");
    require("2026-12-09".equals(source.path("cutoffDate").asText())
        && (source.path("historicalFundsIncludedInOpening").asBoolean() || source.path("allHistoryIncludedInOpening").asBoolean()),
        "须明确确认截至2026-12-09的历史资金已包含现有期初");
    var batch = db.rows("SELECT input_sha256,payload FROM legacy_history_batches WHERE source_sha256=?", sourceSha);
    if (!batch.isEmpty()) {
      require(inputSha.equals(batch.getFirst().get("input_sha256")), "同一来源对应的输入包已改变");
      var summary = storedSummary(db.parse(batch.getFirst().get("payload").toString())).put("alreadyImported", true);
      return new Plan((ObjectNode)state, db.array(), db.array(), db.array(), db.array(), base, sourceSha, summary);
    }
    require(state.isObject() && state.path("customers").isArray() && state.path("products").isArray() && state.path("orders").isArray(), "业务状态未初始化");
    if (expectedRevision(input) != state.path("revision").asLong()) throw new ApiException(409, "业务版本已变化，请重新预览历史迁移");
    ObjectNode next = state.deepCopy();
    JsonNode projection = input.path("projections"), raw = input.path("records");
    require(raw.isArray() && !raw.isEmpty() && raw.size() <= 100_000, "历史原始记录数量无效");
    ArrayNode records = db.array(), receipts = db.array(), policies = db.array(), targets = db.array();
    Set<String> keys = new HashSet<>(), rawIds = new HashSet<>();
    for (var record : raw) {
      String table = identifier(record.path("tableId").asText()), rid = identifier(record.path("recordId").asText());
      require(keys.add(table + "/" + rid), "历史来源记录重复");
      String id = record.path("id").asText();
      require(id.matches("[A-Za-z0-9_-]{1,191}") && rawIds.add(id), "历史记录ID无效或重复");
      require(record.path("payload").isObject(), "历史记录缺少完整原始内容");
      String name = value(record, "tableName", "name");
      require(!name.isBlank() && name.length() <= 200, "历史来源表名无效");
      ObjectNode copy = record.deepCopy();
      if (record.has("targetId")) ((ObjectNode)copy.path("payload")).set("targetId", record.path("targetId").deepCopy());
      records.add(copy);
    }
    require(db.rows("SELECT id FROM legacy_history_records WHERE base_token=? LIMIT 1", base).isEmpty(),
        "此Base已有历史来源，请先核对批次，不能覆盖已有记录");
    Map<String, JsonNode> products = index(next.path("products")), orders = index(next.path("orders")), customers = index(next.path("customers"));
    JsonNode addedProducts = projection.path("products"), addedOrders = projection.path("orders"), addedReceipts = projection.path("receipts"), addedTargets = projection.path("targets");
    require(addedProducts.isArray() && addedOrders.isArray() && addedReceipts.isArray() && addedTargets.isArray()
        && projection.path("orderPolicies").isArray(), "历史投影缺少数组");
    for (var product : addedProducts) {
      String id = product.path("id").asText();
      require(product.isObject() && !id.isBlank() && products.putIfAbsent(id, product) == null,
          "历史商品ID与现有目录冲突");
      require(LegacyHistoryPolicy.SYSTEM.equals(product.path("source").asText())
          && !product.path("enabled").asBoolean() && product.path("historicalOnly").asBoolean(), "历史商品不能伪造已启用ERP商品");
      ((ArrayNode)next.path("products")).add(product.deepCopy());
    }
    Map<String, JsonNode> suppliedPolicies = new HashMap<>();
    for (var row : projection.path("orderPolicies")) {
      JsonNode policy = row.path("payload").isObject() ? row.path("payload") : row;
      String id = row.path("orderId").asText(policy.path("orderId").asText());
      require(!id.isBlank() && suppliedPolicies.putIfAbsent(id, policy) == null, "历史订单核对记录重复或缺失");
    }
    int approvalReady = 0;
    for (var order : addedOrders) {
      String id = order.path("id").asText();
      require(order.isObject() && id.matches("[A-Za-z0-9_-]{1,191}") && orders.putIfAbsent(id, order) == null, "历史订单ID冲突");
      require(LegacyHistoryPolicy.imported(order) && TYPES.contains(order.path("type").asText())
          && "草稿".equals(order.path("status").asText()), "历史订单须保留来源并等待真实审批，不能伪造审批状态");
      require(!order.path("approvalDraft").path("creditFulfillment").asBoolean(), "历史迁移不能创建自动推单计划");
      var origin = order.path("legacySource");
      require(keys.contains(origin.path("tableId").asText() + "/" + origin.path("recordId").asText()), "历史订单找不到原始来源记录");
      JsonNode supplied = suppliedPolicies.remove(id);
      require(supplied != null, "历史订单缺少服务器核对记录");
      ObjectNode policy = supplied.deepCopy();
      policy.put("orderId", id).put("shipmentVerified", false).put("noPreviousShipmentConfirmed", false).put("noExistingErpOrderConfirmed", false);
      policy.set("baseline", order.deepCopy()); policy.set("originalBaseline", order.deepCopy());
      policy.set("baselinePaid", order.path("paid").deepCopy());
      if (!policy.path("issues").isArray()) policy.putArray("issues");
      boolean independent = !origin.path("reportingExcluded").asBoolean();
      // No known duplicate permits a real new approval; it is not a human shipping confirmation.
      policy.put("independentOrderConfirmed", false);
      boolean ready = independent && !LegacyHistoryPolicy.hasBlockingIssues(policy.path("issues"))
          && LegacyHistoryPolicy.validFinancialContract(order) && mappingsReady(order, customers, products);
      policy.put("approvalReady", ready);
      if (ready) approvalReady++;
      policies.add(policy); ((ArrayNode)next.path("orders")).add(order.deepCopy());
    }
    require(suppliedPolicies.isEmpty(), "来源包含不对应订单的核对记录");
    Set<String> receiptIds = new HashSet<>();
    for (var receipt : addedReceipts) {
      require(receipt.isObject() && receipt.path("id").asText().matches("[A-Za-z0-9_-]{1,191}")
          && receiptIds.add(receipt.path("id").asText()), "历史收款ID无效或重复");
      ObjectNode copy = receipt.deepCopy();
      require(!copy.hasNonNull("order") || copy.path("order").isTextual(), "历史收款订单关联须为文本");
      require(!copy.hasNonNull("orderId") || copy.path("orderId").isTextual(), "历史收款订单关联须为文本");
      if (copy.hasNonNull("order") && copy.hasNonNull("orderId"))
        require(copy.path("order").asText().equals(copy.path("orderId").asText()), "历史收款的order与orderId关联冲突");
      String linkedOrder = copy.hasNonNull("order") ? copy.path("order").asText()
          : copy.path("orderId").asText("");
      require(linkedOrder.isEmpty() || linkedOrder.equals(linkedOrder.strip()) && orders.containsKey(linkedOrder),
          "历史收款指向不存在的订单，不能伪造关联");
      // Prepared exports use orderId; every existing receipt reader uses the canonical order field.
      // An orphan remains unlinked, retaining its original business number and provenance.
      copy.put("order", linkedOrder);
      for (var issue : copy.path("legacySource").path("issues"))
        if ("receiptCustomerMismatch".equalsIgnoreCase(LegacyHistoryPolicy.issueCode(issue))) {
          copy.put("customerId", "").put("customerAssociationUnresolved", true);
          break;
        }
      String linkedCustomer = copy.path("customerId").asText("");
      require(linkedCustomer.isEmpty() || customers.containsKey(linkedCustomer), "历史收款指向不存在的客户");
      JsonNode origin = copy.path("legacySource");
      require(keys.contains(origin.path("tableId").asText() + "/" + origin.path("recordId").asText()), "历史收款找不到原始来源");
      require(!copy.hasNonNull("approvalId") && !copy.hasNonNull("instanceCode"), "历史收款不能伪造本系统审批");
      copy.put("historical", true).put("includedInOpening", true).put("balanceEffect", 0)
          .put("source", LegacyHistoryPolicy.SYSTEM);
      receipts.add(copy);
    }
    Set<String> targetKeys = new HashSet<>();
    for (var target : addedTargets) {
      String month = target.path("month").asText(target.path("monthKey").asText()), owner = target.path("owner").asText();
      require(month.matches("[2-9][0-9]{3}-(0[1-9]|1[0-2])") && !owner.isBlank() && owner.equals(owner.strip()) && owner.length() <= 191,
          "历史目标的月份/人员显示标签无效");
      BigDecimal amount = LegacyHistoryPolicy.decimal(target.path("amount"));
      require(amount.stripTrailingZeros().scale() <= 2 && amount.compareTo(new BigDecimal("999999999999.99")) <= 0,
          "历史目标金额无效");
      require(targetKeys.add(month + "\0" + owner), "历史目标月份/人员重复，不能累加");
      require(db.rows("SELECT month_key FROM sales_targets WHERE month_key=? AND owner=?" + (lock ? " FOR UPDATE" : ""), month, owner).isEmpty(),
          "正式目标已有同月同人数据，不能覆盖");
      ObjectNode copy = target.deepCopy(); copy.put("month", month); targets.add(copy);
    }
    next.put("revision", state.path("revision").asLong() + 1);
    var summary = db.object().put("sourceSha256", sourceSha).put("inputSha256", inputSha).put("baseToken", base)
        .put("expectedRevision", state.path("revision").asLong()).put("resultRevision", next.path("revision").asLong())
        .put("records", records.size()).put("products", addedProducts.size()).put("orders", addedOrders.size())
        .put("receipts", receipts.size()).put("targets", targets.size()).put("approvalReadyOrders", approvalReady)
        .put("shipmentVerifiedOrders", 0).put("cutoffDate", "2026-12-09").put("historicalFundsIncludedInOpening", true)
        .put("alreadyImported", false);
    return new Plan(next, records, receipts, policies, targets, base, sourceSha, summary);
  }

  static boolean mappingsReady(JsonNode order, Map<String, JsonNode> customers, Map<String, JsonNode> products) {
    var customer = customers.get(order.path("customerId").asText());
    if (customer == null || !customer.path("name").equals(order.path("customer"))) return false;
    for (var item : order.path("items")) {
      var product = products.get(item.path("product").asText());
      if (product == null || !"jushuitan".equals(product.path("source").asText()) || !product.path("enabled").asBoolean()
          || product.path("historicalOnly").asBoolean() || product.path("jstSku").asText().isBlank()
          || !"production".equals(product.path("jstEnvironment").asText())) return false;
    }
    return true;
  }

  private static Map<String, JsonNode> index(JsonNode rows) {
    Map<String, JsonNode> result = new HashMap<>(); rows.forEach(row -> result.put(row.path("id").asText(), row)); return result;
  }
  private long count(String table) {
    var rows = db.rows("SELECT COUNT(*) AS n FROM " + table);
    return rows.isEmpty() ? 0 : ((Number)rows.getFirst().get("n")).longValue();
  }

  @Transactional(readOnly = true)
  public ObjectNode summary() {
    long orders = count("legacy_history_order_policy");
    long ready = db.rows("SELECT order_id FROM legacy_history_order_policy WHERE JSON_EXTRACT(payload,'$.approvalReady')=TRUE").size();
    return db.object().put("batches", count("legacy_history_batches")).put("records", count("legacy_history_records"))
        .put("receipts", count("legacy_history_receipts")).put("orders", orders)
        .put("products", db.state(false).path("products").findValuesAsText("source").stream().filter(LegacyHistoryPolicy.SYSTEM::equals).count())
        .put("pendingReviewOrders", orders - ready).put("cutoffDate", "2026-12-09").put("historicalFundsIncludedInOpening", true);
  }

  @Transactional(readOnly = true)
  public List<Map<String, Object>> tables() {
    Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
    for (var batch : db.rows("SELECT payload FROM legacy_history_batches ORDER BY source_sha256"))
      for (var table : db.parse(batch.get("payload").toString()).path("tables")) {
        String id = table.path("tableId").asText();
        if (id.isBlank()) continue;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tableId", id); row.put("name", table.path("tableName").asText()); row.put("recordCount", 0L);
        row.put("columns", table.path("excelColumns")); byId.put(id, row);
      }
    for (var row : db.rows("SELECT table_id AS tableId,table_name AS name,COUNT(*) AS recordCount FROM legacy_history_records GROUP BY table_id,table_name ORDER BY table_name")) {
      Map<String, Object> result = new LinkedHashMap<>(row);
      var first = db.rows("SELECT payload FROM legacy_history_records WHERE table_id=? ORDER BY id LIMIT 1", row.get("tableId"));
      result.put("columns", first.isEmpty() ? db.array() : db.parse(first.getFirst().get("payload").toString()).path("columns"));
      byId.put(row.get("tableId").toString(), result);
    }
    return List.copyOf(byId.values());
  }

  @Transactional(readOnly = true)
  public ObjectNode records(String tableId, int page, int pageSize, String query) {
    identifier(tableId);
    require(page >= 1 && pageSize >= 1 && pageSize <= 100 && query != null && query.length() <= 200, "历史分页或查询参数无效");
    String filter = " WHERE table_id=? AND (?='' OR LOCATE(LOWER(?),LOWER(payload))>0)";
    var totalRows = db.rows("SELECT COUNT(*) AS n FROM legacy_history_records" + filter, tableId, query, query);
    long total = totalRows.isEmpty() ? 0 : ((Number)totalRows.getFirst().get("n")).longValue();
    int current = (int)Math.min(page, Math.max(1L, (total + pageSize - 1) / pageSize));
    var rows = db.rows("SELECT id,record_id AS recordId,table_name AS name,payload FROM legacy_history_records" + filter
        + " ORDER BY id LIMIT ? OFFSET ?", tableId, query, query, pageSize, (long)(current - 1) * pageSize);
    var result = db.object().put("tableId", tableId).put("name", rows.isEmpty() ? "" : Objects.toString(rows.getFirst().get("name"), ""))
        .put("total", total).put("page", current).put("pageSize", pageSize);
    var entries = result.putArray("rows");
    for (var row : rows) {
      ObjectNode payload = db.parse(row.get("payload").toString()).deepCopy();
      payload.put("id", row.get("id").toString()).put("recordId", row.get("recordId").toString()); entries.add(payload);
    }
    result.set("columns", entries.isEmpty() ? db.array() : entries.get(0).path("columns")); return result;
  }

  @Transactional(readOnly = true)
  public ObjectNode policy(String orderId, Actor actor) {
    actor.require("business.read");
    if (actor.shopRestricted() && !TaxOrderAccess.visibleIds(db.state(false), actor).contains(orderId))
      throw new ApiException(404, "订单不存在");
    return policy(orderId);
  }

  public ObjectNode policy(String orderId) {
    var policy = LegacyHistoryPolicy.policy(db, orderId); require(policy != null, "未找到历史订单核对记录"); return policy;
  }

  @Transactional
  public ObjectNode review(String orderId, JsonNode body, Actor actor) {
    authorize(actor);
    ObjectNode state = current(true);
    if (!body.path("revision").isIntegralNumber() || body.path("revision").asLong() != state.path("revision").asLong())
      throw new ApiException(409, "业务数据已更新，请刷新后重新核对历史订单");
    var rows = db.rows(LegacyHistoryPolicy.POLICY_SELECT + " WHERE order_id=? FOR UPDATE", orderId);
    require(rows.size() == 1, "未找到历史订单核对记录");
    ObjectNode oldPolicy = (ObjectNode)db.parse(rows.getFirst().get("payload").toString());
    ObjectNode policy = oldPolicy.deepCopy();
    ObjectNode order = (ObjectNode)index(state.path("orders")).get(orderId);
    TaxOrderAccess.requireVisible(order, actor);
    require(!LegacyHistoryPolicy.completed(order), "历史订单流程已完成，仅供查阅，不能核对续办");
    require(order != null && LegacyHistoryPolicy.contractMatches(order, policy.path("baseline")), "历史合同内容已变化，请先核对来源");
    ObjectNode previous = order.deepCopy();
    String evidence = body.path("evidence").asText().strip();
    for (String key : List.of("independentOrderConfirmed", "noPreviousShipmentConfirmed", "noExistingErpOrderConfirmed"))
      require(!body.has(key) || body.path(key).isBoolean(), "人工核实选项须明确为是或否");
    if (body.has("ownerAccount")) {
      require(body.path("ownerAccount").isTextual(), "续办负责人账号须为文本");
      String account = body.path("ownerAccount").asText().strip();
      if (!account.isEmpty()) {
        require(!feishuAppId.isBlank(), "当前飞书应用尚未配置，不能确认续办负责人");
        var owners = db.rows("SELECT u.name,COALESCE(p.display_name,u.name) AS displayName FROM users u"
            + " LEFT JOIN user_profiles p ON p.name=u.name JOIN feishu_identities f ON f.user_name=u.name"
            + " WHERE u.name=? AND f.app_id=? AND COALESCE(p.status,'启用')='启用' AND f.open_id<>''",
            account, feishuAppId);
        require(owners.size() == 1, "请选择当前应用内已启用并绑定飞书的续办负责人");
        policy.put("ownerAccount", account).put("continuationOwnerDisplayName", owners.getFirst().get("displayName").toString());
      }
    }
    if (body.has("customerId")) {
      var customer = index(state.path("customers")).get(body.path("customerId").asText());
      require(customer != null, "请选择现有客户");
      order.put("customerId", customer.path("id").asText()).put("customer", customer.path("name").asText());
    }
    if (body.has("items")) {
      require(body.path("items").isArray() && body.path("items").size() == order.path("items").size(), "请逐行核实全部商品映射");
      Set<Integer> seen = new HashSet<>(); var catalog = index(state.path("products"));
      for (var mapping : body.path("items")) {
        require(mapping.path("index").isIntegralNumber(), "商品映射行号无效");
        int index = mapping.path("index").asInt();
        var product = catalog.get(mapping.path("productId").asText());
        require(index >= 0 && index < order.path("items").size() && seen.add(index) && product != null
            && "jushuitan".equals(product.path("source").asText()) && product.path("enabled").asBoolean()
            && !product.path("historicalOnly").asBoolean() && !product.path("jstSku").asText().isBlank()
            && "production".equals(product.path("jstEnvironment").asText()), "请选择当前正式环境已启用的聚水潭商品");
        ((ObjectNode)order.path("items").get(index)).put("product", product.path("id").asText());
      }
    }
    boolean mappingChanged = !LegacyHistoryPolicy.same(previous.path("customerId"), order.path("customerId"))
        || !LegacyHistoryPolicy.same(previous.path("items"), order.path("items"));
    boolean ownerOnly = !body.path("ownerAccount").asText().isBlank() && !mappingChanged
        && !body.path("independentOrderConfirmed").asBoolean() && !body.path("noPreviousShipmentConfirmed").asBoolean()
        && !body.path("noExistingErpOrderConfirmed").asBoolean();
    if (ownerOnly && evidence.isEmpty()) evidence = "指定续办负责人，未改变历史合同及原签单人";
    require(evidence.length() >= 10 && evidence.length() <= 4000, "请填写至少10字的真实核实依据");
    if (mappingChanged) require(noOperationalHistory(orderId), "已有真实审批、收款或ERP记录，不能通过历史核对改换客户或商品");
    boolean independent = policy.path("independentOrderConfirmed").asBoolean() || body.path("independentOrderConfirmed").asBoolean();
    policy.put("independentOrderConfirmed", independent);
    boolean mapped = mappingsReady(order, index(state.path("customers")), index(state.path("products")));
    var issues = db.array();
    for (var issue : policy.path("issues")) {
      String code = LegacyHistoryPolicy.issueCode(issue).toUpperCase(Locale.ROOT);
      boolean customerOrProduct = !code.contains("RECEIPT") && (code.contains("CUSTOMER") || code.contains("PRODUCT") || code.contains("SKU"));
      if ((mapped && customerOrProduct) || (independent && code.contains("DUPLICATE"))) continue;
      issues.add(issue.deepCopy());
    }
    policy.set("issues", issues);
    var origin = (ObjectNode)order.path("legacySource");
    if (independent) origin.put("reportingExcluded", false);
    origin.set("issues", issues.deepCopy());
    policy.put("approvalReady", (!origin.path("reportingExcluded").asBoolean() || independent) && mapped && !LegacyHistoryPolicy.hasBlockingIssues(issues)
        && LegacyHistoryPolicy.validFinancialContract(order));
    boolean noPrevious = policy.path("noPreviousShipmentConfirmed").asBoolean() || body.path("noPreviousShipmentConfirmed").asBoolean();
    boolean noErp = policy.path("noExistingErpOrderConfirmed").asBoolean() || body.path("noExistingErpOrderConfirmed").asBoolean();
    if (body.path("noExistingErpOrderConfirmed").asBoolean() || body.path("noPreviousShipmentConfirmed").asBoolean())
      require(noErpHistory(orderId), "已有ERP或发货记录，不能确认没有原ERP单或从未发货");
    policy.put("noPreviousShipmentConfirmed", noPrevious).put("noExistingErpOrderConfirmed", noErp)
        .put("shipmentVerified", independent && noPrevious && noErp && policy.path("approvalReady").asBoolean())
        .put("reviewedBy", actor.name()).put("reviewedAt", CrmRepository.now()).put("evidence", evidence);
    policy.set("baseline", order.deepCopy());
    state.put("revision", state.path("revision").asLong() + 1);
    db.jdbc().update("UPDATE legacy_history_order_policy SET payload=?,updated_at=CURRENT_TIMESTAMP(3) WHERE order_id=?", db.encode(policy), orderId);
    db.state(state);
    var audit = db.object().put("type", "LEGACY_HISTORY_REVIEW").put("orderId", orderId);
    audit.set("before", oldPolicy); audit.set("after", policy);
    db.audit(actor.name(), "核实历史订单来源及续办条件", audit);
    var result = db.object().put("ok", true); result.set("state", TaxOrderAccess.visibleState(state, actor)); result.set("policy", policy); return result;
  }

  private boolean noErpHistory(String id) {
    return db.rows("SELECT order_id FROM jst_shipments WHERE order_id=? UNION ALL SELECT order_id FROM jst_credit_pushes WHERE order_id=?"
        + " UNION ALL SELECT order_id FROM jst_document_sales WHERE order_id=? UNION ALL SELECT order_id FROM jst_document_purchases WHERE order_id=? LIMIT 1", id, id, id, id).isEmpty();
  }
  private boolean noOperationalHistory(String id) {
    return noErpHistory(id) && db.rows("SELECT order_id FROM feishu_order_approvals WHERE order_id=?", id).isEmpty()
        && db.rows("SELECT id FROM receipts WHERE JSON_UNQUOTE(JSON_EXTRACT(payload,'$.order'))=? LIMIT 1", id).isEmpty()
        && db.rows("SELECT id FROM feishu_receipt_approvals WHERE JSON_SEARCH(JSON_EXTRACT(payload,'$.allocations'),'one',?,NULL,'$[*].orderId') IS NOT NULL LIMIT 1", id).isEmpty();
  }
}
