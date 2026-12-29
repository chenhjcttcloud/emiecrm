package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.RetailReportService;
import com.emie.crm.service.RetailShopService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/retail")
public class RetailController {
  private final AuthService auth;
  private final RetailShopService shops;
  private final RetailReportService reports;

  public RetailController(AuthService auth, RetailShopService shops, RetailReportService reports) {
    this.auth = auth;
    this.shops = shops;
    this.reports = reports;
  }

  private ResponseEntity<Object> result(Object data) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(data);
  }

  @GetMapping("/shops")
  public ResponseEntity<Object> shops(HttpServletRequest request) {
    return result(shops.shops(auth.actor(request)));
  }

  @GetMapping("/catalog")
  public ResponseEntity<Object> catalog(HttpServletRequest request) {
    return result(Map.of("shops", shops.catalog(auth.actor(request))));
  }

  @PostMapping("/shops")
  public ResponseEntity<Object> save(@RequestBody JsonNode body, HttpServletRequest request) {
    var actor = auth.actor(request);
    shops.save(actor, body);
    return result(shops.shops(actor));
  }

  @PostMapping("/sync")
  public ResponseEntity<Object> sync(@RequestBody JsonNode body, HttpServletRequest request) {
    var actor = auth.actor(request);
    shops.request(actor, body);
    return result(shops.shops(actor));
  }

  @GetMapping("/report")
  public ResponseEntity<Object> report(@RequestParam Map<String, String> params, HttpServletRequest request) {
    return result(reports.report(auth.actor(request), params));
  }
}
