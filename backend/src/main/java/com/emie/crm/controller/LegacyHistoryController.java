package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.LegacyHistoryService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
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

  private void requireArchiveReader(HttpServletRequest request) {
    var actor = auth.actor(request);
    actor.require("business.read");
    if (actor.shopRestricted()) throw new com.emie.crm.common.exception.ApiException(403, "历史原始档案需要全公司订单权限");
  }

  @GetMapping("/prepayments")
  public ResponseEntity<?> prepayments(HttpServletRequest request) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store")
        .body(service.prepayments(auth.actor(request)));
  }

  @GetMapping("/prepayments/files/{recordId:[0-9]+}/{line:[1-9][0-9]*}")
  public ResponseEntity<byte[]> prepaymentImage(@PathVariable String recordId, @PathVariable int line,
      HttpServletRequest request) {
    var image = service.prepaymentFile(auth.actor(request), recordId, line);
    return ResponseEntity.ok().header("Content-Type", image.contentType())
        .header("Cache-Control", "private, no-store").header("X-Content-Type-Options", "nosniff")
        .body(image.content());
  }

  @GetMapping("/summary")
  public Object summary(HttpServletRequest request) {
    requireArchiveReader(request);
    return service.summary();
  }

  @GetMapping("/tables")
  public Object tables(HttpServletRequest request) {
    requireArchiveReader(request);
    return service.tables();
  }

  @GetMapping("/records")
  public Object records(@RequestParam String tableId, @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int pageSize, @RequestParam(defaultValue = "") String q,
      HttpServletRequest request) {
    requireArchiveReader(request);
    return service.records(tableId, page, pageSize, q);
  }

  @GetMapping("/orders/{id}/policy")
  public Object policy(@PathVariable String id, HttpServletRequest request) {
    return service.policy(id, auth.actor(request));
  }

  @PostMapping("/orders/{id}/review")
  public Object review(@PathVariable String id, @RequestBody JsonNode body, HttpServletRequest request) {
    return service.review(id, body, auth.actor(request));
  }
}
