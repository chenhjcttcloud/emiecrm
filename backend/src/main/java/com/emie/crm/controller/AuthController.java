package com.emie.crm.controller;

import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.*;
import com.emie.crm.service.SystemService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import com.emie.crm.common.exception.ApiException;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class AuthController {
  private final AuthService auth;
  private final SystemService system;
  private final CrmRepository db;
  private final boolean passwordLoginEnabled;
  private final RememberedLoginCookie cookies;

  public AuthController(AuthService auth, SystemService system, CrmRepository db, @Value("${CRM_PASSWORD_LOGIN_ENABLED:0}") String passwordLoginEnabled,
      RememberedLoginCookie cookies) {
    this.auth = auth;
    this.system = system;
    this.db = db;
    this.passwordLoginEnabled = "1".equals(passwordLoginEnabled);
    this.cookies = cookies;
  }

  @GetMapping("/status")
  public Object status() {
    db.jdbc().queryForObject("SELECT 1", Integer.class);
    return Map.of(
        "loginRequired",
        auth.loginRequired(),
        "setup",
        system.accountCount() > 0,
        "database",
        "mysql",
        "backend",
        "java",
        "testMode",
        "1".equals(System.getenv("CRM_TEST_MODE"))
            && System.getenv().getOrDefault("CRM_DB_NAME", "").endsWith("_test"));
  }

  @PostMapping("/setup")
  public Object setup(@RequestBody JsonNode body) {
    requirePasswordLogin();
    system.setup(body);
    return Map.of("ok", true);
  }

  @PostMapping("/login")
  public Object login(@RequestBody JsonNode body, HttpServletRequest req, HttpServletResponse response) {
    noStore(response);
    requirePasswordLogin();
    var result = auth.login(body);
    cookies.remember(req, response, result.get("token").toString(), AuthService.SESSION_MAX_AGE_SECONDS);
    return result;
  }

  private void requirePasswordLogin() {
    if (!passwordLoginEnabled) throw new ApiException(403, "账号密码登录已关闭，请使用飞书登录");
  }

  @GetMapping("/me")
  public Object me(HttpServletRequest req, HttpServletResponse response) {
    noStore(response);
    return auth.currentUser(req);
  }

  @GetMapping("/auth/view-users")
  public Object viewUsers(HttpServletRequest req, HttpServletResponse response) {
    noStore(response);
    return auth.viewUsers(req);
  }

  @PostMapping("/logout")
  public Object logout(HttpServletRequest req, HttpServletResponse response) {
    noStore(response);
    String authorization = req.getHeader("Authorization");
    // Existing Bearer clients keep their explicit authorization contract. Cookie-only
    // logout requires a same-origin JSON request with the session-intent header.
    if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() <= 7)
      cookies.requireSessionIntent(req);
    // Preserve the remembered identity if either durable revocation fails, so a
    // retry can still revoke it instead of reporting success with no credential.
    auth.logout(req);
    auth.revokeSession(cookies.token(req));
    cookies.clear(req, response);
    return Map.of("ok", true);
  }

  private void noStore(HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Referrer-Policy", "no-referrer");
  }

  @GetMapping("/users")
  public Object users(HttpServletRequest req) {
    auth.actor(req).require("system.manage");
    return system.legacyUsers();
  }

  @PostMapping("/users")
  public Object create(@RequestBody JsonNode body, HttpServletRequest req) {
    var actor = auth.actor(req);
    actor.require("system.manage");
    system.legacyCreate(body, actor);
    return system.legacyUsers();
  }
}
