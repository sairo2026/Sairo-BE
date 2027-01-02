package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.PgEnvironment;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class PromotionApprovalTimeTest {
  @Test
  void lateInquiryDoesNotMoveTheOriginalApprovalOrAcceptAnEarlierOrder() {
    Instant attempted = Instant.parse("2026-12-31T14:59:59.872Z");
    Instant resolved = Instant.parse("2027-01-01T15:05:00Z");
    assertThat(
            BillingChargeService.usableApprovalTime(PgEnvironment.LIVE, attempted, null, resolved))
        .isFalse();
    assertThat(
            BillingChargeService.usableApprovalTime(
                PgEnvironment.UNKNOWN, attempted, null, resolved))
        .isFalse();
    assertThat(
            BillingChargeService.usableApprovalTime(PgEnvironment.TEST, attempted, null, resolved))
        .isTrue();
    assertThat(
            BillingChargeService.usableApprovalTime(
                PgEnvironment.LIVE, attempted, Instant.parse("2026-12-31T14:59:59Z"), resolved))
        .isTrue();
    assertThat(
            BillingChargeService.usableApprovalTime(
                PgEnvironment.LIVE, attempted, attempted.minusSeconds(1), resolved))
        .isFalse();
    assertThat(
            BillingChargeService.usableApprovalTime(
                PgEnvironment.LIVE, attempted, resolved.plusSeconds(1), resolved))
        .isFalse();
    Instant approved = Instant.parse("2026-12-31T15:00:01Z");
    assertThat(
            BillingChargeService.usableApprovalTime(
                PgEnvironment.LIVE, attempted, approved, resolved))
        .isTrue();
    assertThat(LaunchPaidPromotionSchedule.schedule(approved, 3).freePeriodEndsAt())
        .isEqualTo(Instant.parse("2027-04-30T15:00:01Z"));
  }
}
