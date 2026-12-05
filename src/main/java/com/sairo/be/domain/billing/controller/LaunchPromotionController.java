package com.sairo.be.domain.billing.controller;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.LaunchTrialEntitlementService;
import com.sairo.be.domain.billing.service.LaunchTrialEntitlementService.Entitlement;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.OWNER)
public class LaunchPromotionController {

  private final LaunchPromotionEnrollmentService enrollments;
  private final SubscriptionRepository subscriptions;
  private final LaunchTrialEntitlementService trials;

  public LaunchPromotionController(
      LaunchPromotionEnrollmentService enrollments,
      SubscriptionRepository subscriptions,
      LaunchTrialEntitlementService trials) {
    this.enrollments = enrollments;
    this.subscriptions = subscriptions;
    this.trials = trials;
  }

  @Operation(summary = "사무소 출시 혜택 자격과 현재 무료 이용기간 조회")
  @GetMapping("/api/subscriptions/launch-promotion")
  public ResponseEntity<LaunchPromotionResponse> current(
      @AuthenticationPrincipal StaffPrincipal owner) {
    OffsetDateTime currentTrialEndsAt =
        subscriptions
            .findByOfficeId(owner.officeId())
            .filter(subscription -> subscription.getStatus() == SubscriptionStatus.TRIAL)
            .map(subscription -> toDisplayOffset(subscription.getTrialEndsAt()))
            .orElse(null);
    Eligibility eligibility =
        enrollments
            .findByOffice(owner.officeId())
            .map(
                row ->
                    new Eligibility(
                        switch (row.status()) {
                          case INELIGIBLE -> EligibilityStatus.INELIGIBLE;
                          case PENDING -> EligibilityStatus.AWAITING_AVAILABILITY;
                          case ACTIVATED -> EligibilityStatus.PERIOD_CALCULATED;
                        },
                        row.offer().name(),
                        row.policyVersion(),
                        row.offer().freeMonths(),
                        toDisplayOffset(row.joinedAt()),
                        toDisplayOffset(row.serviceAvailableAt()),
                        toDisplayOffset(row.startsAt()),
                        toDisplayOffset(row.endsAt())))
            .orElse(null);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(new LaunchPromotionResponse(eligibility, currentTrialEndsAt));
  }

  @Operation(summary = "확정 견적에 따른 사무소 0원 이용 기간 적용")
  @PostMapping("/api/subscriptions/launch-promotion/apply")
  public ResponseEntity<Entitlement> apply(
      @AuthenticationPrincipal StaffPrincipal owner, @Valid @RequestBody ApplyRequest request) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(trials.activate(owner, request.quoteId()));
  }

  public record ApplyRequest(@NotNull UUID quoteId) {}

  public record LaunchPromotionResponse(
      Eligibility eligibility, OffsetDateTime currentTrialEndsAt) {}

  public enum EligibilityStatus {
    INELIGIBLE,
    AWAITING_AVAILABILITY,
    PERIOD_CALCULATED
  }

  public record Eligibility(
      EligibilityStatus status,
      String offer,
      String policyVersion,
      int freeMonths,
      OffsetDateTime joinedAt,
      OffsetDateTime serviceAvailableAt,
      OffsetDateTime eligibleStartsAt,
      OffsetDateTime eligibleEndsAt) {}
}
