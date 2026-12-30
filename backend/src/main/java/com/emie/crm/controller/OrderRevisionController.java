package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.OrderRevisionService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders/{id}/revisions")
public class OrderRevisionController {
  private final AuthService auth;
  private final OrderRevisionService revisions;
  public OrderRevisionController(AuthService auth, OrderRevisionService revisions) { this.auth = auth; this.revisions = revisions; }
  @GetMapping public Object history(@PathVariable String id, HttpServletRequest request) { return revisions.history(id, auth.actor(request)); }
  @PostMapping("/cancel-approved")
  public Object cancelApproved(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return revisions.cancelApproved(id, body, auth.actor(request));
  }
  @PostMapping public Object reopen(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) { return revisions.reopen(id, body, auth.actor(request)); }
}
