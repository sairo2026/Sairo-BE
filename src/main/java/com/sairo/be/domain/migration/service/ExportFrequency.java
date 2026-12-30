package com.sairo.be.domain.migration.service;

import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;

public enum ExportFrequency {
  MONTHLY(1),
  QUARTERLY(3);

  private static final int FIRST_MINUTE = 60;
  private static final int WINDOW_MINUTES = 300;
  private static final int SPREAD = 37;

  private final int months;

  ExportFrequency(int months) {
    this.months = months;
  }

  Instant next(long officeId, Instant after) {
    Duration offset =
        Duration.ofMinutes(FIRST_MINUTE + Math.floorMod(officeId * SPREAD, WINDOW_MINUTES));
    LocalDate day = TimeRules.displayDate(after).withDayOfMonth(1);
    while (true) {
      Instant slot = TimeRules.startOfDisplayDay(day).plus(offset);
      if ((day.getMonthValue() - 1) % months == 0 && slot.isAfter(after)) {
        return slot;
      }
      day = day.plusMonths(1);
    }
  }
}
