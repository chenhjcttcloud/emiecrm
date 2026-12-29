package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.SalesService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/sales")
public class SalesController {
  private final AuthService auth;
  private final SalesService service;

  public SalesController(AuthService auth, SalesService service) {
    this.auth = auth;
    this.service = service;
  }

  @GetMapping("/items")
  public ResponseEntity<?> items(@RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int pageSize, @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "") String month, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String customerId, HttpServletRequest request) {
    return privateReport(service.items(page, pageSize, q, month, owner, customerId, auth.actor(request)));
  }

  @GetMapping("/items/export.xlsx")
  public ResponseEntity<byte[]> exportItems(@RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "") String month, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String customerId, @RequestParam(defaultValue = "false") boolean costs,
      HttpServletRequest request) {
    return OrderListController.excel(service.exportItems(q, month, owner, customerId, costs, auth.actor(request)), "sales-items");
  }

  @GetMapping("/receipts")
  public ResponseEntity<?> receipts(@RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int pageSize, @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "") String month, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String customerId, @RequestParam(defaultValue = "") String method,
      HttpServletRequest request) {
    return privateReport(service.receipts(page, pageSize, q, month, owner, customerId, method, auth.actor(request)));
  }

  @GetMapping("/receipts/export")
  public ResponseEntity<?> exportReceipts(@RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "") String month, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String customerId, @RequestParam(defaultValue = "") String method,
      HttpServletRequest request) {
    return privateReport(service.exportReceipts(q, month, owner, customerId, method, auth.actor(request)));
  }

  @GetMapping("/targets")
  public ResponseEntity<?> targets(@RequestParam String month, HttpServletRequest request) {
    return privateReport(service.targets(month, auth.actor(request)));
  }

  private static ResponseEntity<?> privateReport(Object report) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(report);
  }

  @PostMapping("/targets")
  public Object saveTarget(@RequestBody JsonNode body, HttpServletRequest request) {
    return service.saveTarget(body, auth.actor(request));
  }
}
