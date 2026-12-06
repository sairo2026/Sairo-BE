package com.sairo.be.demo.service;

import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;

public final class DemoTimeline {

  private final Instant now;
  private final LocalDate today;

  private DemoTimeline(Instant now) {
    this.now = now;
    this.today = TimeRules.displayDate(now);
  }

  public static DemoTimeline of(Clock clock) {
    return new DemoTimeline(clock.instant().truncatedTo(ChronoUnit.MICROS));
  }

  public Instant now() {
    return now;
  }

  public LocalDate today() {
    return today;
  }

  public LocalDate day(int offset) {
    return today.plusDays(offset);
  }

  public Instant at(int dayOffset, int hour, int minute) {
    return at(day(dayOffset), hour, minute);
  }

  public Instant at(LocalDate date, int hour, int minute) {
    return date.atTime(hour, minute).atZone(TimeRules.DISPLAY_ZONE).toInstant();
  }

  public Instant ago(Duration duration) {
    return now.minus(duration);
  }

  public Instant hoursAgo(long hours) {
    return now.minus(Duration.ofHours(hours));
  }

  public Instant daysAgo(int days, int hour, int minute) {
    return at(-days, hour, minute);
  }

  public LocalDate lastMonth(int dayOfMonth) {
    return monthsAgo(1, dayOfMonth);
  }

  public LocalDate monthsAgo(int months, int dayOfMonth) {
    YearMonth month = YearMonth.from(today).minusMonths(months);
    return month.atDay(Math.min(dayOfMonth, month.lengthOfMonth()));
  }

  public Instant earlierOf(Instant candidate) {
    return candidate.isAfter(now) ? now : candidate;
  }
}
