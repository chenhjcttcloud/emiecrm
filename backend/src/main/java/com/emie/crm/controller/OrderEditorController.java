package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.OrderEditorService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders")
public class OrderEditorController {
  private final AuthService auth;
  private final OrderEditorService editor;
  public OrderEditorController(AuthService auth, OrderEditorService editor) { this.auth = auth; this.editor = editor; }

  @GetMapping("/editor-context")
  public ResponseEntity<?> context(@RequestParam(required = false) String orderId,
      @RequestParam(required = false) String knownReferences, HttpServletRequest request) {
    return response(editor.context(orderId, knownReferences, auth.actor(request)));
  }
  @GetMapping("/recent-recipient")
  public ResponseEntity<?> recentRecipient(@RequestParam String customerId, HttpServletRequest request) {
    return response(editor.recentRecipient(customerId, auth.actor(request)));
  }

  @PostMapping("/{id}/editor-draft")
  public ResponseEntity<?> draft(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return response(editor.draft(id, body, auth.actor(request)));
  }
  @PostMapping("/{id}/editor-submit")
  public ResponseEntity<?> submit(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return response(editor.submit(id, body, auth.actor(request)));
  }
  @GetMapping("/{id}/editor-requests/{requestId}")
  public ResponseEntity<?> request(@PathVariable String id, @PathVariable String requestId, HttpServletRequest request) {
    return response(editor.request(id, requestId, auth.actor(request)));
  }
  private ResponseEntity<?> response(Object body) { return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(body); }
}
