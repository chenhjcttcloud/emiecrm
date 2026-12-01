package com.emie.crm.controller;

import com.emie.crm.common.exception.ApiException;
import com.emie.crm.security.AuthService;
import com.emie.crm.security.RememberedLoginCookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth/session")
public class RememberedLoginController {
  private final AuthService auth;
  private final RememberedLoginCookie cookies;

  public RememberedLoginController(AuthService auth, RememberedLoginCookie cookies) {
    this.auth = auth;
    this.cookies = cookies;
  }

  @PostMapping("/restore")
  public Object restore(HttpServletRequest request, HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Referrer-Policy", "no-referrer");
    cookies.requireSessionIntent(request);
    String token = cookies.token(request);
    if (token == null || token.isBlank()) throw new ApiException(401, "请先登录");
    // This cookie is only a login-restoration credential. Business APIs still
    // require their existing Authorization: Bearer header.
    try {
      return auth.restoreSession(token);
    } catch (ApiException failure) {
      if (failure.status() == 401) cookies.clear(request, response);
      throw failure;
    }
  }
}
