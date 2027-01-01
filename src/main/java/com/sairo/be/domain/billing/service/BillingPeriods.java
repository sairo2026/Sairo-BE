package com.sairo.be.domain.billing.service;

import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;

public final class BillingPeriods {

  public static final Duration RETURN_PERIOD = Duration.ofDays(30);
  public static final Duration PAST_DUE_RESTRICT_AFTER = Duration.ofDays(8);
  public static final Duration PAST_DUE_TERMINATE_AFTER = Duration.ofDays(30);
  public static final Duration PRE_PAYMENT_LIMIT = Duration.ofDays(30);

  private BillingPeriods() {}

  public static Instant boundary(Instant anchor, long monthsAfterAnchor) {
    return TimeRules.toDisplay(anchor).plusMonths(monthsAfterAnchor).toInstant();
  }

  static Instant boundaryOnDay(Instant start, int day) {
    ZonedDateTime next = TimeRules.toDisplay(start).plusMonths(1);
    return next.withDayOfMonth(Math.min(day, next.toLocalDate().lengthOfMonth())).toInstant();
  }

  static Instant restartAnchor(Instant start, Instant end) {
    ZonedDateTime startsAt = TimeRules.toDisplay(start);
    int day = TimeRules.toDisplay(end).getDayOfMonth();
    boolean standsInForALaterDay =
        day > startsAt.getDayOfMonth()
            && startsAt.getDayOfMonth() == startsAt.toLocalDate().lengthOfMonth()
            && boundaryOnDay(start, day).equals(end);
    return standsInForALaterDay ? boundary(end, -2) : start;
  }

  public static Instant returnPeriodEnd(Instant endedAt) {
    return endedAt.plus(RETURN_PERIOD);
  }

  public static boolean isInReturnPeriod(Instant endedAt, Instant now) {
    return endedAt != null && now.isBefore(returnPeriodEnd(endedAt));
  }
}
