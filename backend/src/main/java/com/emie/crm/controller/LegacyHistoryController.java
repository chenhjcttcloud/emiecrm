package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.LegacyHistoryService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/legacy/history")
public class LegacyHistoryController {
  private final AuthService auth;
  private final LegacyHistoryService service;

  public LegacyHistoryController(AuthService auth, LegacyHistoryService service) {
    this.auth = auth;
    this.service = service;
  }

  @GetMapping("/summary")
  public Object summary(HttpServletRequest request) {
    auth.actor(request).require("business.read");
    return service.summary();
  }

  @GetMapping("/tables")
  public Object tables(HttpServletRequest request) {
    auth.actor(request).require("business.read");
    return service.tables();
  }

  @GetMapping("/records")
  public Object records(@RequestParam String tableId, @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int pageSize, @RequestParam(defaultValue = "") String q,
      HttpServletRequest request) {
    auth.actor(request).require("business.read");
    return service.records(tableId, page, pageSize, q);
  }

  @GetMapping("/orders/{id}/policy")
  public Object policy(@PathVariable String id, HttpServletRequest request) {
    auth.actor(request).require("business.read");
    return service.policy(id);
  }

  @PostMapping("/orders/{id}/review")
  public Object review(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return service.review(id, body, auth.actor(request));
  }
}
