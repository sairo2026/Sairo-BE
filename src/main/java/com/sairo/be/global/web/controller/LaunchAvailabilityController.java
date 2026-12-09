package com.sairo.be.global.web.controller;

import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.security.access.RequiresAccess;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
public class LaunchAvailabilityController {

  private final LaunchAccess launchAccess;

  public LaunchAvailabilityController(LaunchAccess launchAccess) {
    this.launchAccess = launchAccess;
  }

  @GetMapping("/api/public/launch-availability")
  @RequiresAccess(AccessPermission.PUBLIC)
  public ResponseEntity<LaunchAccess.Availability> availability() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .header("Cross-Origin-Resource-Policy", "same-site")
        .body(launchAccess.availability());
  }
}
