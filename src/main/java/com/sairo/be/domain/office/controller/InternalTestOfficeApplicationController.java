package com.sairo.be.domain.office.controller;

import com.sairo.be.domain.legal.dto.request.LegalNoticeConfirmationInput;
import com.sairo.be.domain.office.service.InternalTestOfficeApplicationService;
import com.sairo.be.domain.office.service.InternalTestOfficeApplicationService.StaffAssignment;
import com.sairo.be.domain.office.service.InternalTestOfficeApplicationService.Status;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@ConditionalOnProperty(name = "sairo.internal-test-office.enabled", havingValue = "true")
@RestController
@RequestMapping("/api/me")
@RequiresAccess(AccessPermission.AUTHENTICATED)
public class InternalTestOfficeApplicationController {

  public record Submission(@NotNull @Valid LegalNoticeConfirmationInput legalNoticeConfirmation) {}

  private final InternalTestOfficeApplicationService service;

  public InternalTestOfficeApplicationController(InternalTestOfficeApplicationService service) {
    this.service = service;
  }

  @GetMapping("/internal-test-office-application")
  public ResponseEntity<Status> get(@AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.get(principal.userId()));
  }

  @PostMapping("/internal-test-office-application")
  public ResponseEntity<Status> submit(
      @AuthenticationPrincipal StaffPrincipal principal, @Valid @RequestBody Submission body) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.submit(principal.userId(), body.legalNoticeConfirmation()));
  }

  @GetMapping("/internal-test-office-staff")
  public ResponseEntity<StaffAssignment> staff(@AuthenticationPrincipal StaffPrincipal principal) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(service.staffAssignment(principal.userId()));
  }
}
