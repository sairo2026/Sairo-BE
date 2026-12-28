package com.sairo.be.domain.ops.controller;

import com.sairo.be.domain.office.service.InternalTestOfficeApplicationService;
import com.sairo.be.domain.office.service.InternalTestOfficeApplicationService.ReviewItem;
import com.sairo.be.domain.office.service.InternalTestOfficeApplicationService.Status;
import com.sairo.be.global.security.OperatorPrincipal;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import com.sairo.be.global.security.access.RequiresOperatorRole;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@ConditionalOnProperty(name = "sairo.internal-test-office.enabled", havingValue = "true")
@RestController
@RequestMapping("/api/ops")
@RequiresAccess(AccessPermission.OPERATOR)
@RequiresOperatorRole(OperatorRole.REVIEW)
public class OpsInternalTestOfficeApplicationController {

  public record Invitation(
      @NotNull @Positive Long applicantUserId,
      @Positive Long staffUserId,
      @NotBlank @Size(max = 100) String officeName) {}

  private final InternalTestOfficeApplicationService service;
  private final OperatorStepUpState stepUp;

  public OpsInternalTestOfficeApplicationController(
      InternalTestOfficeApplicationService service, OperatorStepUpState stepUp) {
    this.service = service;
    this.stepUp = stepUp;
  }

  @PostMapping("/internal-test-office-invitations")
  public Status invite(
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session,
      @Valid @RequestBody Invitation request) {
    stepUp.require(session);
    return service.invite(
        principal.operatorId(),
        request.applicantUserId(),
        request.staffUserId(),
        request.officeName().strip());
  }

  @GetMapping("/internal-test-office-applications")
  public ResponseEntity<List<ReviewItem>> pending() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.pending());
  }

  @PostMapping("/internal-test-office-applications/{id}/approve")
  public Status approve(
      @PathVariable long id,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return service.review(principal.operatorId(), id, true);
  }

  @PostMapping("/internal-test-office-applications/{id}/reject")
  public Status reject(
      @PathVariable long id,
      @AuthenticationPrincipal OperatorPrincipal principal,
      HttpSession session) {
    stepUp.require(session);
    return service.review(principal.operatorId(), id, false);
  }
}
