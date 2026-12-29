package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.service.PropertyPhotoThumbnailService.Thumbnail;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

final class PhotoThumbnailCache {

  static final Duration TTL = Duration.ofMinutes(30);
  static final int MAX_ENTRY_BYTES = 64 * 1024;
  static final int MAX_TOTAL_BYTES = 8 * 1024 * 1024;
  static final int MAX_ENTRIES = 2_000;

  private record Entry(Thumbnail thumbnail, Instant expiresAt) {}

  private final Clock clock;
  private final Map<Long, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
  private int totalBytes;

  PhotoThumbnailCache(Clock clock) {
    this.clock = clock;
  }

  synchronized Optional<Thumbnail> get(long photoId) {
    Entry entry = entries.get(photoId);
    if (entry == null) {
      return Optional.empty();
    }
    if (!entry.expiresAt().isAfter(clock.instant())) {
      remove(photoId);
      return Optional.empty();
    }
    return Optional.of(entry.thumbnail());
  }

  synchronized void put(long photoId, Thumbnail thumbnail) {
    if (thumbnail.content().length > MAX_ENTRY_BYTES) {
      return;
    }
    remove(photoId);
    entries.put(photoId, new Entry(thumbnail, clock.instant().plus(TTL)));
    totalBytes += thumbnail.content().length;
    while (entries.size() > MAX_ENTRIES || totalBytes > MAX_TOTAL_BYTES) {
      remove(entries.keySet().iterator().next());
    }
  }

  synchronized int totalBytes() {
    return totalBytes;
  }

  private void remove(long photoId) {
    Entry removed = entries.remove(photoId);
    if (removed != null) {
      totalBytes -= removed.thumbnail().content().length;
    }
  }
}
