package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class GoogleSheetLane implements DisposableBean {

  static final Duration LEASE = Duration.ofSeconds(20);
  private static final Duration RENEW_EVERY = Duration.ofSeconds(5);
  private static final String PREFIX = "sairo:google-sheet:lane:";
  private static final DefaultRedisScript<Long> RENEW =
      new DefaultRedisScript<>(
          """
          if redis.call('GET', KEYS[1]) == ARGV[1] then
            return redis.call('PEXPIRE', KEYS[1], ARGV[2])
          end
          return 0
          """,
          Long.class);
  private static final DefaultRedisScript<Long> RELEASE =
      new DefaultRedisScript<>(
          """
          if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
          return 0
          """,
          Long.class);

  private final StringRedisTemplate redis;
  private final Duration lease;
  private final Duration renewEvery;
  private final ScheduledThreadPoolExecutor renewals;

  @Autowired
  public GoogleSheetLane(StringRedisTemplate redis) {
    this(redis, LEASE, RENEW_EVERY);
  }

  GoogleSheetLane(StringRedisTemplate redis, Duration lease, Duration renewEvery) {
    this.redis = redis;
    this.lease = lease;
    this.renewEvery = renewEvery;
    this.renewals =
        new ScheduledThreadPoolExecutor(
            1,
            runnable -> {
              Thread thread = new Thread(runnable, "google-sheet-lane");
              thread.setDaemon(true);
              return thread;
            });
    this.renewals.setRemoveOnCancelPolicy(true);
  }

  Hold acquire(long membershipId) {
    String key = PREFIX + membershipId;
    String owner = UUID.randomUUID().toString();
    Boolean acquired;
    try {
      acquired = redis.opsForValue().setIfAbsent(key, owner, lease);
    } catch (RuntimeException e) {
      log.warn("구글 시트 실행권을 확인하지 못했습니다. failureType={}", e.getClass().getSimpleName());
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    }
    if (!Boolean.TRUE.equals(acquired)) {
      throw new BusinessException(ErrorCode.RATE_LIMITED);
    }
    return new Hold(key, owner);
  }

  @Override
  public void destroy() {
    renewals.shutdownNow();
  }

  final class Hold implements AutoCloseable {

    private final String key;
    private final String owner;
    private final ScheduledFuture<?> renewal;

    private Hold(String key, String owner) {
      this.key = key;
      this.owner = owner;
      this.renewal =
          renewals.scheduleWithFixedDelay(
              this::renew, renewEvery.toMillis(), renewEvery.toMillis(), TimeUnit.MILLISECONDS);
    }

    void requireHeld() {
      if (!renew()) {
        log.warn("구글 시트 실행권을 잃어 저장하지 않습니다.");
        throw new BusinessException(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
      }
    }

    boolean renewForRevocation() {
      return renew();
    }

    private boolean renew() {
      try {
        Long renewed = redis.execute(RENEW, List.of(key), owner, String.valueOf(lease.toMillis()));
        return renewed != null && renewed == 1;
      } catch (RuntimeException e) {
        log.warn("구글 시트 실행권을 늘리지 못했습니다. failureType={}", e.getClass().getSimpleName());
        return false;
      }
    }

    @Override
    public void close() {
      renewal.cancel(false);
      try {
        redis.execute(RELEASE, List.of(key), owner);
      } catch (RuntimeException e) {
        log.warn("구글 시트 실행권을 반납하지 못했습니다. failureType={}", e.getClass().getSimpleName());
      }
    }
  }
}
