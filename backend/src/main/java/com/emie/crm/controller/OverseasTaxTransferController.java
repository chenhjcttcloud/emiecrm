package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.OverseasTaxTransferService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/tax-transfers")
public class OverseasTaxTransferController {
  private final AuthService auth;
  private final OverseasTaxTransferService service;

  public OverseasTaxTransferController(AuthService auth, OverseasTaxTransferService service) {
    this.auth = auth; this.service = service;
  }

  @GetMapping("/config") public Object config(HttpServletRequest request) { return service.config(auth.actor(request)); }
  @GetMapping public Object list(HttpServletRequest request) { return service.list(auth.actor(request)); }
  @PostMapping("/orders/{id}/submit") public JsonNode submit(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return service.submit(id, body, auth.actor(request));
  }
  @PostMapping("/orders/{id}/retry") public JsonNode retry(@PathVariable String id, HttpServletRequest request) {
    return service.retry(id, auth.actor(request));
  }
}
