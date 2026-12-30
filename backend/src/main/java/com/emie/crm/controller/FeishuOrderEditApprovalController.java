package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.FeishuOrderNotesApprovalService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders/{id}/edit-approval")
public class FeishuOrderEditApprovalController {
  private final AuthService auth;
  private final FeishuOrderNotesApprovalService approvals;

  public FeishuOrderEditApprovalController(AuthService auth, FeishuOrderNotesApprovalService approvals) {
    this.auth = auth;
    this.approvals = approvals;
  }

  @GetMapping
  public ResponseEntity<?> get(@PathVariable String id, HttpServletRequest request) {
    return response(approvals.getEdit(id, auth.actor(request)));
  }

  @PostMapping
  public ResponseEntity<?> submit(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    auth.actor(request).require("business.write");
    throw new com.emie.crm.common.exception.ApiException(409, "商品改单已改为提交人二次确认，请刷新后重新打开修改订单");
  }

  @GetMapping("/flow")
  public ResponseEntity<?> flow(@PathVariable String id, HttpServletRequest request) {
    return response(approvals.editFlow(id, auth.actor(request)));
  }

  @PostMapping("/sync")
  public ResponseEntity<?> sync(@PathVariable String id, HttpServletRequest request) {
    return response(approvals.syncEdit(id, auth.actor(request)));
  }

  private ResponseEntity<?> response(JsonNode value) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(value);
  }
}
