package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.billing.service.LaunchPaidPromotionSchedule.Schedule;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class LaunchPaidPromotionScheduleTest {

  @ParameterizedTest
  @CsvSource({
    "39000, 50, 19500, 1773",
    "59000, 50, 29500, 2682",
    "79000, 50, 39500, 3591",
    "39001, 50, 19500, 1773",
    "59000, 33, 39530, 3594"
  })
  void firstPaymentIsTheFlooredDiscountAndVatIsRoundedFromTheIncludedAmount(
      long monthly, int discount, long first, long vat) {
    assertThat(LaunchPaidPromotionSchedule.firstPaymentAmount(monthly, discount)).isEqualTo(first);
    assertThat(LaunchPaidPromotionSchedule.vatIncluded(first, 1000)).isEqualTo(vat);
  }

  @Test
  void rejectsDiscountsOutsideThePolicyRange() {
    assertThatThrownBy(() -> LaunchPaidPromotionSchedule.firstPaymentAmount(59000, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> LaunchPaidPromotionSchedule.firstPaymentAmount(59000, 91))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> LaunchPaidPromotionSchedule.schedule(Instant.EPOCH, 13))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @CsvSource({
    // 첫 결제(KST), 유료 끝, 무료 끝(정상 첫 청구 시작), 정상 첫 청구 끝
    "2026-12-07T10:15:30+09:00, 2027-01-07T10:15:30+09:00, 2027-04-07T10:15:30+09:00,"
        + " 2027-05-07T10:15:30+09:00",
    "2026-12-31T23:59:59+09:00, 2027-01-31T23:59:59+09:00, 2027-04-30T23:59:59+09:00,"
        + " 2027-05-31T23:59:59+09:00",
    "2026-12-30T00:00:00+09:00, 2027-01-30T00:00:00+09:00, 2027-04-30T00:00:00+09:00,"
        + " 2027-05-30T00:00:00+09:00",
    "2027-10-31T09:00:00+09:00, 2027-11-30T09:00:00+09:00, 2028-02-29T09:00:00+09:00,"
        + " 2028-03-31T09:00:00+09:00",
    "2026-10-31T09:00:00+09:00, 2026-11-30T09:00:00+09:00, 2027-02-28T09:00:00+09:00,"
        + " 2027-03-31T09:00:00+09:00",
    "2027-11-30T12:00:00+09:00, 2027-12-30T12:00:00+09:00, 2028-03-30T12:00:00+09:00,"
        + " 2028-04-30T12:00:00+09:00",
    "2028-02-29T08:00:00+09:00, 2028-03-29T08:00:00+09:00, 2028-06-29T08:00:00+09:00,"
        + " 2028-07-29T08:00:00+09:00",
    "2027-01-31T00:30:00+09:00, 2027-02-28T00:30:00+09:00, 2027-05-31T00:30:00+09:00,"
        + " 2027-06-30T00:30:00+09:00"
  })
  void periodsFollowTheKoreanCalendarAndClampToTheLastDayOfShortMonths(
      String paidAt, String paidEnd, String freeEnd, String normalEnd) {
    Schedule schedule =
        LaunchPaidPromotionSchedule.schedule(OffsetDateTime.parse(paidAt).toInstant(), 3);
    assertThat(schedule.paidPeriodStartsAt()).isEqualTo(OffsetDateTime.parse(paidAt).toInstant());
    assertThat(schedule.paidPeriodEndsAt()).isEqualTo(OffsetDateTime.parse(paidEnd).toInstant());
    assertThat(schedule.freePeriodEndsAt()).isEqualTo(OffsetDateTime.parse(freeEnd).toInstant());
    assertThat(schedule.firstNormalPeriodEndsAt())
        .isEqualTo(OffsetDateTime.parse(normalEnd).toInstant());
  }

  @Test
  void utcMidnightBoundariesUseTheKoreanDate() {
    // 2026-12-31 15:30 UTC는 KST 2027-01-01 00:30이다. 1월 1일 기준으로 센다.
    Schedule schedule =
        LaunchPaidPromotionSchedule.schedule(Instant.parse("2026-12-31T15:30:00Z"), 3);
    assertThat(schedule.paidPeriodEndsAt()).isEqualTo(Instant.parse("2027-01-31T15:30:00Z"));
    assertThat(schedule.freePeriodEndsAt()).isEqualTo(Instant.parse("2027-04-30T15:30:00Z"));
  }

  @ParameterizedTest
  @CsvSource({
    "2027-01-15T16:56:00+09:00, 2027-02-15T16:56:00+09:00, 2027-03-15T16:56:00+09:00",
    "2027-01-31T23:59:59+09:00, 2027-02-28T23:59:59+09:00, 2027-03-31T23:59:59+09:00",
    "2028-01-31T23:59:59+09:00, 2028-02-29T23:59:59+09:00, 2028-03-31T23:59:59+09:00"
  })
  void oneFreeMonthUsesTheOriginalApprovalDay(String approved, String paidEnd, String freeEnd) {
    Instant start = Instant.parse(approved);
    var shortTerm = LaunchPaidPromotionSchedule.schedule(start, 1);
    assertThat(shortTerm.paidPeriodStartsAt()).isEqualTo(start);
    assertThat(shortTerm.paidPeriodEndsAt()).isEqualTo(Instant.parse(paidEnd));
    assertThat(shortTerm.freePeriodEndsAt()).isEqualTo(Instant.parse(freeEnd));
    assertThat(LaunchPaidPromotionSchedule.schedule(start, 3).freePeriodEndsAt())
        .isAfter(shortTerm.freePeriodEndsAt());
  }

  @Test
  void zeroFreeMonthsResumesNormalBillingRightAfterThePaidMonth() {
    Schedule schedule =
        LaunchPaidPromotionSchedule.schedule(Instant.parse("2026-12-10T01:00:00.123456789Z"), 0);
    assertThat(schedule.paidPeriodStartsAt())
        .isEqualTo(Instant.parse("2026-12-10T01:00:00.123456Z"));
    assertThat(schedule.freePeriodEndsAt()).isEqualTo(schedule.paidPeriodEndsAt());
  }
}
