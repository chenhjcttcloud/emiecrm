package com.emie.crm.controller;

import com.emie.crm.security.AuthService;
import com.emie.crm.service.SalesTargetUpdates;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
public class SalesTargetUpdatesController {
  private final AuthService auth;
  private final SalesTargetUpdates updates;

  public SalesTargetUpdatesController(AuthService auth, SalesTargetUpdates updates) {
    this.auth = auth;
    this.updates = updates;
  }

  @GetMapping(value = "/api/sales/targets/updates", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public ResponseEntity<SseEmitter> subscribe(HttpServletRequest request) throws IOException {
    auth.actor(request).require("business.read");
    return ResponseEntity.ok().header("Cache-Control", "private, no-store")
        .header("X-Accel-Buffering", "no").header("X-Content-Type-Options", "nosniff").body(updates.subscribe());
  }
}
