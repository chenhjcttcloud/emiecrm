package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.FeishuOrderNotesApprovalService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders/{id}/notes-approval")
public class FeishuOrderNotesApprovalController {
  private final AuthService auth;
  private final FeishuOrderNotesApprovalService approvals;

  public FeishuOrderNotesApprovalController(AuthService auth, FeishuOrderNotesApprovalService approvals) {
    this.auth = auth;
    this.approvals = approvals;
  }

  @GetMapping
  public ResponseEntity<?> get(@PathVariable String id, HttpServletRequest request) {
    return response(approvals.get(id, auth.actor(request)));
  }

  @PostMapping
  public ResponseEntity<?> submit(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return response(approvals.submit(id, body, auth.actor(request)));
  }

  @GetMapping("/flow")
  public ResponseEntity<?> flow(@PathVariable String id, HttpServletRequest request) {
    return response(approvals.flow(id, auth.actor(request)));
  }

  @PostMapping("/sync")
  public ResponseEntity<?> sync(@PathVariable String id, HttpServletRequest request) {
    return response(approvals.sync(id, auth.actor(request)));
  }

  private ResponseEntity<?> response(JsonNode value) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(value);
  }
}
