package com.sairo.be.global.security;

import java.time.Duration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class SessionEpoch {

  static final String KEY_PREFIX = "sairo:session-epoch:";
  private static final Duration TIME_TO_LIVE = Duration.ofDays(30);

  private final StringRedisTemplate redisTemplate;

  public SessionEpoch(StringRedisTemplate redisTemplate) {
    this.redisTemplate = redisTemplate;
  }

  public long current(Long userId) {
    String stored = redisTemplate.opsForValue().get(KEY_PREFIX + userId);
    if (stored == null) {
      return 0L;
    }
    try {
      return Long.parseLong(stored);
    } catch (NumberFormatException e) {
      return -1L;
    }
  }

  public void advance(Long userId) {
    String key = KEY_PREFIX + userId;
    Long advanced = redisTemplate.opsForValue().increment(key);
    if (advanced == null) {
      throw new IllegalStateException("세션 세대를 올리지 못했습니다.");
    }
    redisTemplate.expire(key, TIME_TO_LIVE);
  }
}
