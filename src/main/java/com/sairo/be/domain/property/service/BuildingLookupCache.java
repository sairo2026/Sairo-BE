package com.sairo.be.domain.property.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class BuildingLookupCache {

  static final int MAX_ENTRIES = 1000;
  static final int MAX_ENTRY_CHARS = 200_000;
  static final long MAX_TOTAL_CHARS = 8_000_000L;

  private record Entry(String value, Instant expiresAt) {}

  private final Clock clock;
  private final int maxEntries;
  private final int maxEntryChars;
  private final long maxTotalChars;
  private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
  private long totalChars;

  BuildingLookupCache(Clock clock) {
    this(clock, MAX_ENTRIES, MAX_ENTRY_CHARS, MAX_TOTAL_CHARS);
  }

  BuildingLookupCache(Clock clock, int maxEntries, int maxEntryChars, long maxTotalChars) {
    this.clock = clock;
    this.maxEntries = maxEntries;
    this.maxEntryChars = maxEntryChars;
    this.maxTotalChars = maxTotalChars;
  }

  synchronized String get(String key) {
    Entry entry = entries.get(key);
    if (entry == null) {
      return null;
    }
    if (!entry.expiresAt().isAfter(clock.instant())) {
      remove(key);
      return null;
    }
    return entry.value();
  }

  synchronized boolean put(String key, String value, Duration ttl) {
    if (value.length() > maxEntryChars || ttl.isZero() || ttl.isNegative()) {
      return false;
    }
    remove(key);
    entries.put(key, new Entry(value, clock.instant().plus(ttl)));
    totalChars += value.length();
    evict();
    return entries.containsKey(key);
  }

  synchronized int size() {
    return entries.size();
  }

  synchronized long totalChars() {
    return totalChars;
  }

  synchronized Set<String> keys() {
    return Set.copyOf(entries.keySet());
  }

  synchronized Duration ttlOf(String key) {
    Entry entry = entries.get(key);
    return entry == null ? null : Duration.between(clock.instant(), entry.expiresAt());
  }

  private void remove(String key) {
    Entry removed = entries.remove(key);
    if (removed != null) {
      totalChars -= removed.value().length();
    }
  }

  private void evict() {
    Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
    while ((entries.size() > maxEntries || totalChars > maxTotalChars) && iterator.hasNext()) {
      Map.Entry<String, Entry> eldest = iterator.next();
      totalChars -= eldest.getValue().value().length();
      iterator.remove();
    }
    if (entries.size() > maxEntries || totalChars > maxTotalChars) {
      entries.clear();
      totalChars = 0;
    }
  }
}
