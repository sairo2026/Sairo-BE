package com.sairo.be.domain.legal.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

public final class GuestPrivacyDeadline {
  public static final int DAYS_FROM_INTAKE = 10;
  public static final int DAYS_FROM_CONVERSION = 7;

  private GuestPrivacyDeadline() {}

  public static Instant resultDueAt(Instant receivedAt, Instant convertedAt) {
    Instant intakeDueAt = receivedAt.plus(DAYS_FROM_INTAKE, ChronoUnit.DAYS);
    if (convertedAt == null) {
      return intakeDueAt;
    }
    Instant conversionDueAt = convertedAt.plus(DAYS_FROM_CONVERSION, ChronoUnit.DAYS);
    return conversionDueAt.isBefore(intakeDueAt) ? conversionDueAt : intakeDueAt;
  }
}
