package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.FeishuExternalChangeApprovalService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/jst/orders/{id}/external/approval")
public class JushuitanExternalApprovalController {
  private final AuthService auth;
  private final FeishuExternalChangeApprovalService approvals;

  public JushuitanExternalApprovalController(AuthService auth, FeishuExternalChangeApprovalService approvals) {
    this.auth = auth;
    this.approvals = approvals;
  }

  @PostMapping("/submit")
  public Object submit(@PathVariable String id, @RequestBody JsonNode input, HttpServletRequest request) {
    return approvals.submit(id, input, auth.actor(request));
  }

  @PostMapping("/shipment")
  public Object submitShipment(@PathVariable String id, @RequestBody JsonNode input, HttpServletRequest request) {
    return approvals.submitShipment(id, input, auth.actor(request));
  }

  @PostMapping("/order")
  public Object submitOrderEdit(@PathVariable String id, @RequestBody JsonNode input, HttpServletRequest request) {
    auth.actor(request).require("business.write");
    throw new com.emie.crm.common.exception.ApiException(409, "商品改单已改为提交人二次确认，请刷新后重新打开修改订单");
  }

  @PostMapping("/execute")
  public Object executeShipment(@PathVariable String id, @RequestBody JsonNode input, HttpServletRequest request) {
    return approvals.executeShipment(id, input, auth.actor(request));
  }

  @PostMapping("/sync")
  public Object sync(@PathVariable String id, HttpServletRequest request) {
    return approvals.sync(id, auth.actor(request));
  }

  @GetMapping("/flow")
  public Object flow(@PathVariable String id, HttpServletRequest request) {
    return approvals.flow(id, auth.actor(request));
  }
}
