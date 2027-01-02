package com.sairo.be.domain.ops.service;

import java.util.Map;

public record OfficeUsageLevels(int warnPercent, Map<Kind, Long> limits) {

  public enum Kind {
    CUSTOMER,
    PROPERTY,
    TASK,
    CONTRACT,
    ACTIVE_USER
  }

  public enum Level {
    NO_LIMIT,
    NOT_COUNTED,
    NORMAL,
    NEAR,
    OVER;

    public boolean warns() {
      return this == NEAR || this == OVER;
    }
  }

  public OfficeUsageLevels {
    if (warnPercent < 1 || warnPercent > 100) {
      throw new IllegalStateException("sairo.office-usage.warn-percent must be between 1 and 100");
    }
    if (limits.values().stream().anyMatch(limit -> limit < 0)) {
      throw new IllegalStateException("sairo.office-usage limits must not be negative");
    }
    limits = Map.copyOf(limits);
  }

  public Long limit(Kind kind) {
    long limit = limits.getOrDefault(kind, 0L);
    return limit == 0 ? null : limit;
  }

  public Level level(Kind kind, Long used) {
    Long limit = limit(kind);
    if (limit == null) {
      return Level.NO_LIMIT;
    }
    if (used == null) {
      return Level.NOT_COUNTED;
    }
    if (used > limit) {
      return Level.OVER;
    }
    return used >= warnFrom(limit) ? Level.NEAR : Level.NORMAL;
  }

  public Long warnFrom(Kind kind) {
    Long limit = limit(kind);
    return limit == null ? null : warnFrom(limit);
  }

  private long warnFrom(long limit) {
    return limit / 100 * warnPercent + Math.ceilDiv(limit % 100 * warnPercent, 100L);
  }

  public double ratio(Kind kind, Long used) {
    Long limit = limit(kind);
    return limit == null || used == null ? 0 : (double) used / limit;
  }
}
