package com.emie.crm.controller;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.common.exception.ApiExceptionHandler;
import com.emie.crm.repository.CrmRepository;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.RememberedLoginCookie;
import com.emie.crm.service.SystemService;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RememberedLoginControllerTest {
  private final String token = "a".repeat(43);
  private AuthService auth;
  private MockMvc mvc;

  @BeforeEach void fixture() {
    auth = mock(AuthService.class);
    var cookies = new RememberedLoginCookie("https://crm.example/api/auth/feishu/callback");
    mvc = MockMvcBuilders.standaloneSetup(new RememberedLoginController(auth, cookies),
        new AuthController(auth, mock(SystemService.class), mock(CrmRepository.class), "1", cookies))
        .setControllerAdvice(new ApiExceptionHandler()).build();
  }

  @Test void sameOriginRestoreUsesOnlyTheRememberedCookieAndIsNotCacheable() throws Exception {
    when(auth.restoreSession(token)).thenReturn(Map.of("token", token, "user", Map.of("name", "member")));
    mvc.perform(post("/api/auth/session/restore").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
        .header("Origin", "https://crm.example").header("Sec-Fetch-Site", "same-origin")
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.token").value(token))
        .andExpect(header().string("Cache-Control", "no-store"));
    verify(auth).restoreSession(token);
    verify(auth, never()).createSession(anyString());
  }

  @Test void missingCookieAndCrossSiteRequestsCannotRestore() throws Exception {
    mvc.perform(post("/api/auth/session/restore").header("X-CRM-Session", "1")
        .contentType("application/json").content("{}"))
        .andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
    for (String origin : new String[]{"https://other.example", "null", "https://crm.example/path"}) {
      mvc.perform(post("/api/auth/session/restore").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
          .header("Origin", origin).header("X-CRM-Session", "1")
          .contentType("application/json").content("{}"))
          .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Set-Cookie"));
    }
    verifyNoInteractions(auth);
  }

  @Test void invalidCookieIsClearedButTemporaryServerFailureDoesNotDestroyIt() throws Exception {
    when(auth.restoreSession(token)).thenThrow(new ApiException(401, "请先登录"));
    mvc.perform(post("/api/auth/session/restore").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isUnauthorized()).andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    doThrow(new ApiException(503, "服务暂不可用")).when(auth).restoreSession(token);
    mvc.perform(post("/api/auth/session/restore").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist("Set-Cookie"));
  }

  @Test void cookieOnlyLogoutRevokesTheRememberedSessionWithoutRequiringAValidBearer() throws Exception {
    mvc.perform(post("/api/logout").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true))
        .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    verify(auth).logout(any());
    verify(auth).revokeSession(token);
    verify(auth, never()).actor(any());
  }

  @Test void formOrCrossSiteLogoutCannotClearTheBrowserLogin() throws Exception {
    mvc.perform(post("/api/logout").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
        .contentType("application/x-www-form-urlencoded").content("logout=1"))
        .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Set-Cookie"));
    mvc.perform(post("/api/logout").cookie(new Cookie("__Host-EMIECRM_LOGIN", token))
        .header("X-CRM-Session", "1").header("Sec-Fetch-Site", "cross-site")
        .contentType("application/json").content("{}"))
        .andExpect(status().isForbidden()).andExpect(header().doesNotExist("Set-Cookie"));
    verifyNoInteractions(auth);
  }

  @Test void existingExplicitBearerLogoutStillWorksButFailurePreservesTheRememberedIdentity() throws Exception {
    mvc.perform(post("/api/logout").header("Authorization", "Bearer " + token)
        .contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    doThrow(new ApiException(503, "服务暂不可用")).when(auth).logout(any());
    mvc.perform(post("/api/logout").header("Authorization", "Bearer " + token)
        .cookie(new Cookie("__Host-EMIECRM_LOGIN", "b".repeat(43)))
        .contentType("application/json").content("{}"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist("Set-Cookie"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("Referrer-Policy", "no-referrer"));
    verify(auth, never()).revokeSession("b".repeat(43));
  }

  @Test void retryAfterSecondRevocationFailsStillUsesBothDistinctOriginalCredentials() throws Exception {
    String remembered = "b".repeat(43);
    doThrow(new ApiException(503, "服务暂不可用")).doNothing().when(auth).revokeSession(remembered);
    mvc.perform(post("/api/logout").header("Authorization", "Bearer " + token)
        .cookie(new Cookie("__Host-EMIECRM_LOGIN", remembered))
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isServiceUnavailable()).andExpect(header().doesNotExist("Set-Cookie"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(header().string("Referrer-Policy", "no-referrer"));
    // The browser retains this HttpOnly cookie and the UI retries its original
    // Bearer from memory; the Bearer may already be revoked and must be idempotent.
    mvc.perform(post("/api/logout").header("Authorization", "Bearer " + token)
        .cookie(new Cookie("__Host-EMIECRM_LOGIN", remembered))
        .header("X-CRM-Session", "1").contentType("application/json").content("{}"))
        .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true))
        .andExpect(header().string("Set-Cookie", containsString("Max-Age=0")));
    verify(auth, times(2)).logout(argThat(request -> ("Bearer " + token).equals(request.getHeader("Authorization"))));
    verify(auth, times(2)).revokeSession(remembered);
    verify(auth, never()).actor(any());
  }

  @Test void successfulPasswordLoginIssuesPersistentHttpOnlyCookie() throws Exception {
    when(auth.login(any())).thenReturn(Map.of("token", token, "user", Map.of("name", "member")));
    String header = mvc.perform(post("/api/login").contentType("application/json")
        .content("{\"name\":\"member\",\"password\":\"fixture-only\"}"))
        .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
        .andReturn().getResponse().getHeader("Set-Cookie");
    assertNotNull(header);
    for (String value : new String[]{"__Host-EMIECRM_LOGIN=", "Max-Age=2592000", "Path=/", "HttpOnly", "Secure", "SameSite=Lax"})
      assertTrue(header.contains(value), value);
    assertFalse(header.contains("Domain="));
  }
}
