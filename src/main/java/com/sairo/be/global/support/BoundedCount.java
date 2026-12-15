package com.sairo.be.global.support;

import java.time.Instant;

/** 상한까지만 센 건수. capped이면 실제 일치 건수가 total보다 많다. countedAt은 이 건수를 실제로 센 시각이다. */
public record BoundedCount(long total, boolean capped, Instant countedAt) {

  public static final int MAX_LIMIT = 10_000;

  public static BoundedCount exact(long total) {
    return new BoundedCount(total, false, Instant.now());
  }

  public static BoundedCount exact(ExactCountGate.Counted counted) {
    return new BoundedCount(counted.value(), false, counted.countedAt());
  }

  public static BoundedCount ofProbe(long probe, long limit) {
    Instant now = Instant.now();
    return probe > limit ? new BoundedCount(limit, true, now) : new BoundedCount(probe, false, now);
  }
}
