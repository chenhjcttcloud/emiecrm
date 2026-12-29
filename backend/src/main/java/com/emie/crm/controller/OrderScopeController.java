package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.JushuitanService;
import com.emie.crm.service.OrderScopeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/system/order-scope")
public class OrderScopeController {
  private final AuthService auth;
  private final OrderScopeService scopes;
  private final JushuitanService jst;

  public OrderScopeController(AuthService auth, OrderScopeService scopes, JushuitanService jst) {
    this.auth = auth;
    this.scopes = scopes;
    this.jst = jst;
  }

  @GetMapping public Object settings(HttpServletRequest req) {
    return scopes.settings(auth.actor(req));
  }

  @PostMapping public Object save(@RequestBody JsonNode body, HttpServletRequest req) {
    return scopes.save(body, auth.actor(req));
  }

  @GetMapping("/orders")
  public Object orders(HttpServletRequest req, @RequestParam(defaultValue = "unassigned") String filter,
      @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "30") int pageSize) {
    return scopes.orders(auth.actor(req), filter, q, page, pageSize);
  }

  @PostMapping("/orders") public Object assign(HttpServletRequest req, @RequestBody JsonNode body) {
    return scopes.assign(auth.actor(req), body);
  }

  @GetMapping("/shops") public Object shops(HttpServletRequest req) {
    OrderScopeService.requireAdmin(auth.actor(req));
    var shops = jst.shops(false);
    for (var shop : shops) ((ObjectNode)shop).put("id", shop.path("id").asText());
    return shops;
  }
}
