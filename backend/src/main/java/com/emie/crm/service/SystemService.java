package com.emie.crm.service;

import static com.emie.crm.common.exception.ApiException.require;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.*;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;

@Service
@org.springframework.core.annotation.Order(0)
public class SystemService implements ApplicationRunner {
  public static final Map<String, String> PERMISSIONS;

  static {
    var p = new LinkedHashMap<String, String>();
    p.put("order.read", "查看订单及导出");
    p.put("order.items.read", "查看订单产品明细及导出");
    p.put("payment.read", "查看收款流水及导出");
    p.put("business.read", "查看全部业务数据（含订单）");
    p.put("business.write", "维护订单、客户和产品");
    p.put("order.approve", "批准订单");
    p.put("payment.write", "登记收款与核销");
    p.put("system.manage", "管理系统设置");
    p.put("data.backup", "备份与恢复业务数据");
    p.put("dashboard.read", "查看经营看板");
    p.put("dashboard.targets.manage", "管理业绩目标");
    p.put("retail.read", "查看零售订单与分析");
    p.put("retail.manage", "配置零售店铺与同步");
    PERMISSIONS = Collections.unmodifiableMap(p);
  }

  @Value("${CRM_FEISHU_APP_ID:}")
  private String feishuAppId;

  @org.springframework.beans.factory.annotation.Autowired
  private AuthService auth;

  private final CrmRepository db;
  private final PasswordCodec passwords;

  public SystemService(CrmRepository db, PasswordCodec passwords) {
    this.db = db;
    this.passwords = passwords;
  }

  @Override
  public void run(ApplicationArguments args) {
    require(
        !"1".equals(System.getenv("CRM_TEST_MODE"))
            || System.getenv().getOrDefault("CRM_DB_NAME", "").endsWith("_test"),
        "测试模式只能连接_test数据库");
    seed("管理员", "系统和业务的完整管理权限", new ArrayList<>(PERMISSIONS.keySet()));
    // Only migrate the original built-in preset. Never overwrite an administrator's custom grants.
    String financeDescription = "按授权范围查看和导出订单、产品明细及收款流水";
    db.jdbc().update("""
        UPDATE roles SET description=?,permissions=JSON_ARRAY('order.read','order.items.read','payment.read')
        WHERE name='财务' AND builtin=TRUE AND (
          (description='按授权范围查看和导出订单' AND JSON_LENGTH(permissions)=1
           AND JSON_CONTAINS(permissions,JSON_ARRAY('order.read')))
          OR (description='维护业务数据，登记收款与核销' AND JSON_LENGTH(permissions)=3
           AND JSON_CONTAINS(permissions,JSON_ARRAY('business.read','business.write','payment.write'))))
        """, financeDescription);
    seed("财务", financeDescription, List.of("order.read", "order.items.read", "payment.read"));
    seed("待授权", "飞书新成员，等待管理员分配角色", List.of());
    seed("销售", "维护客户、产品及订单，登记收款与核销", List.of("business.read", "business.write", "payment.write"));
    // Existing administrators receive newly introduced module permissions as well.
    // Other roles retain their configured grants and can be assigned these separately.
    for (String permission : List.of("order.read", "order.items.read", "payment.read", "dashboard.read", "dashboard.targets.manage", "retail.read", "retail.manage"))
      db.jdbc().update("UPDATE roles SET permissions=JSON_ARRAY_APPEND(permissions,'$',?) WHERE name='管理员' AND NOT JSON_CONTAINS(permissions,JSON_QUOTE(?))",
          permission, permission);
  }

  private void seed(String name, String desc, List<String> ps) {
    db.jdbc()
        .update(
            "INSERT IGNORE INTO roles(name,description,permissions,builtin) VALUES(?,?,?,TRUE)",
            name,
            desc,
            db.encode(ps));
  }

  public long accountCount() {
    return db.jdbc().queryForObject("SELECT count(*) FROM users", Long.class);
  }

  private String text(JsonNode n, String key) {
    return n.path(key).asText("");
  }

  private String nullable(JsonNode n, String key) {
    String value = text(n, key);
    return value.isBlank() ? null : value;
  }

  private void credentials(String name, String password, String role, boolean update) {
    require(password.length() >= 8, "密码至少8位");
    String salt = UUID.randomUUID().toString(), hash = passwords.hash(password, salt);
    if (update)
      db.jdbc()
          .update("UPDATE users SET salt=?,password=?,role=? WHERE name=?", salt, hash, role, name);
    else
      db.jdbc()
          .update(
              "INSERT INTO users(name,salt,password,role) VALUES(?,?,?,?)", name, salt, hash, role);
  }

  @Transactional
  public void setup(JsonNode body) {
    db.state(true);
    require(accountCount() == 0, "已完成初始化");
    require(!text(body, "name").isBlank(), "请填写账户");
    credentials(text(body, "name"), text(body, "password"), "管理员", false);
  }

  @Transactional
  public void legacyCreate(JsonNode body, Actor actor) {
    require(
        List.of("管理员", "财务", "销售").contains(text(body, "role")) && !text(body, "name").isBlank(),
        "账户或角色无效");
    credentials(text(body, "name"), text(body, "password"), text(body, "role"), false);
    db.audit(actor.name(), "创建账户 " + text(body, "name"));
  }

  public List<Map<String, Object>> legacyUsers() {
    return db.rows("SELECT name,role FROM users");
  }

  public List<Map<String, Object>> users() {
    return db.rows(
        "SELECT u.name,u.role,COALESCE(p.display_name,u.name) AS"
            + " displayName,COALESCE(p.status,'启用') AS status,COALESCE(p.email,'') AS"
            + " email,COALESCE(p.phone,'') AS phone,p.department_id AS departmentId,d.name AS"
            + " department,p.created_at AS createdAt,COALESCE(f.open_id,'') AS openId,COALESCE(f.feishu_user_id,'') AS feishuUserId FROM users u LEFT JOIN user_profiles p ON"
            + " p.name=u.name LEFT JOIN departments d ON d.id=p.department_id LEFT JOIN feishu_identities f ON f.user_name=u.name AND f.app_id=? ORDER BY p.created_at"
            + " DESC,u.name", feishuAppId);
  }

  public List<String> memberNames() {
    return db.jdbc().queryForList("""
        SELECT DISTINCT COALESCE(p.display_name,u.name) AS displayName
        FROM users u LEFT JOIN user_profiles p ON p.name=u.name
        WHERE COALESCE(p.status,'启用')='启用' AND COALESCE(p.display_name,u.name)<>''
        ORDER BY displayName
        """, String.class);
  }

  @Transactional
  public void saveUser(JsonNode b, Actor actor) {
    String name = text(b, "name").trim(),
        display = text(b, "displayName").trim(),
        role = text(b, "role"),
        status = text(b, "status").equals("停用") ? "停用" : "启用",
        department = nullable(b, "departmentId");
    require(
        name.matches("[\\w\\p{IsHan}.@-]{2,50}") && !display.isBlank() && display.length() <= 100,
        "请填写有效账户和姓名");
    db.state(true);
    var all =
        db.rows(
            "SELECT u.name,u.role,p.department_id,COALESCE(p.status,'启用') AS status FROM users u LEFT JOIN"
                + " user_profiles p ON p.name=u.name FOR UPDATE");
    var old = all.stream().filter(u -> name.equals(u.get("name"))).findFirst();
    boolean create = text(b, "action").equals("create");
    require(create ? old.isEmpty() : old.isPresent(), create ? "账户已存在" : "账户不存在");
    require(!db.rows("SELECT name FROM roles WHERE name=?", role).isEmpty(), "角色不存在");
    if (old.isPresent()
        && "管理员".equals(old.get().get("role"))
        && "启用".equals(old.get().get("status"))
        && (!role.equals("管理员") || status.equals("停用")))
      require(
          all.stream()
                  .filter(u -> "管理员".equals(u.get("role")) && "启用".equals(u.get("status")))
                  .count()
              > 1,
          "至少保留一个启用的管理员");
    if (department != null)
      require(
          !db.rows("SELECT id FROM departments WHERE id=? AND status='启用'", department).isEmpty(),
          "请选择启用的部门");
    require(text(b, "email").length() <= 191 && text(b, "phone").length() <= 32, "联系方式过长");
    if (create || !text(b, "password").isEmpty())
      credentials(name, text(b, "password"), role, !create);
    else db.jdbc().update("UPDATE users SET role=? WHERE name=?", role, name);
    db.jdbc()
        .update(
            "INSERT INTO user_profiles(name,display_name,email,phone,department_id,status)"
                + " VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                + " display_name=VALUES(display_name),email=VALUES(email),phone=VALUES(phone),department_id=VALUES(department_id),status=VALUES(status)",
            name,
            display,
            text(b, "email"),
            text(b, "phone"),
            department,
            status);
    if (old.isPresent() && (!Objects.equals(department, old.get().get("department_id"))
        || ("管理员".equals(role) && !role.equals(old.get().get("role")))))
      OrderScopeService.removeGrant(db, name);
    // Durable sessions are revoked in the same transaction as the account change.
    if (!create && (!text(b, "password").isEmpty() || status.equals("停用")) && auth != null)
      auth.revokeUser(name);
    db.audit(actor.name(), (create ? "创建用户 " : "编辑用户 ") + name);
  }

  public List<Map<String, Object>> roles() {
    var rows =
        db.rows(
            "SELECT r.*, (SELECT COUNT(*) FROM users u WHERE u.role=r.name) AS members FROM roles r"
                + " ORDER BY builtin DESC,name");
    rows.forEach(r -> r.put("permissions", db.parse(r.get("permissions").toString())));
    return rows;
  }

  @Transactional
  public void saveRole(JsonNode b, Actor actor) {
    String name = text(b, "name").trim(), desc = text(b, "description");
    require(!name.isEmpty() && name.length() <= 30 && desc.length() <= 255, "角色名称1–30字，描述不超过255字");
    var ps = b.path("permissions");
    require(ps.isArray(), "权限设置无效");
    var selected = new LinkedHashSet<String>();
    ps.forEach(
        p -> {
          require(PERMISSIONS.containsKey(p.asText()), "权限设置无效");
          selected.add(p.asText());
        });
    db.state(true);
    var rows = db.rows("SELECT name FROM roles WHERE name=? FOR UPDATE", name);
    boolean create = text(b, "action").equals("create");
    require(create ? rows.isEmpty() : !rows.isEmpty(), create ? "角色已存在" : "角色不存在");
    require(!name.equals("管理员"), "管理员角色的完整权限不可修改");
    db.jdbc()
        .update(
            "INSERT INTO roles(name,description,permissions,builtin) VALUES(?,?,?,FALSE) ON"
                + " DUPLICATE KEY UPDATE"
                + " description=VALUES(description),permissions=VALUES(permissions)",
            name,
            desc,
            db.encode(selected));
    db.audit(actor.name(), "保存角色 " + name);
  }

  public List<Map<String, Object>> departments() {
    var rows =
        db.rows(
            "SELECT d.*,parent.name AS parentName,(SELECT COUNT(*) FROM user_profiles p WHERE"
                + " p.department_id=d.id) AS members FROM departments d LEFT JOIN departments"
                + " parent ON parent.id=d.parent_id ORDER BY d.created_at,d.name");
    rows.forEach(d -> d.put("parentId", d.get("parent_id")));
    return rows;
  }

  @Transactional
  public void saveDepartment(JsonNode b, Actor actor) {
    db.state(true);
    String id = text(b, "id").isBlank() ? UUID.randomUUID().toString() : text(b, "id"),
        name = text(b, "name").trim(),
        manager = text(b, "manager"),
        parent = nullable(b, "parentId"),
        status = text(b, "status").equals("停用") ? "停用" : "启用";
    require(
        !name.isEmpty() && name.length() <= 100 && manager.length() <= 100,
        "请填写部门名称，名称及负责人不超过100字");
    var all = db.rows("SELECT * FROM departments");
    if (!text(b, "id").isBlank())
      require(all.stream().anyMatch(d -> id.equals(d.get("id"))), "部门不存在");
    require(
        all.stream()
            .noneMatch(
                d ->
                    !id.equals(d.get("id"))
                        && name.equals(d.get("name"))
                        && Objects.equals(parent, d.get("parent_id"))),
        "同级部门名称不能重复");
    if (parent != null) {
      var seen = new HashSet<String>();
      seen.add(id);
      String current = parent;
      boolean first = true;
      while (current != null) {
        String cursor = current;
        var d = all.stream().filter(x -> cursor.equals(x.get("id"))).findFirst();
        require(d.isPresent() && (!first || "启用".equals(d.get().get("status"))), "请选择启用的上级部门");
        require(seen.add(current), "上级部门不能选择自身或下级部门");
        current = (String) d.get().get("parent_id");
        first = false;
      }
    }
    if (status.equals("停用"))
      require(
          db.rows(
                      "SELECT name FROM user_profiles WHERE department_id=? AND status='启用' LIMIT"
                          + " 1",
                      id)
                  .isEmpty()
              && all.stream()
                  .noneMatch(d -> id.equals(d.get("parent_id")) && "启用".equals(d.get("status"))),
          "部门仍有启用用户或下级部门，请先调整");
    db.jdbc()
        .update(
            "INSERT INTO departments(id,name,parent_id,manager,status) VALUES(?,?,?,?,?) ON"
                + " DUPLICATE KEY UPDATE"
                + " name=VALUES(name),parent_id=VALUES(parent_id),manager=VALUES(manager),status=VALUES(status)",
            id,
            name,
            parent,
            manager,
            status);
    db.audit(actor.name(), "保存部门 " + name);
  }

  public List<JsonNode> audit(Actor actor) {
    return TaxOrderAccess.visibleAudits(db.documents("audit", true, 500), db.state(false), actor);
  }
}
