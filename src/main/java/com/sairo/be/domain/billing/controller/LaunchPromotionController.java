package com.sairo.be.domain.billing.controller;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.access.AccessPermission;
import com.sairo.be.global.security.access.RequiresAccess;
import io.swagger.v3.oas.annotations.Operation;
import java.time.OffsetDateTime;
import org.springframework.context.annotation.Profile;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("!migrate")
@RestController
@RequiresAccess(AccessPermission.OWNER)
public class LaunchPromotionController {

  private final LaunchPromotionEnrollmentService enrollments;
  private final SubscriptionRepository subscriptions;

  public LaunchPromotionController(
      LaunchPromotionEnrollmentService enrollments, SubscriptionRepository subscriptions) {
    this.enrollments = enrollments;
    this.subscriptions = subscriptions;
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
