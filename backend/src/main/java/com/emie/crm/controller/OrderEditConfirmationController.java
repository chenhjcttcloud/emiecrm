package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.OrderEditConfirmationService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders/{id}/edit-confirmation")
public class OrderEditConfirmationController {
  private final AuthService auth;
  private final OrderEditConfirmationService edits;
  public OrderEditConfirmationController(AuthService auth, OrderEditConfirmationService edits) {
    this.auth = auth; this.edits = edits;
  }

  @GetMapping
  public ResponseEntity<?> get(@PathVariable String id, HttpServletRequest request) {
    return response(edits.get(id, auth.actor(request)));
  }

  @PostMapping
  public ResponseEntity<?> submit(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return response(edits.submit(id, body, auth.actor(request)));
  }

  private ResponseEntity<?> response(JsonNode body) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(body);
  }
}
