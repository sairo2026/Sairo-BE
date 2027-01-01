package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.property.service.PhotoUploadBuffer.Owner;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PhotoUploadBufferTest {
  private static final int SIZE = 4_000_001;
  private static final Owner OWNER = owner(1);
  private final byte[] part = new byte[PhotoUploadBuffer.PART];
  private Instant now = Instant.EPOCH;
  private final PhotoCompletionSlots completions = new PhotoCompletionSlots();
  private final PhotoUploadBuffer buffer =
      new PhotoUploadBuffer(
          new Clock() {
            @Override
            public ZoneId getZone() {
              return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
              return Clock.fixed(now, zone);
            }

            @Override
            public Instant instant() {
              return now;
            }
          },
          completions);

  private static Owner owner(int id) {
    return new Owner(id, id, id, id, "session-" + id);
  }

  private void send(Owner who, String key, int index, int length) {
    buffer.append(who, key, index, SIZE, new ByteArrayInputStream(part, 0, length), -1);
  }

  private void first(Owner who, String key) {
    send(who, key, 0, part.length);
  }

  private void last() {
    send(OWNER, "a", 1, SIZE - part.length);
  }

  private static void fails(Runnable action, ErrorCode code) {
    assertThatThrownBy(action::run)
        .isInstanceOfSatisfying(
            BusinessException.class, ex -> assertThat(ex.getErrorCode()).isEqualTo(code));
  }

  @Test
  void 사무소와_인스턴스_상한을_예약하고_기한을_연장하지_않는다() {
    first(OWNER, "a");
    fails(() -> first(new Owner(1, 9, 9, 9, "other"), "b"), ErrorCode.RATE_LIMITED);
    first(owner(2), "b");
    fails(() -> first(owner(3), "c"), ErrorCode.RATE_LIMITED);
    now = now.plusSeconds(179);
    first(OWNER, "a");
    now = now.plusSeconds(1);
    fails(this::last, ErrorCode.RESOURCE_NOT_FOUND);
    first(owner(3), "c");
    buffer.cancel(owner(3), "c");
    first(owner(3), "d");
  }

  @Test
  void 중복_순서_크기_변조와_다른_세션을_거부하고_실패한_조각은_남기지_않는다() {
    fails(this::last, ErrorCode.RESOURCE_NOT_FOUND);
    fails(() -> PhotoUploadBuffer.validateSize(4_000_000), ErrorCode.INVALID_REQUEST);
    fails(() -> PhotoUploadBuffer.validateSize(10 * 1024 * 1024 + 1), ErrorCode.INVALID_REQUEST);
    PhotoUploadBuffer.validateSize(10 * 1024 * 1024);
    first(OWNER, "a");
    fails(() -> buffer.cancel(new Owner(1, 1, 1, 1, "other"), "a"), ErrorCode.RESOURCE_NOT_FOUND);
    fails(() -> first(owner(2), "a"), ErrorCode.RESOURCE_NOT_FOUND);
    first(OWNER, "a");
    part[17] = 3;
    fails(() -> first(OWNER, "a"), ErrorCode.INVALID_REQUEST);
    fails(this::last, ErrorCode.RESOURCE_NOT_FOUND);
    fails(() -> send(OWNER, "a", 0, part.length - 1), ErrorCode.INVALID_REQUEST);
    first(OWNER, "a");
    fails(() -> send(OWNER, "a", 1, SIZE - part.length + 1), ErrorCode.INVALID_REQUEST);
    fails(this::last, ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 완료하는_동안_같은_키의_완료와_취소를_막고_이후_배열을_지운다() throws Exception {
    Arrays.fill(part, (byte) 5);
    first(OWNER, "a");
    last();
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (var pool = Executors.newSingleThreadExecutor()) {
      var future =
          pool.submit(
              () ->
                  buffer.finish(
                      OWNER,
                      "a",
                      SIZE,
                      bytes -> {
                        started.countDown();
                        try {
                          assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException ex) {
                          throw new AssertionError(ex);
                        }
                        assertThat(bytes[SIZE - 1]).isEqualTo((byte) 5);
                        return bytes;
                      }));
      try {
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        fails(() -> buffer.finish(OWNER, "a", SIZE, bytes -> true), ErrorCode.RATE_LIMITED);
        fails(() -> buffer.cancel(OWNER, "a"), ErrorCode.RATE_LIMITED);
      } finally {
        release.countDown();
      }
      byte[] erased = future.get(5, TimeUnit.SECONDS);
      assertThat(Arrays.equals(erased, new byte[SIZE])).isTrue();
      boolean replay = buffer.finish(OWNER, "a", SIZE, bytes -> bytes == null);
      assertThat(replay).isTrue();
    }
  }

  @Test
  void 최대_원본은_네_조각으로_합치고_등록_실패에도_슬롯을_반환한다() {
    int max = 10 * 1024 * 1024;
    for (int i = 0; i < 4; i++) {
      Arrays.fill(part, (byte) (1 + i));
      int length = Math.min(part.length, max - i * part.length);
      buffer.append(OWNER, "a", i, max, new ByteArrayInputStream(part, 0, length), length);
    }
    assertThatThrownBy(
            () ->
                buffer.finish(
                    OWNER,
                    "a",
                    max,
                    bytes -> {
                      for (int i = 0; i < 4; i++) {
                        assertThat(bytes[i * part.length]).isEqualTo((byte) (1 + i));
                      }
                      assertThat(bytes[max - 1]).isEqualTo((byte) 4);
                      throw new IllegalStateException("storage failure");
                    }))
        .isInstanceOf(IllegalStateException.class);
    first(OWNER, "b");
  }

  @Test
  void 느린_요청을_기다리면서도_만료된_원본을_회수하고_새로운_전송은_보존한다() {
    var delayed =
        new ByteArrayInputStream(part) {
          @Override
          public synchronized int read(byte[] b, int off, int len) {
            now = now.plusSeconds(181);
            first(OWNER, "a");
            return super.read(b, off, len);
          }
        };
    fails(
        () -> buffer.append(OWNER, "a", 0, SIZE, delayed, part.length),
        ErrorCode.RESOURCE_NOT_FOUND);
    last();
    buffer.cancel(OWNER, "a");
  }

  @Test
  void 완료_자리가_없으면_원본을_남겨_두고_잠시_뒤_다시_완료하게_한다() {
    first(OWNER, "a");
    last();
    completions.acquire();
    completions.acquire();

    assertThatThrownBy(() -> buffer.finish(OWNER, "a", SIZE, bytes -> true))
        .isInstanceOfSatisfying(
            BusinessException.class,
            ex -> {
              assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(ex.getDetails()).containsEntry("retryAfterSeconds", 2L);
            });

    completions.release();
    int received = buffer.finish(OWNER, "a", SIZE, bytes -> bytes.length);
    assertThat(received).isEqualTo(SIZE);
    completions.acquire();
  }
}
