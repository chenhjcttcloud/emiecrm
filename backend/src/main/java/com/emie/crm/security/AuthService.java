package com.emie.crm.security;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.UriUtils;

@Service
public class AuthService {
  public static final long SESSION_MAX_AGE_SECONDS = 30L * 86400;
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String USER = "SELECT u.name,u.role,u.salt,u.password,COALESCE(p.status,'启用') AS status,"
      + " d.name AS active_department,d.id AS active_department_id FROM users u LEFT JOIN user_profiles p ON p.name=u.name"
      + " LEFT JOIN departments d ON d.id=p.department_id AND d.status='启用' WHERE u.name=?";
  private final CrmRepository db;
  private final PasswordCodec passwords;
  private final boolean loginRequired;
  private final boolean feishuEnabled;
  private final Clock clock;
  private static final String VIEW_HEADER = "X-CRM-View-As";
  // These queries take a request body. Match only the handler selected by Spring.
  private static final Set<String> VIEW_QUERIES = Set.of("/api/jst/inventory",
      "/api/jst/settlements/candidates", "/api/jst/settlements/preview",
      "/api/customers/import/parse", "/api/customers/import/preview");
  private String viewAppId = "", viewOpenId = "";
  @Autowired private com.emie.crm.service.OrderScopeService scopes;
  private record Session(String name, String role, long expiresAt, boolean canDeclareOverseasTax, String department) {
    Session(Map<String, Object> user, long expiresAt) {
      this(user.get("name").toString(), user.get("role").toString(), expiresAt,
          "海外事业部".equals(user.get("active_department")), Objects.toString(user.get("active_department_id"), ""));
    }
  }

  @Autowired
  public AuthService(
      CrmRepository db, PasswordCodec passwords, @Value("${CRM_REQUIRE_LOGIN:0}") String mode,
      @Value("${CRM_FEISHU_ENABLED:0}") String feishuEnabled) {
    this(db, passwords, mode, feishuEnabled, Clock.systemUTC());
  }

  AuthService(CrmRepository db, PasswordCodec passwords, String mode, String feishuEnabled, Clock clock) {
    this.db = db;
    this.passwords = passwords;
    this.feishuEnabled = "1".equals(feishuEnabled);
    this.loginRequired = "1".equals(mode) || this.feishuEnabled;
    this.clock = clock;
  }

  @Autowired
  void configurePersonView(@Value("${CRM_FEISHU_APP_ID:}") String appId,
      @Value("${CRM_VIEW_AS_OPEN_ID:}") String openId,
      @Value("${CRM_PASSWORD_LOGIN_ENABLED:0}") String passwordLogin) {
    viewAppId = appId;
    viewOpenId = feishuEnabled && "0".equals(passwordLogin) ? openId : "";
  }

  public boolean loginRequired() {
    return loginRequired;
  }

  public Set<String> permissions(String role) {
    var rows = db.rows("SELECT permissions FROM roles WHERE name=?", role);
    var result = new HashSet<String>();
    if (!rows.isEmpty())
      db.parse(rows.getFirst().get("permissions").toString()).forEach(p -> result.add(p.asText()));
    return result;
  }

  // Always check the original Bearer account. Neither role nor display name grants access.
  private boolean canSwitchView(String name, String role) {
    if (viewOpenId.isBlank() || viewAppId.isBlank() || "待授权".equals(role)) return false;
    var bindings = db.rows("SELECT app_id,open_id,user_name FROM feishu_identities WHERE app_id=? AND open_id=?",
        viewAppId, viewOpenId);
    if (bindings.size() != 1) return false;
    var binding = bindings.getFirst();
    return viewAppId.equals(binding.get("app_id")) && viewOpenId.equals(binding.get("open_id"))
        && name.equals(binding.get("user_name"));
  }

  private void requireViewer(Session session) {
    if (session == null) throw new ApiException(401, "请先登录");
    if (!canSwitchView(session.name(), session.role())) throw new ApiException(403, "无权切换人员视角");
  }

  public List<Map<String, Object>> viewUsers(HttpServletRequest req) {
    var login = session(bearer(req));
    requireViewer(login);
    return db.rows("""
        SELECT u.name,COALESCE(p.display_name,u.name) AS displayName,u.role,COALESCE(d.name,'') AS department
        FROM users u LEFT JOIN user_profiles p ON p.name=u.name
        LEFT JOIN departments d ON d.id=p.department_id AND d.status='启用'
        WHERE u.name<>? AND COALESCE(p.status,'启用')='启用' AND u.role<>'待授权'
        ORDER BY displayName,u.name
        """, login.name());
  }

  private Session viewTarget(Session login, String encoded) {
    requireViewer(login);
    String name;
    try {
      name = UriUtils.decode(encoded, StandardCharsets.UTF_8);
    } catch (IllegalArgumentException invalid) {
      throw new ApiException(400, "人员视角参数无效");
    }
    if (name.isBlank() || name.length() > 191 || name.equals(login.name()))
      throw new ApiException(403, "请选择其他已授权的人员");
    var rows = db.rows(USER, name);
    if (rows.size() != 1 || !active(rows.getFirst()) || !name.equals(rows.getFirst().get("name"))
        || "待授权".equals(rows.getFirst().get("role")))
      throw new ApiException(403, "该人员已停用或未授权，请返回本人视角");
    // Request-local identity only. No target credential is issued or persisted.
    return new Session(rows.getFirst(), login.expiresAt());
  }

  public Actor actor(HttpServletRequest req) {
    // Business requests remain Bearer-only. A remember-login cookie is never read here.
    var session = session(bearer(req));
    String target = req.getHeader(VIEW_HEADER);
    if (target != null) {
      session = viewTarget(session, target);
      boolean query = "POST".equals(req.getMethod())
          && req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String pattern
          && VIEW_QUERIES.contains(pattern);
      if (!"GET".equals(req.getMethod()) && !"HEAD".equals(req.getMethod()) && !query)
        throw new ApiException(403, "人员视角为只读，请返回本人后操作");
    }
    if (session == null) {
      if (!loginRequired) return new Actor("本地工作台", "管理员", permissions("管理员"));
      throw new ApiException(401, "请先登录");
    }
    var scope = scopes == null ? ShopScope.unrestricted() : scopes.resolve(session.name(), session.role(), session.department());
    return new Actor(session.name(), session.role(), permissions(session.role()), session.canDeclareOverseasTax(), scope, session.department());
  }

  public Map<String, Object> login(JsonNode body) {
    var rows = db.rows(USER, body.path("name").asText());
    if (rows.isEmpty()) throw new ApiException("账户或密码不正确");
    var row = rows.getFirst();
    if ("停用".equals(row.get("status"))) throw new ApiException("账户已停用");
    if (!passwords.matches(
        body.path("password").asText(), row.get("salt").toString(), row.get("password").toString()))
      throw new ApiException("账户或密码不正确");
    // Bind the authenticated credential version, not a later version read after a concurrent reset.
    return issue(row);
  }

  public Map<String, Object> currentUser(HttpServletRequest req) {
    var actor = actor(req);
    boolean viewingAs = req.getHeader(VIEW_HEADER) != null;
    var rows = db.rows("SELECT display_name FROM user_profiles WHERE name=?", actor.name());
    return Map.ofEntries(
        Map.entry("name", actor.name()),
        Map.entry("canSwitchView", viewingAs || canSwitchView(actor.name(), actor.role())),
        Map.entry("viewingAs", viewingAs),
        Map.entry("departmentId", actor.departmentId()),
        Map.entry("displayName", rows.isEmpty() ? actor.name() : rows.getFirst().get("display_name")),
        Map.entry("role", actor.role()), Map.entry("permissions", actor.permissions()),
        Map.entry("pending", "待授权".equals(actor.role())),
        Map.entry("canDeclareOverseasTax", actor.canDeclareOverseasTax()),
        Map.entry("canViewOverseasTax", actor.canViewOverseasTax()),
        Map.entry("shopRestricted", actor.shopRestricted()),
        Map.entry("orderScopeRevision", actor.scope().revision()),
        Map.entry("orderAssignmentKey", actor.scope().assignmentKey()),
        Map.entry("orderShops", actor.scope().choices()),
        Map.entry("orderScopeEnabled", actor.scope().enabled()));
  }

  public Map<String, Object> createSession(String name) {
    var rows = db.rows(USER, name);
    if (rows.size() != 1 || !active(rows.getFirst())) throw new ApiException(401, "账户已停用或失效");
    return issue(rows.getFirst());
  }

  public Map<String, Object> restoreSession(String token) {
    var session = session(token);
    if (session == null) throw new ApiException(401, "登录已失效，请重新登录");
    return response(token, session);
  }

  private Map<String, Object> issue(Map<String, Object> user) {
    if (!active(user)) throw new ApiException(401, "账户已停用或失效");
    String name = user.get("name").toString();
    byte[] random = new byte[32];
    RANDOM.nextBytes(random);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    long createdAt = clock.millis(), expiresAt = Math.addExact(createdAt, SESSION_MAX_AGE_SECONDS * 1000);
    int inserted = db.jdbc().update("INSERT INTO auth_sessions(token_hash,user_name,credential_stamp,created_at,expires_at) VALUES(?,?,?,?,?)",
        sha256(token), name, credentialStamp(user), createdAt, expiresAt);
    if (inserted != 1) throw new ApiException(503, "登录会话暂未保存，请稍后重试");
    return response(token, new Session(user, expiresAt));
  }

  private Map<String, Object> response(String token, Session session) {
    return Map.of("token", token, "user", Map.of("name", session.name(), "role", session.role()),
        "expiresAt", session.expiresAt());
  }

  private Session session(String token) {
    if (!validToken(token)) return null;
    var rows = db.rows("SELECT user_name,credential_stamp,expires_at FROM auth_sessions WHERE token_hash=?", sha256(token));
    if (rows.isEmpty()) return null;
    if (rows.size() != 1) throw new ApiException(401, "登录会话无效");
    var saved = rows.getFirst();
    if (!(saved.get("expires_at") instanceof Number expiration) || expiration.longValue() <= clock.millis()
        || !(saved.get("user_name") instanceof String name) || name.isBlank()
        || !(saved.get("credential_stamp") instanceof String stamp) || !stamp.matches("[0-9a-f]{64}")) {
      revokeSession(token);
      return null;
    }
    var users = db.rows(USER, name);
    if (users.size() != 1 || !active(users.getFirst()) || !MessageDigest.isEqual(
        stamp.getBytes(StandardCharsets.US_ASCII), credentialStamp(users.getFirst()).getBytes(StandardCharsets.US_ASCII))) {
      revokeSession(token);
      return null;
    }
    return new Session(users.getFirst(), expiration.longValue());
  }

  private static boolean active(Map<String, Object> user) {
    return "启用".equals(user.get("status")) && user.get("name") instanceof String name && !name.isBlank()
        && user.get("role") instanceof String role && !role.isBlank()
        && user.get("salt") instanceof String salt && !salt.isBlank()
        && user.get("password") instanceof String password && !password.isBlank();
  }

  private static String credentialStamp(Map<String, Object> user) {
    return sha256(user.get("name") + "\0" + user.get("salt") + "\0" + user.get("password"));
  }

  private static String sha256(String value) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256不可用");
    }
  }

  private static boolean validToken(String token) {
    return token != null && token.matches("[A-Za-z0-9_-]{43}");
  }

  private static String bearer(HttpServletRequest req) {
    String token = req.getHeader("Authorization");
    return token != null && token.startsWith("Bearer ") ? token.substring(7) : "";
  }

  public void revokeSession(String token) {
    if (validToken(token)) db.jdbc().update("DELETE FROM auth_sessions WHERE token_hash=?", sha256(token));
  }

  public void revokeUser(String name) {
    db.jdbc().update("DELETE FROM auth_sessions WHERE user_name=?", name);
  }

  public void logout(HttpServletRequest req) {
    revokeSession(bearer(req));
  }
}
