package com.sairo.be.global.support;

/** 상한까지만 센 건수. capped이면 실제 일치 건수가 total보다 많다. */
public record BoundedCount(long total, boolean capped) {

  public static final int MAX_LIMIT = 10_000;

  public static BoundedCount exact(long total) {
    return new BoundedCount(total, false);
  }

  public static BoundedCount ofProbe(long probe, long limit) {
    return probe > limit ? new BoundedCount(limit, true) : new BoundedCount(probe, false);
  }
}
