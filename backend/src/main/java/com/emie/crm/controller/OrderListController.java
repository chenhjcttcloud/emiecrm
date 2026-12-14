package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.OrderListService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/orders")
public class OrderListController {
  private final AuthService auth;
  private final OrderListService service;
  public OrderListController(AuthService auth, OrderListService service) { this.auth = auth; this.service = service; }

  @GetMapping("/list")
  public ResponseEntity<?> list(@RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int pageSize, @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "销售订单") String type, @RequestParam(defaultValue = "") String customer,
      @RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String updatedFrom, @RequestParam(defaultValue = "") String updatedTo,
      @RequestParam(defaultValue = "desc") String sort, HttpServletRequest request) {
    var actor = auth.actor(request);
    return ResponseEntity.ok().header("Cache-Control", "private, no-store").body(service.list(page, pageSize,
        new OrderListService.Filters(q, type, customer, status, owner, updatedFrom, updatedTo, sort), actor));
  }

  @GetMapping("/export")
  public ResponseEntity<String> export(@RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "销售订单") String type, @RequestParam(defaultValue = "") String customer,
      @RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "") String owner,
      @RequestParam(defaultValue = "") String updatedFrom, @RequestParam(defaultValue = "") String updatedTo,
      @RequestParam(defaultValue = "desc") String sort, HttpServletRequest request) {
    var actor = auth.actor(request);
    return ResponseEntity.ok().header("Cache-Control", "private, no-store")
        .header("Content-Disposition", "attachment; filename=orders.csv")
        .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
        .body(service.export(new OrderListService.Filters(q, type, customer, status, owner, updatedFrom, updatedTo, sort), actor));
  }
}
