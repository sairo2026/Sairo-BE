package com.sairo.be.domain.billing.service;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class RepeatedFailures {

  private static final Duration TRACE_EVERY = Duration.ofDays(1);

  private final Map<String, Traced> traced = new ConcurrentHashMap<>();

  private record Traced(String cause, Instant at) {}

  boolean needsTrace(String key, RuntimeException failure, Instant now) {
    traced.values().removeIf(old -> !now.isBefore(old.at().plus(TRACE_EVERY)));
    Traced latest = new Traced(cause(failure), now);
    Traced before = traced.get(key);
    if (before != null && before.cause().equals(latest.cause())) {
      return false;
    }
    traced.put(key, latest);
    return true;
  }

  void clear(String key) {
    traced.remove(key);
  }

  static String cause(Throwable failure) {
    Throwable root = failure;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }
    String type = failure.getClass().getSimpleName() + "/" + root.getClass().getSimpleName();
    return root instanceof SQLException sql ? type + "/" + sql.getSQLState() : type;
  }
}
