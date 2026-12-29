package com.emie.crm.security;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.repository.CrmRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AuthServiceTest {
  private static final class MutableClock extends Clock {
    long now = 1_700_000_000_000L;
    @Override public ZoneId getZone() { return ZoneOffset.UTC; }
    @Override public Clock withZone(ZoneId zone) { return this; }
    @Override public Instant instant() { return Instant.ofEpochMilli(now); }
    @Override public long millis() { return now; }
  }

  /** Durable JDBC rows shared by independent services, never by an authentication cache. */
  private static final class SessionDatabase {
    final CrmRepository db = mock(CrmRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final PasswordCodec passwords = mock(PasswordCodec.class);
    final ObjectMapper mapper = new ObjectMapper();
    final MutableClock clock = new MutableClock();
    final Map<String, Map<String, Object>> users = new HashMap<>(), sessions = new HashMap<>();
    final Map<String, String> roles = new HashMap<>();
    boolean failReads, failWrites, zeroInsert;

    SessionDatabase() {
      users.put("member", new HashMap<>(Map.of("name", "member", "role", "销售", "status", "启用", "salt", "salt-1", "password", "hash-1")));
      roles.put("销售", "[\"business.read\"]"); roles.put("财务", "[\"business.read\",\"payment.write\"]"); roles.put("管理员", "[\"system.manage\"]");
      when(db.jdbc()).thenReturn(jdbc);
      when(db.parse(anyString())).thenAnswer(call -> mapper.readTree((String) call.getArgument(0)));
      when(db.rows(anyString(), anyString())).thenAnswer(call -> {
        if (failReads) throw new IllegalStateException("database unavailable");
        String sql = call.getArgument(0), key = call.getArgument(1); Map<String, Object> row;
        if (sql.startsWith("SELECT u.name,u.role,u.salt,u.password")) row = users.get(key);
        else if (sql.startsWith("SELECT user_name,credential_stamp,expires_at FROM auth_sessions")) row = sessions.get(key);
        else if (sql.equals("SELECT permissions FROM roles WHERE name=?")) row = roles.containsKey(key) ? Map.of("permissions", roles.get(key)) : null;
        else if (sql.equals("SELECT display_name FROM user_profiles WHERE name=?")) row = users.containsKey(key) ? Map.of("display_name", "成员姓名") : null;
        else throw new AssertionError("Unexpected authentication query");
        return row == null ? List.of() : List.of(new HashMap<>(row));
      });
      when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> {
        if (failWrites) throw new IllegalStateException("database unavailable");
        String sql = call.getArgument(0); Object[] values = (Object[]) call.getRawArguments()[1];
        if (sql.startsWith("INSERT INTO auth_sessions")) {
          if (zeroInsert) return 0;
          var row = new HashMap<String, Object>(); row.put("user_name", values[1]); row.put("credential_stamp", values[2]);
          row.put("created_at", values[3]); row.put("expires_at", values[4]);
          assertNull(sessions.putIfAbsent((String) values[0], row)); return 1;
        }
        if (sql.equals("DELETE FROM auth_sessions WHERE token_hash=?")) return sessions.remove(values[0]) == null ? 0 : 1;
        if (sql.equals("DELETE FROM auth_sessions WHERE user_name=?")) {
          int before = sessions.size(); sessions.values().removeIf(row -> values[0].equals(row.get("user_name"))); return before - sessions.size();
        }
        throw new AssertionError("Unexpected authentication write");
      });
      when(passwords.matches("correct", "salt-1", "hash-1")).thenReturn(true);
    }
    AuthService service() { return new AuthService(db, passwords, "1", "0", clock); }
    String token(AuthService service) { return service.createSession("member").get("token").toString(); }
    void denied(AuthService service, String token) {
      assertEquals(401, assertThrows(ApiException.class, () -> service.actor(request(token))).status());
      assertEquals(401, assertThrows(ApiException.class, () -> service.restoreSession(token)).status());
    }
  }

  private static MockHttpServletRequest request(String token) {
    var request = new MockHttpServletRequest(); if (token != null) request.addHeader("Authorization", "Bearer " + token); return request;
  }

  private static MockHttpServletRequest preview(String token, String name) {
    var req = request(token);
    req.setMethod("GET");
    req.addHeader("X-CRM-View-As", name);
    return req;
  }

  @Test void previewRequiresFeishuOnlyLoginAnExplicitBindingAndARealBearer() {
    var database = new SessionDatabase();
    var token = database.token(database.service());
    var req = preview(token, "other");
    for (String[] config : List.of(new String[]{"0","app","openid","0"}, new String[]{"1","","openid","0"},
        new String[]{"1","app","","0"}, new String[]{"1","app","openid","1"})) {
      var service = new AuthService(database.db, database.passwords, "1", config[0], database.clock);
      service.configurePersonView(config[1], config[2], config[3]);
      assertEquals(false, service.currentUser(request(token)).get("canSwitchView"));
      assertEquals(403, assertThrows(ApiException.class, () -> service.viewUsers(request(token))).status());
      assertEquals(403, assertThrows(ApiException.class, () -> service.actor(req)).status());
    }
    var local = new AuthService(database.db, database.passwords, "0", "0", database.clock);
    local.configurePersonView("app", "openid", "0");
    assertEquals(401, assertThrows(ApiException.class, () -> local.actor(preview(null, "other"))).status());
    assertEquals(401, assertThrows(ApiException.class, () -> local.viewUsers(request(null))).status());
  }

  @Test void previewRechecksBothAccountsWithoutReplacingTheLoginOrAllowingWrites() {
    var database = new SessionDatabase();
    var service = new AuthService(database.db, database.passwords, "1", "1", database.clock);
    service.configurePersonView("app", "openid", "0");
    when(database.db.rows(startsWith("SELECT app_id,open_id,user_name"), eq("app"), eq("openid")))
        .thenReturn(List.of(Map.of("user_name", "member", "app_id", "app", "open_id", "openid")));
    var target = new HashMap<>(database.users.get("member"));
    target.put("name", "other");
    target.put("role", "管理员");
    database.users.put("other", target);
    var token = database.token(service);
    var req = preview(token, "other");
    assertEquals(Set.of("system.manage"), service.actor(req).permissions());
    target.put("role", "财务");
    assertEquals(Set.of("business.read","payment.write"), service.actor(req).permissions());
    for (String method : List.of("POST","PUT","PATCH","DELETE")) {
      req.setMethod(method);
      assertEquals(403, assertThrows(ApiException.class, () -> service.actor(req)).status());
    }
    req.setMethod("POST");
    req.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/jst/inventory");
    assertEquals("other", service.actor(req).name());
    req.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/jst/settlements");
    assertEquals(403, assertThrows(ApiException.class, () -> service.actor(req)).status());
    req.setMethod("GET");
    for (String invalid : List.of("", "member", "missing"))
      assertEquals(403, assertThrows(ApiException.class, () -> service.actor(preview(token, invalid))).status());
    assertEquals(400, assertThrows(ApiException.class, () -> service.actor(preview(token, "%xy"))).status());
    target.put("role", "待授权");
    assertEquals(403, assertThrows(ApiException.class, () -> service.actor(req)).status());
    assertEquals("member", service.actor(request(token)).name());
    assertEquals(1, database.sessions.size());
    target.put("role", "销售");
    database.users.get("member").put("role", "待授权");
    assertEquals(403, assertThrows(ApiException.class, () -> service.actor(req)).status());
    database.users.get("member").put("status", "停用");
    assertEquals(401, assertThrows(ApiException.class, () -> service.actor(req)).status());
    assertTrue(database.sessions.isEmpty());
  }

  @Test void independentlyConstructedServicesRestoreTheSameDurableSessionWithoutRotation() {
    var database = new SessionDatabase(); var first = database.service(); var issued = first.createSession("member");
    String token = issued.get("token").toString(); var afterRestart = database.service();
    assertEquals(issued, afterRestart.restoreSession(token)); assertEquals("member", afterRestart.actor(request(token)).name());
    assertEquals(1, database.sessions.size()); assertEquals(issued, first.restoreSession(token));
  }

  @Test void persistentRowsContainOnlyTheTokenHashAndCredentialStamp() {
    var database = new SessionDatabase(); String token = database.token(database.service());
    assertTrue(token.matches("[A-Za-z0-9_-]{43}")); assertEquals(32, Base64.getUrlDecoder().decode(token).length);
    String key = database.sessions.keySet().iterator().next(); assertTrue(key.matches("[0-9a-f]{64}")); assertNotEquals(token, key);
    var row = database.sessions.get(key); assertTrue(row.get("credential_stamp").toString().matches("[0-9a-f]{64}"));
    assertFalse(row.toString().contains(token)); assertFalse(row.toString().contains("salt-1")); assertFalse(row.toString().contains("hash-1"));
    assertEquals(Set.of("user_name", "credential_stamp", "created_at", "expires_at"), row.keySet());
  }

  @Test void thirtyDayExpiryIsFixedAndTheExactBoundaryIsNoLongerAuthenticated() {
    var database = new SessionDatabase(); var service = database.service(); long created = database.clock.now;
    var issued = service.createSession("member"); String token = issued.get("token").toString();
    long expires = created + AuthService.SESSION_MAX_AGE_SECONDS * 1000;
    assertEquals(30L * 86400, AuthService.SESSION_MAX_AGE_SECONDS); assertEquals(expires, issued.get("expiresAt"));
    database.clock.now = expires - 1; assertEquals(expires, service.restoreSession(token).get("expiresAt"));
    assertEquals("member", service.actor(request(token)).name()); database.clock.now = expires;
    database.denied(database.service(), token); assertTrue(database.sessions.isEmpty());
  }

  @Test void logoutRevokesOnlyItsOwnSessionAcrossInstancesAndIsIdempotent() {
    var database = new SessionDatabase(); var first = database.service(); var second = database.service();
    String a = database.token(first), b = database.token(second);
    first.logout(request(a)); first.logout(request(a)); first.logout(new MockHttpServletRequest()); database.denied(second, a);
    assertEquals("member", second.actor(request(b)).name()); assertEquals(b, second.restoreSession(b).get("token"));
    first.revokeSession(b); database.denied(second, b); assertTrue(database.sessions.isEmpty());
  }

  @Test void administratorRevocationDeletesEverySessionOfOnlyThatUser() {
    var database = new SessionDatabase(); var service = database.service(); String a = database.token(service), b = database.token(service);
    var another = new HashMap<>(database.users.get("member")); another.put("name", "other"); database.users.put("other", another);
    String other = service.createSession("other").get("token").toString(); service.revokeUser("member");
    database.denied(database.service(), a); database.denied(database.service(), b);
    assertEquals("other", database.service().actor(request(other)).name()); assertEquals(1, database.sessions.size());
  }

  @Test void disabledDeletedOrMalformedUsersCannotUseOrRestoreOldSessions() {
    for (String change : List.of("disabled", "deleted", "unknown-status", "missing-password")) {
      var database = new SessionDatabase(); var service = database.service(); String token = database.token(service);
      switch (change) {
        case "disabled" -> database.users.get("member").put("status", "停用");
        case "deleted" -> database.users.remove("member");
        case "unknown-status" -> database.users.get("member").put("status", "invalid");
        default -> database.users.get("member").remove("password");
      }
      database.denied(database.service(), token); assertTrue(database.sessions.isEmpty());
    }
  }

  @Test void changedCredentialsInvalidateTheOldTokenEvenWithoutAnExplicitDelete() {
    var database = new SessionDatabase(); var service = database.service(); String token = database.token(service);
    database.users.get("member").put("salt", "new-salt"); database.users.get("member").put("password", "new-password-hash");
    database.denied(database.service(), token); assertTrue(database.sessions.isEmpty()); String fresh = database.token(service);
    assertNotEquals(token, fresh); assertEquals(fresh, database.service().restoreSession(fresh).get("token"));
  }

  @Test void passwordResetDuringLoginCannotAttachTheNewCredentialStampToAnOldPassword() {
    var database = new SessionDatabase(); var service = database.service();
    when(database.passwords.matches("correct", "salt-1", "hash-1")).thenAnswer(call -> {
      database.users.get("member").put("salt", "reset-salt"); database.users.get("member").put("password", "reset-hash");
      service.revokeUser("member"); return true;
    });
    var body = database.mapper.createObjectNode().put("name", "member").put("password", "correct");
    String raced = service.login(body).get("token").toString(); database.denied(database.service(), raced); assertTrue(database.sessions.isEmpty());
  }

  @Test void loginVerifiesPasswordsAndCannotIssueForInactiveOrMissingUsers() {
    var database = new SessionDatabase(); var service = database.service();
    var body = database.mapper.createObjectNode().put("name", "member").put("password", "incorrect");
    assertThrows(ApiException.class, () -> service.login(body)); assertTrue(database.sessions.isEmpty()); body.put("password", "correct");
    String token = service.login(body).get("token").toString(); assertEquals("member", service.actor(request(token)).name());
    database.users.get("member").put("status", "停用"); assertThrows(ApiException.class, () -> service.createSession("member"));
    assertThrows(ApiException.class, () -> service.login(body)); assertThrows(ApiException.class, () -> service.createSession("missing"));
  }

  @Test void rolePermissionsAndDisplayNameAreReadFromTheCurrentDatabase() {
    var database = new SessionDatabase(); var service = database.service(); String token = database.token(service);
    assertEquals(Set.of("business.read"), service.actor(request(token)).permissions()); database.users.get("member").put("role", "财务");
    assertEquals("财务", service.actor(request(token)).role()); assertEquals(Set.of("business.read", "payment.write"), service.actor(request(token)).permissions());
    assertEquals("财务", ((Map<?, ?>) service.restoreSession(token).get("user")).get("role"));
    database.roles.put("财务", "[]"); assertTrue(service.actor(request(token)).permissions().isEmpty());
    var user = service.currentUser(request(token)); assertEquals("成员姓名", user.get("displayName"));
    assertEquals("财务", user.get("role")); assertEquals(false, user.get("pending"));
  }

  @Test void taxAccessFollowsTheCurrentEnabledDepartmentEvenOnTheSameAdminSession() {
    var database = new SessionDatabase(); var service = database.service();
    var profile = database.users.get("member");
    profile.put("role", "管理员");
    var req = request(database.token(service));
    assertEquals(false, service.currentUser(req).get("canDeclareOverseasTax"));
    profile.put("active_department", "海外事业部");
    assertTrue(service.actor(req).canDeclareOverseasTax());
    assertEquals(true, service.currentUser(req).get("canDeclareOverseasTax"));
    for (var department : List.of("国内事业部", "海外事业部助理", "")) {
      profile.put("active_department", department);
      assertFalse(service.actor(req).canDeclareOverseasTax());
    }
  }

  @Test void cookiesNeverAuthenticateBusinessRequestsAndFeishuStillRequiresLogin() {
    var database = new SessionDatabase(); String token = database.token(database.service());
    var cookieOnly = new MockHttpServletRequest(); cookieOnly.setCookies(new Cookie("EMIECRM_REMEMBER", token));
    var service = database.service(); assertEquals(401, assertThrows(ApiException.class, () -> service.actor(cookieOnly)).status());
    cookieOnly.addHeader("Authorization", "Basic " + token); assertEquals(401, assertThrows(ApiException.class, () -> service.actor(cookieOnly)).status());
    var feishu = new AuthService(database.db, database.passwords, "0", "1", database.clock);
    assertTrue(feishu.loginRequired()); assertThrows(ApiException.class, () -> feishu.actor(new MockHttpServletRequest()));
  }

  @Test void onlyExplicitUnauthenticatedLocalModeRetainsItsFallback() {
    var database = new SessionDatabase(); var local = new AuthService(database.db, database.passwords, "0", "0", database.clock);
    assertFalse(local.loginRequired()); var actor = local.actor(new MockHttpServletRequest());
    assertEquals("本地工作台", actor.name()); assertEquals("管理员", actor.role()); assertEquals(Set.of("system.manage"), actor.permissions());
  }

  @Test void malformedTokensDoNotReachStorageAndUnknownValidTokensRemainUnauthenticated() {
    var database = new SessionDatabase(); var service = database.service();
    for (String token : new String[]{null, "", UUID.randomUUID().toString(), "a".repeat(42), "a".repeat(44),
        "a".repeat(42) + "=", " " + "a".repeat(43), "a".repeat(43) + "\n"}) {
      assertEquals(401, assertThrows(ApiException.class, () -> service.restoreSession(token)).status()); service.revokeSession(token); service.logout(request(token));
    }
    verify(database.db, never()).rows(startsWith("SELECT user_name"), anyString());
    verify(database.jdbc, never()).update(anyString(), any(Object[].class)); database.denied(service, "a".repeat(43));
  }

  @Test void malformedPersistentSessionMetadataFailsClosed() {
    for (String field : List.of("expires_at", "credential_stamp", "user_name")) {
      var database = new SessionDatabase(); String token = database.token(database.service());
      database.sessions.values().iterator().next().put(field, field.equals("expires_at") ? "not-a-number" : "");
      database.denied(database.service(), token); assertTrue(database.sessions.isEmpty());
    }
  }

  @Test void databaseFailuresNeverAuthenticateOrClaimRevocationSucceeded() {
    var database = new SessionDatabase(); var service = database.service(); String token = database.token(service); database.failReads = true;
    assertThrows(IllegalStateException.class, () -> service.actor(request(token))); assertThrows(IllegalStateException.class, () -> service.restoreSession(token));
    assertThrows(IllegalStateException.class, () -> service.createSession("member")); database.failReads = false; database.failWrites = true;
    assertThrows(IllegalStateException.class, () -> service.createSession("member")); assertThrows(IllegalStateException.class, () -> service.logout(request(token)));
    assertThrows(IllegalStateException.class, () -> service.revokeUser("member")); assertEquals(1, database.sessions.size());
    database.failWrites = false; database.zeroInsert = true; assertEquals(503, assertThrows(ApiException.class, () -> service.createSession("member")).status());
  }
}
