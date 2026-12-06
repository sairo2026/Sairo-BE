package com.sairo.be.domain.billing.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * 출시 유료 프로모션의 금액과 기간 계산이다. DB 검사(V61)와 같은 식을 쓴다. 첫 결제 금액은 정상 월 이용료에 (100 - 할인율)을 곱해 100으로 나눈 몫(원 미만
 * 버림)이고, 부가세는 부가세 포함 금액에서 반올림해 나눈다. 기간은 첫 결제 시각부터 한국 시간 달력의 같은 날짜로 세고, 그 날짜가 없는 달은 말일로 맞춘다.
 */
public final class LaunchPaidPromotionSchedule {

  private LaunchPaidPromotionSchedule() {}

  public static long firstPaymentAmount(long monthlyAmountWon, int discountPercent) {
    if (monthlyAmountWon < 0 || discountPercent < 1 || discountPercent > 90) {
      throw new IllegalArgumentException("invalid promotion terms");
    }
    return Math.floorDiv(Math.multiplyExact(monthlyAmountWon, 100 - discountPercent), 100);
  }

  public static long vatIncluded(long amountWon, int vatRateBp) {
    return BigDecimal.valueOf(amountWon)
        .multiply(BigDecimal.valueOf(vatRateBp))
        .divide(BigDecimal.valueOf(10000L + vatRateBp), 0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  public static Schedule schedule(Instant firstPaymentAt, int freeMonths) {
    if (freeMonths < 0 || freeMonths > 12) {
      throw new IllegalArgumentException("invalid free months");
    }
    Instant start = firstPaymentAt.truncatedTo(ChronoUnit.MICROS);
    Instant paidEnd = BillingPeriods.boundary(start, 1);
    Instant freeEnd = BillingPeriods.boundary(start, 1L + freeMonths);
    Instant firstNormalPeriodEnd = BillingJobService.nextBoundary(start, freeEnd);
    return new Schedule(start, paidEnd, freeEnd, firstNormalPeriodEnd);
  }

  /**
   * 첫 결제 시각 기준 일정이다. 무료 기간은 {@code paidPeriodEndsAt}부터 {@code freePeriodEndsAt} 직전까지이고, 정상 요금 첫 청구는
   * {@code freePeriodEndsAt}에 시작하는 한 달({@code firstNormalPeriodEndsAt}까지)이다.
   */
  public record Schedule(
      Instant paidPeriodStartsAt,
      Instant paidPeriodEndsAt,
      Instant freePeriodEndsAt,
      Instant firstNormalPeriodEndsAt) {}
}
