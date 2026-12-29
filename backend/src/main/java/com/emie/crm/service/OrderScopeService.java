package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.Actor;
import com.emie.crm.security.ShopScope;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderScopeService {
  private final CrmRepository db;
  private final String environment;

  public OrderScopeService(CrmRepository db, @Value("${CRM_JST_ENV:sandbox}") String environment) {
    this.db = db;
    this.environment = environment;
  }

  public static void requireAdmin(Actor actor) {
    actor.require("system.manage");
    if (!"管理员".equals(actor.role())) throw new ApiException(403, "仅管理员可配置订单数据权限");
  }

  private static ObjectNode read(CrmRepository db, boolean lock) {
    var rows = db.rows("SELECT revision,payload FROM order_shop_scope WHERE id=1" + (lock ? " FOR UPDATE" : ""));
    if (rows.size() != 1) throw new ApiException(503, "订单权限配置不可用");
    var row = rows.getFirst();
    var config = (ObjectNode) db.parse(row.get("payload").toString());
    return config.put("revision", ((Number)row.get("revision")).longValue());
  }

  public ObjectNode settings(Actor actor) {
    requireAdmin(actor);
    var config = read(db, false);
    config.put("enabled", config.path("enabled").asBoolean());
    if (config.has("environment") && !environment.equals(config.path("environment").asText())) {
      // Never silently reuse live shop numbers in a sandbox, or vice versa.
      throw new ApiException(409, "订单权限配置与当前聚水潭环境不一致，请核对环境设置");
    }
    return config.put("environment", environment);
  }

  @Transactional
  public ObjectNode save(JsonNode input, Actor actor) {
    requireAdmin(actor);
    db.lockState();
    var old = read(db, true);
    if (!input.path("revision").isIntegralNumber() || !input.path("revision").canConvertToLong()
        || input.path("revision").asLong() != old.path("revision").asLong())
      throw new ApiException(409, "订单权限已更新，请重新加载后核对");
    require(environment.equals(input.path("environment").asText()) &&
        environment.equals(old.path("environment").asText(environment)), "聚水潭环境已变化，请重新加载");
    require(input.path("enabled").isBoolean() && input.path("departments").isArray()
        && input.path("members").isArray(), "订单权限设置格式无效");
    var config = db.object().put("enabled", input.path("enabled").asBoolean()).put("environment", environment);
    var departments = config.putArray("departments");
    var assigned = new HashMap<String, Set<String>>();
    var usedShops = new HashSet<String>();
    var existing = new HashSet<String>();
    for (var row : db.rows("SELECT id FROM departments")) existing.add(row.get("id").toString());
    for (var dept : input.path("departments")) {
      String id = dept.path("departmentId").asText();
      var ids = new HashSet<String>();
      require(existing.contains(id) && assigned.putIfAbsent(id, ids) == null && dept.path("shops").isArray(),
          "部门已变化或重复，请重新加载");
      var shops = departments.addObject().put("departmentId", id).putArray("shops");
      for (var shop : dept.path("shops")) {
        String key = shop.path("id").asText();
        String name = shop.path("name").asText("").strip();
        require(shop.path("id").isTextual() && validId(key) && shop.path("name").isTextual()
            && !name.isBlank() && name.length() <= 191 && name.chars().noneMatch(Character::isISOControl),
            "请填写有效的店铺编号和名称");
        require(usedShops.add(key), "每家店铺只能归属一个部门，重复编号 " + key);
        ids.add(key);
        shops.addObject().put("id", key).put("name", name);
      }
    }
    var users = new HashMap<String,String>();
    for (var row : db.rows("""
        SELECT u.name,p.department_id FROM users u LEFT JOIN user_profiles p ON p.name=u.name
        WHERE u.role<>'管理员'
        """)) users.put(row.get("name").toString(), Objects.toString(row.get("department_id"), ""));
    var members = config.putArray("members");
    var names = new HashSet<String>();
    for (var entry : input.path("members")) {
      String name = entry.path("name").asText();
      String id = entry.path("departmentId").asText("");
      String mode = entry.path("mode").asText();
      require(id.equals(users.get(name)) && names.add(name), "成员已变化或重复，请重新加载后设置");
      require(Set.of("none", "selected", "department", "company").contains(mode)
          && entry.path("shopIds").isArray(), "成员授权范围无效");
      require(!id.isEmpty() || mode.equals("none") || mode.equals("company"), "请先为成员分配部门");
      var ids = new LinkedHashSet<String>();
      for (var shop : entry.path("shopIds"))
        require(shop.isTextual() && assigned.getOrDefault(id, Set.of()).contains(shop.asText()) && ids.add(shop.asText()),
            "只能授权成员所属部门的店铺，且不能重复");
      require(mode.equals("selected") == !ids.isEmpty(), "指定店铺时至少选择一家店铺，其他范围无需选店");
      if (!mode.equals("none"))
        members.addObject().put("name", name).put("departmentId", id).put("mode", mode).set("shopIds", db.tree(ids));
    }
    persist(db, config, old.path("revision").asLong());
    db.audit(actor.name(), "更新部门订单权限（" + (config.path("enabled").asBoolean() ? "已启用" : "未启用") + "）",
        db.object().set("orderScope", config.deepCopy()));
    return config;
  }

  private static void persist(CrmRepository db, ObjectNode config, long revision) {
    config.remove("revision");
    db.jdbc().update("UPDATE order_shop_scope SET revision=revision+1,payload=? WHERE id=1", db.encode(config));
    config.put("revision", revision + 1);
  }

  /** A reassignment must not reactivate grants if someone later moves back. Called with state locked. */
  static void removeGrant(CrmRepository db, String name) {
    var config = read(db, true);
    var members = config.withArray("members");
    int before = members.size();
    members.removeIf(member -> name.equals(member.path("name").asText()));
    if (members.size() != before)
      persist(db, config, config.path("revision").asLong());
  }

  static boolean validId(String value) {
    return value.matches("0|[1-9][0-9]{0,18}") && (value.length() < 19 || value.compareTo(Long.toString(Long.MAX_VALUE)) <= 0);
  }

  public ShopScope resolve(String user, String role, String department) {
    var config = read(db, false);
    long version = config.path("revision").asLong();
    boolean enabled = config.path("enabled").asBoolean();
    boolean admin = "管理员".equals(role);
    var shops = new LinkedHashMap<String,String>();
    String mode = "none";
    var ids = new HashSet<String>();
    if (enabled && environment.equals(config.path("environment").asText())) {
      for (var member : config.path("members")) {
        if (user.equals(member.path("name").asText()) && department.equals(member.path("departmentId").asText())) {
          mode = member.path("mode").asText();
          member.path("shopIds").forEach(shop -> ids.add(shop.asText()));
        }
      }
      for (var dept : config.path("departments")) {
        boolean own = !department.isEmpty() && department.equals(dept.path("departmentId").asText());
        for (var shop : dept.path("shops")) {
          String id = shop.path("id").asText();
          if (admin || "company".equals(mode) || (own && ("department".equals(mode) || ("selected".equals(mode) && ids.contains(id)))))
            shops.put(id, shop.path("name").asText());
        }
      }
    }
    boolean restricted = enabled && !admin && !"company".equals(mode);
    boolean loadLinks = restricted && !shops.isEmpty();
    return new ShopScope(environment, enabled, restricted, version, Collections.unmodifiableMap(shops),
        loadLinks ? associations() : Map.of(), loadLinks ? assignments(shops.keySet()) : Map.of());
  }

  private Map<String,Set<ShopScope.Shop>> associations() {
    var links = new HashMap<String, Set<ShopScope.Shop>>();
    for (var row : db.rows("""
        SELECT order_id,environment,CAST(shop_id AS CHAR) AS shop_id,NULL AS replacement_shop_id FROM jst_document_sales
        UNION ALL
        SELECT order_id,JSON_UNQUOTE(JSON_EXTRACT(payload,'$.environment')),
          JSON_UNQUOTE(JSON_EXTRACT(payload,'$.request.shop_id')),
          JSON_UNQUOTE(JSON_EXTRACT(payload,'$.amendment.request.shop_id')) FROM jst_shipments
        UNION ALL
        SELECT order_id,JSON_UNQUOTE(JSON_EXTRACT(payload,'$.environment')),
          JSON_UNQUOTE(JSON_EXTRACT(payload,'$.input.shopId')),NULL FROM jst_credit_pushes
        """)) {
      for (String field : List.of("shop_id", "replacement_shop_id")) {
        if (row.get(field) == null) continue;
        var shop = new ShopScope.Shop(Objects.toString(row.get("environment"), ""), row.get(field).toString());
        links.computeIfAbsent(row.get("order_id").toString(), key -> new HashSet<>()).add(shop);
      }
    }
    return links;
  }

  private Map<String,String> assignments() {
    var manual = new HashMap<String,String>();
    for (var row : db.rows("SELECT order_id,shop_id FROM order_shop_assignments WHERE environment=?", environment))
      manual.put(row.get("order_id").toString(), row.get("shop_id").toString());
    return manual;
  }

  // A restricted actor can only use assignments for an authorized shop.
  // Other assignments must remain inaccessible, so only return matching rows.
  private Map<String,String> assignments(Set<String> shops) {
    var params = new ArrayList<Object>();
    params.add(environment);
    params.addAll(shops);
    var sql = "SELECT order_id,shop_id FROM order_shop_assignments WHERE environment=? AND shop_id IN ("
        + String.join(",", Collections.nCopies(shops.size(), "?")) + ")";
    var manual = new HashMap<String,String>();
    for (var row : db.rows(sql, params.toArray()))
      manual.put(row.get("order_id").toString(), row.get("shop_id").toString());
    return manual;
  }

  private static boolean assignable(JsonNode order, Actor actor, Set<String> linked) {
    return !order.hasNonNull("deletedAt") && TaxOrderAccess.visible(order, actor)
        && !linked.contains(order.path("id").asText()) && !ShopScope.hasShop(order);
  }

  private List<JsonNode> candidates(JsonNode state) {
    var orders = new ArrayList<JsonNode>();
    state.path("orders").forEach(orders::add);
    orders.addAll(LegacyPrepayments.read(db, state));
    return orders;
  }

  private ObjectNode assignmentRow(JsonNode order, Map<String, String> manual) {
    var row = db.object().put("orderNumber", OrderNumbers.display(order))
        .put("etag", OrderEditorService.token(order)).put("shopId", manual.getOrDefault(order.path("id").asText(), ""));
    for (String field : List.of("id", "owner", "customer", "type", "created")) row.put(field, order.path(field).asText(""));
    if (order.path("archiveOnly").asBoolean()) row.put("archiveOnly", true);
    return row;
  }

  /** Administrative migration preview, using exactly the IDs and etags of the assignment dialog. */
  @Transactional(readOnly = true)
  public List<ObjectNode> prepaymentAssignments(Actor actor) {
    settings(actor);
    var manual = assignments();
    var linked = associations().keySet();
    return LegacyPrepayments.read(db, db.state(false)).stream()
        .filter(row -> assignable(row, actor, linked)).map(row -> assignmentRow(row, manual)).toList();
  }

  @Transactional(readOnly = true)
  public ObjectNode orders(Actor actor, String filter, String query, int page, int pageSize) {
    var config = settings(actor);
    require(Set.of("manual", "unassigned").contains(filter) && query.length() <= 200
        && page >= 1 && pageSize >= 1 && pageSize <= 100, "核对订单归属的筛选条件无效");
    var linked = associations().keySet();
    var manual = assignments();
    var matching = new ArrayList<JsonNode>();
    int unassigned = 0;
    String search = query.strip().toLowerCase(Locale.ROOT);
    for (var order : candidates(db.state(false))) {
      if (!assignable(order, actor, linked)) continue;
      boolean assigned = manual.containsKey(order.path("id").asText());
      if (!assigned) unassigned++;
      if (assigned != filter.equals("manual")) continue;
      String text = OrderNumbers.searchText(order) + " " + order.path("owner").asText() + " " + order.path("customer").asText()
          + (order.path("archiveOnly").asBoolean() ? " 历史预收款" : "");
      if (text.toLowerCase(Locale.ROOT).contains(search)) matching.add(order);
    }
    int current = Math.min(page, Math.max(1, (matching.size() + pageSize - 1) / pageSize));
    int start = (current - 1) * pageSize;
    var result = db.object().put("revision", config.path("revision").asLong()).put("unassigned", unassigned)
        .put("total", matching.size()).put("pageSize", pageSize).put("page", current);
    var rows = result.putArray("rows");
    for (var order : matching.subList(start, Math.min(start + pageSize, matching.size())))
      rows.add(assignmentRow(order, manual));
    return result;
  }

  @Transactional
  public ObjectNode assign(Actor actor, JsonNode input) {
    requireAdmin(actor);
    var state = db.state(true);
    var config = read(db, true);
    long revision = config.path("revision").asLong();
    if (!input.path("revision").isIntegralNumber() || !input.path("revision").canConvertToLong()
        || input.path("revision").asLong() != revision) throw new ApiException(409, "权限已变化，请刷新后核对");
    var requested = input.path("orders");
    require(environment.equals(config.path("environment").asText(environment)) && input.path("shopId").isTextual()
        && requested.isArray() && !requested.isEmpty() && requested.size() <= 100, "请选择 1 至 100 张订单和有效的店铺");
    String shopId = input.path("shopId").asText();
    var shops = new HashSet<String>();
    for (var department : config.path("departments"))
      for (var shop : department.path("shops")) shops.add(shop.path("id").asText());
    require(shopId.isEmpty() || shops.contains(shopId), "请先为部门配置该店铺");
    var linked = associations().keySet();
    var manual = assignments();
    var eligible = new HashMap<String,JsonNode>();
    for (var order : candidates(state))
      if (assignable(order, actor, linked)) eligible.put(order.path("id").asText(), order);
    var detail = db.object().put("shopId", shopId).put("environment", environment);
    var changes = detail.putArray("changes");
    for (var selection : requested) {
      String id = selection.path("id").asText();
      var order = eligible.remove(id);
      if (order == null || !OrderEditorService.token(order).equals(selection.path("etag").asText()))
        throw new ApiException(409, "订单或店铺关联已变化，请刷新后重新核对");
      var previous = manual.getOrDefault(id, "");
      if (previous.equals(shopId)) continue;
      changes.addObject().put("orderId", id).put("previousShopId", previous);
      if (shopId.isEmpty()) db.jdbc().update("DELETE FROM order_shop_assignments WHERE environment=? AND order_id=?", environment, id);
      else db.jdbc().update("""
          INSERT INTO order_shop_assignments(environment,order_id,shop_id) VALUES(?,?,?)
          ON DUPLICATE KEY UPDATE shop_id=VALUES(shop_id)
          """, environment, id, shopId);
    }
    if (!changes.isEmpty()) {
      persist(db, config, revision);
      db.audit(actor.name(), (shopId.isEmpty() ? "移除" : "设置") + "订单店铺归属 " + changes.size() + " 张", detail);
    }
    return db.object().put("revision", config.path("revision").asLong());
  }
}
