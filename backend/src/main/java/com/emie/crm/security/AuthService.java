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

@Service
public class AuthService {
  public static final long SESSION_MAX_AGE_SECONDS = 30L * 86400;
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final String USER = "SELECT u.name,u.role,u.salt,u.password,COALESCE(p.status,'启用') AS status,"
      + " d.name AS active_department FROM users u LEFT JOIN user_profiles p ON p.name=u.name"
      + " LEFT JOIN departments d ON d.id=p.department_id AND d.status='启用' WHERE u.name=?";
  private final CrmRepository db;
  private final PasswordCodec passwords;
  private final boolean loginRequired;
  private final Clock clock;
  private record Session(String name, String role, long expiresAt, boolean canDeclareOverseasTax) {
    Session(Map<String, Object> user, long expiresAt) {
      this(user.get("name").toString(), user.get("role").toString(), expiresAt,
          "海外事业部".equals(user.get("active_department")));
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
    this.loginRequired = "1".equals(mode) || "1".equals(feishuEnabled);
    this.clock = clock;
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

  public Actor actor(HttpServletRequest req) {
    // Business requests remain Bearer-only. A remember-login cookie is never read here.
    var session = session(bearer(req));
    if (session == null) {
      if (!loginRequired) return new Actor("本地工作台", "管理员", permissions("管理员"));
      throw new ApiException(401, "请先登录");
    }
    return new Actor(session.name(), session.role(), permissions(session.role()), session.canDeclareOverseasTax());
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
    var rows = db.rows("SELECT display_name FROM user_profiles WHERE name=?", actor.name());
    return Map.of("name", actor.name(), "displayName", rows.isEmpty() ? actor.name() : rows.getFirst().get("display_name"),
        "role", actor.role(), "permissions", actor.permissions(), "pending", "待授权".equals(actor.role()),
        "canDeclareOverseasTax", actor.canDeclareOverseasTax());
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
