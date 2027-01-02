package com.sairo.be.domain.property.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** 진행 중인 원본은 프로세스 안에서만 보관한다. 슬롯 교체 시 첫 조각부터 다시 받는다. */
@Profile("!migrate")
@Component
final class PhotoUploadBuffer {

  static final int PART = 3 * 1024 * 1024;
  private static final int MAX_UPLOADS = 2;
  private static final Duration TTL = Duration.ofMinutes(3);
  private final Map<String, Upload> uploads = new HashMap<>();
  private final Clock clock;
  private final PhotoCompletionSlots completions;

  PhotoUploadBuffer(Clock clock, PhotoCompletionSlots completions) {
    this.clock = clock;
    this.completions = completions;
  }

  record Owner(long officeId, long userId, long membershipId, long propertyId, String session) {}

  private static final class Upload {
    final Owner owner;
    final Instant expires;
    byte[] data;
    final int size;
    boolean finishing;
    int next;
    boolean busy;

    Upload(Owner owner, Instant expires, int size) {
      this.owner = owner;
      this.expires = expires;
      this.size = size;
      this.data = new byte[size];
    }
  }

  static void validateSize(int size) {
    PhotoSanitizer.requireSize(size);
    if (size <= 4_000_000) {
      throw invalid();
    }
  }

  void append(Owner owner, String key, int index, int size, InputStream input, long length) {
    validateSize(size);
    if (index < 0 || index > (size - 1) / PART) {
      cancel(owner, key);
      throw invalid();
    }
    int offset = index * PART;
    int count = Math.min(size - offset, PART);
    if (length >= 0 && length != count) {
      cancel(owner, key);
      throw invalid();
    }
    Upload slot = acquire(owner, key, index == 0 ? size : 0, false);
    if (slot == null) {
      throw missing();
    }
    boolean accepted = false;
    try {
      if (slot.size != size || slot.next < index) {
        throw invalid();
      }
      // 소켓을 기다리는 동안에는 원본 배열을 참조하지 않는다. 기한이 지나면 읽는 중에도 회수할 수 있다.
      byte[] scratch = new byte[8192];
      for (int pos = 0; pos < count; ) {
        int n = input.read(scratch, 0, Math.min(count - pos, scratch.length));
        if (n <= 0) {
          throw invalid();
        }
        copyOrCompare(slot, index, scratch, offset + pos, n);
        pos += n;
      }
      if (slot.next == index) {
        slot.next++;
      }
      if (input.read() != -1) {
        throw invalid();
      }
      requireFresh(slot);
      accepted = true;
    } catch (IOException e) {
      throw invalid();
    } finally {
      release(key, slot, accepted);
    }
  }

  private synchronized void copyOrCompare(
      Upload slot, int index, byte[] scratch, int offset, int n) {
    requireFresh(slot);
    if (slot.next == index) {
      System.arraycopy(scratch, 0, slot.data, offset, n);
    } else if (!Arrays.equals(slot.data, offset, offset + n, scratch, 0, n)) {
      throw invalid();
    }
  }

  <T> T finish(Owner owner, String key, int size, Function<byte[], T> complete) {
    Upload slot = acquire(owner, key, 0, true);
    if (slot == null) {
      return complete.apply(null); // 응답을 놓쳤거나 서버가 교체된 경우 DB의 완료 기록만 대조한다.
    }
    boolean waiting = false;
    try {
      if (slot.size != size || slot.next != (size - 1) / PART + 1) {
        throw invalid();
      }
      requireFresh(slot);
      waiting = true;
      completions.acquire();
      waiting = false;
      try {
        return complete.apply(slot.data);
      } finally {
        completions.release();
      }
    } finally {
      release(key, slot, waiting);
    }
  }

  void cancel(Owner owner, String key) {
    Upload slot = acquire(owner, key, 0, false);
    if (slot != null) {
      release(key, slot, false);
    }
  }

  // I/O, DB, 이미지 검사는 모니터 밖에서 한다. 처리 중인 슬롯도 계속 용량에 포함한다.
  private synchronized Upload acquire(Owner owner, String key, int createSize, boolean finishing) {
    evictExpired();
    Upload slot = uploads.get(key);
    if (slot == null && createSize != 0) {
      if (uploads.size() >= MAX_UPLOADS
          || uploads.values().stream().anyMatch(u -> u.owner.officeId() == owner.officeId())) {
        throw BusinessException.rateLimited(2);
      }
      slot = new Upload(owner, clock.instant().plus(TTL), createSize);
      uploads.put(key, slot);
      // 배치가 꺼진 서버에서도 정리한다. 지연 작업이 원본 배열이나 업로드 키를 붙잡지 않는다.
      CompletableFuture.delayedExecutor(TTL.toSeconds(), TimeUnit.SECONDS)
          .execute(this::evictExpired);
    }
    if (slot != null) {
      if (!owner.equals(slot.owner)) {
        throw missing();
      }
      if (slot.busy) {
        throw BusinessException.rateLimited(2);
      }
      slot.busy = true;
      slot.finishing = finishing;
    }
    return slot;
  }

  private synchronized void evictExpired() {
    Instant now = clock.instant();
    uploads
        .values()
        .removeIf(
            slot -> {
              if (slot.finishing || slot.expires.isAfter(now)) {
                return false;
              }
              Arrays.fill(slot.data, (byte) 0);
              slot.data = null;
              return true;
            });
  }

  private synchronized void release(String key, Upload slot, boolean retain) {
    if (uploads.get(key) != slot) {
      return;
    }
    slot.busy = false;
    slot.finishing = false;
    if (!retain || !clock.instant().isBefore(slot.expires)) {
      Arrays.fill(slot.data, (byte) 0);
      uploads.remove(key);
    }
  }

  private void requireFresh(Upload slot) {
    if (slot.data == null || !clock.instant().isBefore(slot.expires)) {
      throw missing();
    }
  }

  private static BusinessException invalid() {
    return new BusinessException(ErrorCode.INVALID_REQUEST);
  }

  private static BusinessException missing() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }
}
