package com.emie.crm.security;

import com.emie.crm.common.exception.ApiException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/** Persistent login credential transport for session restoration and logout only. */
@Component
public class RememberedLoginCookie {
  static final String SECURE_NAME = "__Host-EMIECRM_LOGIN";
  static final String DEVELOPMENT_NAME = "EMIECRM_LOGIN";
  private final Origin configuredOrigin;

  public RememberedLoginCookie(@Value("${CRM_FEISHU_REDIRECT_URI:}") String redirectUri) {
    try {
      configuredOrigin = redirectUri == null || redirectUri.isBlank() ? null : origin(redirectUri, false);
    } catch (IllegalArgumentException invalid) {
      throw new IllegalArgumentException("Invalid remembered login redirect origin");
    }
  }

  public void remember(HttpServletRequest request, HttpServletResponse response, String token, long maxAgeSeconds) {
    if (token == null || token.isBlank() || maxAgeSeconds <= 0) {
      throw new IllegalArgumentException("Invalid remembered login cookie");
    }
    write(request, response, token, maxAgeSeconds);
  }

  public void clear(HttpServletRequest request, HttpServletResponse response) {
    write(request, response, "", 0);
  }

  public String token(HttpServletRequest request) {
    CookieValue secure = read(request.getCookies(), SECURE_NAME);
    if (secure.present()) return secure.value();
    if (secure(request)) return null;
    return read(request.getCookies(), DEVELOPMENT_NAME).value();
  }

  public void requireSessionIntent(HttpServletRequest request) {
    require("1".equals(singleHeader(request, "X-CRM-Session")));
    String contentType = singleHeader(request, HttpHeaders.CONTENT_TYPE);
    if (contentType == null) contentType = request.getContentType();
    try {
      require(contentType != null);
      MediaType type = MediaType.parseMediaType(contentType);
      require("application".equalsIgnoreCase(type.getType()) && "json".equalsIgnoreCase(type.getSubtype()));
    } catch (IllegalArgumentException invalid) {
      throw forbidden();
    }
    String fetchSite = singleHeader(request, "Sec-Fetch-Site");
    require(fetchSite == null || "same-origin".equals(fetchSite) || "none".equals(fetchSite));
    String originHeader = singleHeader(request, HttpHeaders.ORIGIN);
    if (originHeader == null) return;
    Origin supplied;
    try {
      supplied = origin(originHeader, true);
    } catch (IllegalArgumentException invalid) {
      throw forbidden();
    }
    if (supplied.equals(configuredOrigin)) return;
    Origin actual;
    try {
      URI uri = new URI(request.getScheme(), null, request.getServerName(), request.getServerPort(), null, null, null);
      actual = origin(uri.toString(), true);
    } catch (URISyntaxException | IllegalArgumentException invalid) {
      throw forbidden();
    }
    require(supplied.equals(actual));
  }

  private void write(HttpServletRequest request, HttpServletResponse response, String value, long maxAgeSeconds) {
    boolean secure = secure(request);
    String serialized;
    try {
      serialized = ResponseCookie.from(secure ? SECURE_NAME : DEVELOPMENT_NAME, value)
          .httpOnly(true).secure(secure).sameSite("Lax").path("/").maxAge(maxAgeSeconds).build().toString();
    } catch (IllegalArgumentException invalid) {
      // ResponseCookie validation errors can contain the rejected value.
      throw new IllegalArgumentException("Invalid remembered login cookie");
    }
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
    response.setHeader("Referrer-Policy", "no-referrer");
    response.addHeader(HttpHeaders.SET_COOKIE, serialized);
  }

  private boolean secure(HttpServletRequest request) {
    return request.isSecure() || configuredOrigin != null && "https".equals(configuredOrigin.scheme());
  }

  private static CookieValue read(Cookie[] cookies, String name) {
    boolean present = false;
    String value = null;
    if (cookies != null) {
      for (Cookie cookie : cookies) {
        if (cookie == null || !name.equals(cookie.getName())) continue;
        if (present) return new CookieValue(true, null);
        present = true;
        value = cookie.getValue();
      }
    }
    return new CookieValue(present, value == null || value.isBlank() ? null : value);
  }

  private static String singleHeader(HttpServletRequest request, String name) {
    var values = request.getHeaders(name);
    if (values == null || !values.hasMoreElements()) return null;
    String value = values.nextElement();
    require(!values.hasMoreElements());
    return value;
  }

  private static Origin origin(String value, boolean originOnly) {
    try {
      if (value.isEmpty() || !value.equals(value.strip()) || value.indexOf(',') >= 0
          || originOnly && value.chars().anyMatch(character -> character <= 0x20 || character >= 0x7f)) {
        throw new IllegalArgumentException();
      }
      URI uri = new URI(value);
      String scheme = uri.getScheme();
      String host = uri.getHost();
      if (scheme == null || host == null || host.isEmpty() || uri.isOpaque() || uri.getRawUserInfo() != null
          || uri.getRawAuthority() == null || uri.getRawAuthority().endsWith(":")) {
        throw new IllegalArgumentException();
      }
      scheme = scheme.toLowerCase(Locale.ROOT);
      if (!"http".equals(scheme) && !"https".equals(scheme)) throw new IllegalArgumentException();
      int port = uri.getPort();
      if (port < -1 || port > 65535) throw new IllegalArgumentException();
      if (originOnly && (uri.getRawPath() != null && !uri.getRawPath().isEmpty()
          || uri.getRawQuery() != null || uri.getRawFragment() != null)) {
        throw new IllegalArgumentException();
      }
      return new Origin(scheme, host.toLowerCase(Locale.ROOT), port == -1 ? ("https".equals(scheme) ? 443 : 80) : port);
    } catch (URISyntaxException invalid) {
      throw new IllegalArgumentException();
    }
  }

  private static ApiException forbidden() {
    return new ApiException(403, "登录会话请求来源或格式无效");
  }

  private static void require(boolean condition) {
    if (!condition) throw forbidden();
  }

  private record Origin(String scheme, String host, int port) {}
  private record CookieValue(boolean present, String value) {}
}
