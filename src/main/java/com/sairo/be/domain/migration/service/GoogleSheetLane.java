package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class GoogleSheetLane {

  private static final String PREFIX = "sairo:google-sheet:lane:";
  private static final DefaultRedisScript<Long> RELEASE =
      new DefaultRedisScript<>(
          """
          if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
          return 0
          """,
          Long.class);

  private final StringRedisTemplate redis;

  public GoogleSheetLane(StringRedisTemplate redis) {
    this.redis = redis;
  }

  String acquire(long membershipId, Duration ttl) {
    String owner = UUID.randomUUID().toString();
    Boolean acquired;
    try {
      acquired = redis.opsForValue().setIfAbsent(PREFIX + membershipId, owner, ttl);
    } catch (RuntimeException e) {
      log.warn("구글 시트 실행권을 확인하지 못했습니다. failureType={}", e.getClass().getSimpleName());
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
    }
    if (!Boolean.TRUE.equals(acquired)) {
      throw new BusinessException(ErrorCode.RATE_LIMITED);
    }
    return owner;
  }

  void release(long membershipId, String owner) {
    try {
      redis.execute(RELEASE, List.of(PREFIX + membershipId), owner);
    } catch (RuntimeException e) {
      log.warn("구글 시트 실행권을 반납하지 못했습니다. failureType={}", e.getClass().getSimpleName());
    }
  }
}
