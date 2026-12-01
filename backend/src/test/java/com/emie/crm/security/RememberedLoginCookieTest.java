package com.emie.crm.security;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import com.emie.crm.common.exception.ApiException;
import jakarta.servlet.http.Cookie;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RememberedLoginCookieTest {
  private static final long THIRTY_DAYS = 30L * 24 * 60 * 60;

  private MockHttpServletRequest request(String scheme, String host, int port) {
    var request = new MockHttpServletRequest();
    request.setScheme(scheme);
    request.setSecure("https".equals(scheme));
    request.setServerName(host);
    request.setServerPort(port);
    return request;
  }

  private MockHttpServletRequest intent() {
    var request = request("http", "127.0.0.1", 8088);
    request.addHeader("X-CRM-Session", "1");
    request.setContentType("application/json; charset=UTF-8");
    return request;
  }

  private void denied(RememberedLoginCookie cookie, MockHttpServletRequest request) {
    assertEquals(403, assertThrows(ApiException.class, () -> cookie.requireSessionIntent(request)).status());
  }

  @Test void httpsConfigurationProtectsTheCookieBehindAnHttpReverseProxy() {
    var cookie = new RememberedLoginCookie("https://crm.emie.cn:9002/api/auth/feishu/callback");
    var request = request("http", "internal-crm", 8080);
    var response = new MockHttpServletResponse();
    response.addHeader(HttpHeaders.SET_COOKIE, "other=kept; Path=/");
    cookie.remember(request, response, "private-login-token", THIRTY_DAYS);
    assertEquals(2, response.getHeaders(HttpHeaders.SET_COOKIE).size());
    String header = response.getHeaders(HttpHeaders.SET_COOKIE).stream()
        .filter(value -> value.startsWith(RememberedLoginCookie.SECURE_NAME + "=")).findFirst().orElseThrow();
    assertTrue(header.startsWith("__Host-EMIECRM_LOGIN=private-login-token;"));
    assertTrue(header.contains("Path=/"));
    assertTrue(header.contains("Max-Age=2592000"));
    assertTrue(header.contains("Secure"));
    assertTrue(header.contains("HttpOnly"));
    assertTrue(header.contains("SameSite=Lax"));
    assertFalse(header.contains("Domain="));
    assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
    assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
  }

  @Test void aSecureServletRequestAlsoUsesTheHostCookieWithoutConfiguredRedirect() {
    var response = new MockHttpServletResponse();
    new RememberedLoginCookie("").remember(request("https", "crm.example", 443), response, "token", THIRTY_DAYS);
    assertTrue(response.getHeader(HttpHeaders.SET_COOKIE).startsWith("__Host-EMIECRM_LOGIN=token;"));
    assertTrue(response.getHeader(HttpHeaders.SET_COOKIE).contains("Secure"));
  }

  @Test void developmentHttpDoesNotTrustForwardedHeadersToSelectSecureCookies() {
    var request = request("http", "127.0.0.1", 8088);
    request.addHeader("X-Forwarded-Proto", "https");
    request.addHeader("X-Forwarded-Host", "crm.emie.cn");
    request.addHeader("Forwarded", "proto=https;host=crm.emie.cn");
    var response = new MockHttpServletResponse();
    new RememberedLoginCookie("").remember(request, response, "development-token", THIRTY_DAYS);
    String header = response.getHeader(HttpHeaders.SET_COOKIE);
    assertTrue(header.startsWith("EMIECRM_LOGIN=development-token;"));
    assertFalse(header.contains("Secure"));
    assertTrue(header.contains("HttpOnly"));
    assertTrue(header.contains("SameSite=Lax"));
    assertTrue(header.contains("Path=/"));
    assertFalse(header.contains("Domain="));
  }

  @Test void clearUsesTheSameCookieIdentityAndSecurityAttributesWithZeroAge() {
    for (String redirect : new String[] {"", "https://crm.example/api/auth/feishu/callback"}) {
      var cookie = new RememberedLoginCookie(redirect);
      var response = new MockHttpServletResponse();
      cookie.clear(request("http", "127.0.0.1", 8088), response);
      String header = response.getHeader(HttpHeaders.SET_COOKIE);
      assertTrue(header.startsWith((redirect.isEmpty() ? "EMIECRM_LOGIN" : "__Host-EMIECRM_LOGIN") + "=;"));
      assertTrue(header.contains("Max-Age=0"));
      assertTrue(header.contains("Path=/"));
      assertTrue(header.contains("HttpOnly"));
      assertTrue(header.contains("SameSite=Lax"));
      assertEquals(!redirect.isEmpty(), header.contains("Secure"));
      assertFalse(header.contains("Domain="));
      assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
      assertEquals("no-referrer", response.getHeader("Referrer-Policy"));
    }
  }

  @Test void secureCookieWinsAndProductionNeverFallsBackToTheDevelopmentCookie() {
    var production = new RememberedLoginCookie("https://crm.example/api/auth/feishu/callback");
    var request = request("http", "internal-crm", 8080);
    request.setCookies(new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "legacy"));
    assertNull(production.token(request));
    request.setCookies(new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "legacy"),
        new Cookie(RememberedLoginCookie.SECURE_NAME, "secure"));
    assertEquals("secure", production.token(request));
    assertEquals("secure", new RememberedLoginCookie("").token(request));
    request.setCookies(new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "legacy"));
    assertEquals("legacy", new RememberedLoginCookie("").token(request));
    request.setSecure(true);
    assertNull(new RememberedLoginCookie("").token(request));
  }

  @Test void missingEmptyOrDuplicateSecureCookiesDoNotDowngradeToAnotherCredential() {
    var cookie = new RememberedLoginCookie("");
    var request = intent();
    assertNull(cookie.token(request));
    request.setCookies(new Cookie(RememberedLoginCookie.SECURE_NAME, ""),
        new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "legacy"));
    assertNull(cookie.token(request));
    request.setCookies(new Cookie(RememberedLoginCookie.SECURE_NAME, "one"),
        new Cookie(RememberedLoginCookie.SECURE_NAME, "two"),
        new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "legacy"));
    assertNull(cookie.token(request));
    request.setCookies(new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "one"),
        new Cookie(RememberedLoginCookie.DEVELOPMENT_NAME, "two"));
    assertNull(cookie.token(request));
  }

  @Test void acceptsConfiguredOriginOrActualRequestOriginWithNormalizedDefaultPorts() {
    var configured = new RememberedLoginCookie("https://CRM.EMIE.CN/api/auth/feishu/callback");
    var request = intent();
    request.addHeader(HttpHeaders.ORIGIN, "HTTPS://crm.emie.cn:443");
    request.addHeader("Sec-Fetch-Site", "same-origin");
    assertDoesNotThrow(() -> configured.requireSessionIntent(request));
    var actual = intent();
    actual.addHeader(HttpHeaders.ORIGIN, "http://127.0.0.1:8088");
    assertDoesNotThrow(() -> configured.requireSessionIntent(actual));
    var defaultHttp = request("http", "LOCALHOST", 80);
    defaultHttp.addHeader("X-CRM-Session", "1");
    defaultHttp.setContentType("Application/JSON;charset=UTF-8");
    defaultHttp.addHeader(HttpHeaders.ORIGIN, "http://localhost");
    assertDoesNotThrow(() -> new RememberedLoginCookie("").requireSessionIntent(defaultHttp));
  }

  @Test void noOriginStillRequiresIntentAndJsonAndAllowsOnlySafeFetchMetadata() {
    var cookie = new RememberedLoginCookie("");
    assertDoesNotThrow(() -> cookie.requireSessionIntent(intent()));
    for (String fetchSite : new String[] {"same-origin", "none"}) {
      var request = intent();
      request.addHeader("Sec-Fetch-Site", fetchSite);
      assertDoesNotThrow(() -> cookie.requireSessionIntent(request));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"cross-site", "same-site", "", "same-origin, cross-site"})
  void refusesUnsafeOrMalformedFetchMetadataEvenWithAValidOrigin(String fetchSite) {
    var request = intent();
    request.addHeader("Sec-Fetch-Site", fetchSite);
    request.addHeader(HttpHeaders.ORIGIN, "http://127.0.0.1:8088");
    denied(new RememberedLoginCookie(""), request);
  }

  @ParameterizedTest
  @ValueSource(strings = {"text/plain", "application/x-www-form-urlencoded", "multipart/form-data; boundary=fixture",
      "application/jsonp", "application/problem+json", "application/*", "application/json, text/plain", "not a media type"})
  void refusesFormAndNonJsonContentTypes(String contentType) {
    // Bypass the mock servlet's own media-type parser to exercise malformed wire input.
    var request = spy(intent());
    doReturn(Collections.enumeration(List.of(contentType))).when(request).getHeaders(HttpHeaders.CONTENT_TYPE);
    denied(new RememberedLoginCookie(""), request);
  }

  @Test void refusesMissingOrAmbiguousIntentAndHeaders() {
    var cookie = new RememberedLoginCookie("");
    var noIntent = intent();
    noIntent.removeHeader("X-CRM-Session");
    denied(cookie, noIntent);
    var wrongIntent = intent();
    wrongIntent.removeHeader("X-CRM-Session");
    wrongIntent.addHeader("X-CRM-Session", "true");
    denied(cookie, wrongIntent);
    var noType = intent();
    noType.setContentType(null);
    noType.removeHeader("Content-Type");
    denied(cookie, noType);
    for (String header : new String[] {"X-CRM-Session", "Sec-Fetch-Site", "Origin", "Content-Type"}) {
      var request = intent();
      if ("Content-Type".equals(header)) {
        // MockHttpServletRequest.addHeader(Content-Type, ...) replaces this header.
        // Supply two actual wire values instead, with a fresh enumeration per read.
        request = spy(request);
        doAnswer(ignored -> Collections.enumeration(List.of("application/json; charset=UTF-8", "application/json")))
            .when(request).getHeaders(HttpHeaders.CONTENT_TYPE);
      } else {
        if (!"X-CRM-Session".equals(header)) {
          request.addHeader(header, "Origin".equals(header) ? "http://127.0.0.1:8088" : "same-origin");
        }
        request.addHeader(header, "Origin".equals(header) ? "http://127.0.0.1:8088" :
            "X-CRM-Session".equals(header) ? "1" : "same-origin");
      }
      assertEquals(2, Collections.list(request.getHeaders(header)).size(), "Duplicate fixture: " + header);
      denied(cookie, request);
    }
  }

  static Stream<String> invalidOrigins() {
    return Stream.of("null", "", "https://attacker.example", "https://crm.emie.cn:9003", "http://crm.emie.cn:9002",
        "https://crm.emie.cn:9002/", "https://crm.emie.cn:9002/path", "https://crm.emie.cn:9002?x=1",
        "https://crm.emie.cn:9002#fragment", "https://user@crm.emie.cn:9002", "https://@crm.emie.cn:9002",
        "https://crm.emie.cn:9002,https://attacker.example", "https://crm.emie.cn:9002 https://attacker.example",
        " https://crm.emie.cn:9002", "https://crm.emie.cn:9002 ", "//crm.emie.cn:9002", "https:crm.emie.cn:9002",
        "https://crm.emie.cn:", "https://crm.emie.cn:65536", "https://crm.emie.cn:-1", "https://crm.emie.cn:%39",
        "https://crm.emie.cn:9002?", "https://crm.emie.cn:9002#", "https://crm.emie.cn:9002\\attacker");
  }

  @ParameterizedTest
  @MethodSource("invalidOrigins")
  void refusesDifferentOrNonSerializedOrigins(String origin) {
    var request = intent();
    request.addHeader(HttpHeaders.ORIGIN, origin);
    denied(new RememberedLoginCookie("https://crm.emie.cn:9002/api/auth/feishu/callback"), request);
  }

  @Test void forwardedOriginInformationCannotAuthorizeAnotherSite() {
    var request = intent();
    request.addHeader(HttpHeaders.ORIGIN, "https://attacker.example");
    request.addHeader("X-Forwarded-Host", "attacker.example");
    request.addHeader("X-Forwarded-Proto", "https");
    request.addHeader("Forwarded", "proto=https;host=attacker.example");
    denied(new RememberedLoginCookie("https://crm.emie.cn/api/auth/feishu/callback"), request);
  }

  @Test void validIpv6RequestOriginsCompareWithoutParsingTheColonsAsAPort() {
    var request = request("http", "::1", 8088);
    request.addHeader("X-CRM-Session", "1");
    request.setContentType("application/json");
    request.addHeader(HttpHeaders.ORIGIN, "http://[::1]:8088");
    assertDoesNotThrow(() -> new RememberedLoginCookie("").requireSessionIntent(request));
  }

  @Test void invalidCookieValuesCannotLeakThroughValidationExceptions() {
    String value = "private-token;injected=value";
    var failure = assertThrows(IllegalArgumentException.class, () -> new RememberedLoginCookie("")
        .remember(intent(), new MockHttpServletResponse(), value, THIRTY_DAYS));
    assertFalse(failure.getMessage().contains(value));
    assertNull(failure.getCause());
  }
}
