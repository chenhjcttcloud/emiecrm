package com.emie.crm.security;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.common.exception.ApiExceptionHandler;
import com.emie.crm.controller.AuthController;
import com.emie.crm.controller.FeishuAuthController;
import com.emie.crm.controller.RememberedLoginController;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.service.OrderScopeService;
import com.emie.crm.service.SystemService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "CRM_AUTH_SESSION_DB_TEST", matches = "1")
class AuthSessionDatabaseTest {
  private static final String DATABASE = "emiecrm_auth_session_test";
  private final ObjectMapper mapper = new ObjectMapper();
  private JdbcTemplate jdbc;
  private CrmRepository db;
  private PasswordCodec passwords;
  private TransactionTemplate tx;

  @BeforeEach void fixture() {
    var source = new DriverManagerDataSource("jdbc:mysql://emiecrm-order-approval-fixture:3306/" + DATABASE
        + "?allowPublicKeyRetrieval=true&useSSL=false&characterEncoding=UTF-8&connectTimeout=5000&socketTimeout=15000",
        "root", "fixture-only");
    jdbc = new JdbcTemplate(source);
    assertEquals(DATABASE, jdbc.queryForObject("SELECT DATABASE()", String.class));
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
    for (String table : jdbc.queryForList("SHOW TABLES", String.class)) {
      assertTrue(table.matches("[a-z][a-z0-9_]*"));
      jdbc.update("DELETE FROM `" + table + "`");
    }
    db = new CrmRepository(jdbc, mapper);
    passwords = mock(PasswordCodec.class);
    when(passwords.hash(anyString(), anyString())).thenAnswer(call -> "fixture-hash-" + call.getArgument(1));
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    jdbc.update("INSERT INTO state(id,payload) VALUES(1,'{}')");
    jdbc.update("INSERT INTO roles(name,description,permissions) VALUES('销售','','[\"business.read\"]'),"
        + "('财务','','[\"business.read\",\"payment.write\"]'),('待授权','','[]')");
    jdbc.update("INSERT INTO users(name,salt,password,role) VALUES('member','fixture-salt','fixture-hash','销售')");
    jdbc.update("INSERT INTO user_profiles(name,display_name) VALUES('member','测试成员')");
  }

  private AuthService service() {
    return new AuthService(db, passwords, "1", "0");
  }

  private MockMvc http(AuthService auth) {
    var cookies = new RememberedLoginCookie("");
    return MockMvcBuilders.standaloneSetup(new RememberedLoginController(auth, cookies),
        new AuthController(auth, mock(SystemService.class), db, "0", cookies),
        new FeishuAuthController(mock(FeishuClient.class), mock(FeishuIdentityService.class), auth,
            new FeishuLongConnection(mock(FeishuClient.class), "0"), cookies))
        .setControllerAdvice(new ApiExceptionHandler()).build();
  }

  private MockHttpServletRequest bearer(String token) {
    var request = new MockHttpServletRequest();
    request.addHeader("Authorization", "Bearer " + token);
    return request;
  }

  @Test void browserBoundLoginSurvivesANewServerInstanceAndCookieOnlyLogoutRevokesEveryTab() throws Exception {
    var firstService = service();
    var browserSession = new MockHttpSession();
    browserSession.setAttribute("feishu.ticket", "fixture-single-use");
    browserSession.setAttribute("feishu.user", "member");
    browserSession.setAttribute("feishu.ticket.expires", System.currentTimeMillis() + 60_000L);
    var response = http(firstService).perform(post("/api/auth/feishu/exchange").session(browserSession)
        .contentType("application/json").content("{\"ticket\":\"fixture-single-use\"}"))
        .andExpect(status().isOk()).andReturn().getResponse();
    String token = mapper.readTree(response.getContentAsString()).path("token").asText();
    String[] value = response.getHeader("Set-Cookie").split(";", 2)[0].split("=", 2);
    Cookie remembered = new Cookie(value[0], value[1]);
    assertEquals(token, remembered.getValue());
    String stored = jdbc.queryForObject("SELECT token_hash FROM auth_sessions", String.class);
    assertNotEquals(token, stored);
    assertEquals(64, stored.length());
    assertEquals("member", firstService.actor(bearer(token)).name());
    var restarted = service();
    var restartedHttp = http(restarted);
    // A fresh browser tab has no Authorization header or old HttpSession.
    restartedHttp.perform(post("/api/auth/session/restore").cookie(remembered)
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.token").value(token))
        .andExpect(jsonPath("$.user.name").value("member"));
    restartedHttp.perform(get("/api/me").cookie(remembered)).andExpect(status().isUnauthorized());
    restartedHttp.perform(get("/api/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.displayName").value("测试成员"));
    restartedHttp.perform(post("/api/logout").cookie(remembered).header("X-CRM-Session", "1")
        .contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));
    assertThrows(ApiException.class, () -> firstService.actor(bearer(token)));
    restartedHttp.perform(post("/api/auth/session/restore").cookie(remembered).header("X-CRM-Session", "1")
        .contentType("application/json").content("{}"))
        .andExpect(status().isUnauthorized());
  }

  @Test void existingLoginUsesCurrentRolesAndPendingAccountsRemainPendingAfterRestore() throws Exception {
    var auth = service();
    String token = auth.createSession("member").get("token").toString();
    jdbc.update("UPDATE users SET role='财务' WHERE name='member'");
    assertTrue(auth.actor(bearer(token)).permissions().contains("payment.write"));
    jdbc.update("UPDATE users SET role='待授权' WHERE name='member'");
    var restored = mapper.valueToTree(auth.restoreSession(token));
    assertEquals("待授权", restored.path("user").path("role").asText());
    http(auth).perform(get("/api/me").header("Authorization", "Bearer " + token))
        .andExpect(status().isOk()).andExpect(jsonPath("$.pending").value(true));
    assertTrue(auth.actor(bearer(token)).permissions().isEmpty());
  }

  @Test void onlyTheBoundFeishuIdentityCanPreviewCurrentAccessWithoutTakingOverTheAccount() throws Exception {
    jdbc.update("INSERT INTO roles(name,description,permissions) VALUES('管理员','','[\"system.manage\"]')");
    jdbc.update("UPDATE users SET role='管理员' WHERE name='member'");
    jdbc.update("""
        INSERT INTO users(name,salt,password,role) VALUES
          ('developer','salt','hash','管理员'),('海外专员','salt','hash','销售'),
          ('pending','salt','hash','待授权'),('disabled','salt','hash','销售')
        """);
    jdbc.update("INSERT INTO departments(id,name) VALUES('overseas','海外事业部')");
    jdbc.update("""
        INSERT INTO user_profiles(name,display_name,department_id,status) VALUES
          ('developer','测试成员',NULL,'启用'),('海外专员','海外销售','overseas','启用'),
          ('pending','等待授权',NULL,'启用'),('disabled','已停用',NULL,'停用')
        """);
    // The other administrator shares the display name and the open ID in a different app.
    jdbc.update("""
        INSERT INTO feishu_identities(app_id,open_id,user_name) VALUES
          ('fixture-app','fixture-developer','developer'),('fixture-app','other','member'),
          ('other-app','fixture-developer','member')
        """);
    jdbc.update("INSERT INTO order_shop_scope(id,revision,payload) VALUES(1,7,?)", """
        {"enabled":true,"environment":"sandbox",
         "departments":[{"departmentId":"overseas","shops":[{"id":"10","name":"甲店"},{"id":"11","name":"乙店"}]}],
         "members":[{"name":"海外专员","departmentId":"overseas","mode":"selected","shopIds":["11"]}]}
        """);
    var auth = new AuthService(db, passwords, "1", "1");
    auth.configurePersonView("fixture-app", "fixture-developer", "0");
    ReflectionTestUtils.setField(auth, "scopes", new OrderScopeService(db, "sandbox"));
    var http = http(auth);
    String developer = "Bearer " + auth.createSession("developer").get("token");
    String other = "Bearer " + auth.createSession("member").get("token");
    String target = URLEncoder.encode("海外专员", StandardCharsets.UTF_8);
    http.perform(get("/api/me").header("Authorization", other))
        .andExpect(status().isOk()).andExpect(jsonPath("$.canSwitchView").value(false));
    http.perform(get("/api/auth/view-users").header("Authorization", other)).andExpect(status().isForbidden());
    http.perform(get("/api/me").header("Authorization", other).header("X-CRM-View-As", target))
        .andExpect(status().isForbidden());
    http.perform(get("/api/auth/view-users").header("Authorization", developer))
        .andExpect(status().isOk()).andExpect(jsonPath("$[*].name", containsInAnyOrder("member", "海外专员")))
        .andExpect(jsonPath("$[?(@.name == '海外专员')].department", hasItem("海外事业部")))
        .andExpect(jsonPath("$", everyItem(aMapWithSize(4))));
    http.perform(get("/api/me").header("Authorization", developer).header("X-CRM-View-As", target))
        .andExpect(status().isOk()).andExpect(header().doesNotExist("Set-Cookie"))
        .andExpect(jsonPath("$.canSwitchView").value(true)).andExpect(jsonPath("$.viewingAs").value(true))
        .andExpect(jsonPath("$.name").value("海外专员")).andExpect(jsonPath("$.displayName").value("海外销售"))
        .andExpect(jsonPath("$.role").value("销售")).andExpect(jsonPath("$.permissions", containsInAnyOrder("business.read")))
        .andExpect(jsonPath("$.departmentId").value("overseas")).andExpect(jsonPath("$.canDeclareOverseasTax").value(true))
        .andExpect(jsonPath("$.shopRestricted").value(true)).andExpect(jsonPath("$.orderShops[*].id", containsInAnyOrder("11")));
    http.perform(get("/api/users").header("Authorization", developer).header("X-CRM-View-As", target))
        .andExpect(status().isForbidden());
    // Even a target with system.manage cannot write in preview.
    http.perform(post("/api/users").header("Authorization", developer).header("X-CRM-View-As", "member")
        .contentType("application/json").content("{}")).andExpect(status().isForbidden());
    http.perform(get("/api/me").header("Authorization", developer))
        .andExpect(status().isOk()).andExpect(jsonPath("$.name").value("developer"))
        .andExpect(jsonPath("$.canSwitchView").value(true)).andExpect(jsonPath("$.viewingAs").value(false))
        .andExpect(jsonPath("$.shopRestricted").value(false)).andExpect(jsonPath("$.canDeclareOverseasTax").value(false));
    assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));

    jdbc.update("UPDATE user_profiles SET status='停用' WHERE name='海外专员'");
    http.perform(get("/api/me").header("Authorization", developer).header("X-CRM-View-As", target))
        .andExpect(status().isForbidden());
    // The default MySQL collation may still match, but this is no longer the configured open ID.
    jdbc.update("UPDATE feishu_identities SET open_id='FIXTURE-DEVELOPER' WHERE user_name='developer'");
    http.perform(get("/api/me").header("Authorization", developer).header("X-CRM-View-As", "member"))
        .andExpect(status().isForbidden());
    http.perform(get("/api/auth/view-users").header("Authorization", developer)).andExpect(status().isForbidden());
  }

  @Test void failedLogoutPreservesRetryCredentialsAndRetryRevokesBothStoredSessions() throws Exception {
    var auth = spy(service());
    String tabToken = auth.createSession("member").get("token").toString();
    String cookieToken = auth.createSession("member").get("token").toString();
    doThrow(new ApiException(503, "临时数据库故障")).doCallRealMethod().when(auth).logout(any());
    var http = http(auth);
    var remembered = new Cookie("EMIECRM_LOGIN", cookieToken);
    http.perform(post("/api/logout").header("Authorization", "Bearer " + tabToken).cookie(remembered)
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist("Set-Cookie"));
    assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));
    // The browser clears tab storage immediately but retains its original Bearer in memory for this retry.
    http.perform(post("/api/logout").header("Authorization", "Bearer " + tabToken).cookie(remembered)
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));
    assertThrows(ApiException.class, () -> service().restoreSession(tabToken));
    assertThrows(ApiException.class, () -> service().restoreSession(cookieToken));
  }

  @Test void passwordChangesInvalidateTheCredentialStampEvenWithoutExplicitRevocation() {
    var auth = service();
    String token = auth.createSession("member").get("token").toString();
    jdbc.update("UPDATE users SET salt='new-salt',password='new-hash' WHERE name='member'");
    assertThrows(ApiException.class, () -> service().restoreSession(token));
    assertThrows(ApiException.class, () -> auth.actor(bearer(token)));
  }

  @Test void administratorAccountChangeAndSessionRevocationCommitOrRollBackTogether() {
    var auth = service();
    var system = new SystemService(db, passwords);
    ReflectionTestUtils.setField(system, "auth", auth);
    var disable = mapper.createObjectNode().put("name", "member").put("displayName", "测试成员")
        .put("role", "销售").put("status", "停用");
    var admin = new Actor("fixture-admin", "管理员", Set.of("system.manage"));
    String token = auth.createSession("member").get("token").toString();
    assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
      system.saveUser(disable, admin);
      assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));
      throw new IllegalStateException("fixture rollback");
    }));
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));
    assertEquals("member", auth.actor(bearer(token)).name());
    tx.executeWithoutResult(status -> system.saveUser(disable, admin));
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class));
    assertThrows(ApiException.class, () -> service().restoreSession(token));
  }
}
