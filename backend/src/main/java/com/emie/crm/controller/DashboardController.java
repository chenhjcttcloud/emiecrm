package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.DashboardService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;
import static com.emie.crm.common.exception.ApiException.require;

@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {
  private final AuthService auth;
  private final DashboardService service;

  public DashboardController(AuthService auth, DashboardService service) {
    this.auth = auth;
    this.service = service;
  }

  @GetMapping("/divisions")
  public ResponseEntity<?> divisions(@RequestParam String month, HttpServletRequest request) {
    return ResponseEntity.ok().header("Cache-Control", "private, no-store")
        .body(service.divisions(month, auth.actor(request)));
  }

  @GetMapping("/sales")
  public ResponseEntity<?> sales(@RequestParam String month, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String customerId, @RequestParam(defaultValue = "false") String excludeSam,
      @RequestParam MultiValueMap<String, String> params, HttpServletRequest request) {
    var actor = auth.actor(request);
    require("true".equals(excludeSam) || "false".equals(excludeSam), "山姆筛选条件无效");
    // Preserve commas in customer names. Each rule is a separate query parameter.
    return ResponseEntity.ok().header("Cache-Control", "private, no-store")
        .body(service.sales(month, owner, customerId, Boolean.parseBoolean(excludeSam),
            params.getOrDefault("excludeCustomerName", List.of()), actor));
  }

  @GetMapping("/targets")
  public Object targets(@RequestParam int year, HttpServletRequest request) {
    return service.targets(year, auth.actor(request));
  }

  @PostMapping("/targets")
  public Object saveTarget(@RequestBody JsonNode body, HttpServletRequest request) {
    return service.saveTarget(body, auth.actor(request));
  }
}
