package com.sairo.be.domain.migration.service;

import java.util.HashMap;
import java.util.Map;

final class UploadCapacity {

  private final long total;
  private final int perOwner;
  private final Map<String, Integer> held = new HashMap<>();
  private long used;

  UploadCapacity(long total, int perOwner) {
    this.total = total;
    this.perOwner = perOwner;
  }

  synchronized boolean tryAcquire(String owner, long amount) {
    if (held.getOrDefault(owner, 0) >= perOwner || (used > 0 && amount > total - used)) {
      return false;
    }
    held.merge(owner, 1, Integer::sum);
    used += amount;
    return true;
  }

  synchronized void release(String owner, long amount) {
    held.computeIfPresent(owner, (key, count) -> count == 1 ? null : count - 1);
    used -= amount;
  }
}
