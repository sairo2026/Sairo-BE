package com.sairo.be.domain.auth.repository;

import com.sairo.be.global.port.AppLoginCodePurge;
import com.sairo.be.global.support.HmacSupport;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
@RequiredArgsConstructor
public class AppLoginCodeRepository implements AppLoginCodePurge {

  public static final String KEY_PREFIX = "sairo:app-login-code:";
  public static final String USER_KEY_PREFIX = "sairo:app-login-user:";

  public record Grant(Long userId, String challenge) {}

  private final StringRedisTemplate redisTemplate;

  public void save(String code, Long userId, String challenge, Duration timeToLive) {
    String codeKey = key(code);
    redisTemplate.opsForValue().set(codeKey, userId + ":" + challenge, timeToLive);
    String userKey = USER_KEY_PREFIX + userId;
    redisTemplate.opsForSet().add(userKey, codeKey);
    redisTemplate.expire(userKey, timeToLive);
  }

  @Override
  public int purgeAll(Long userId) {
    String userKey = USER_KEY_PREFIX + userId;
    Set<String> codeKeys = redisTemplate.opsForSet().members(userKey);
    int removed = 0;
    if (codeKeys != null && !codeKeys.isEmpty()) {
      Long deleted = redisTemplate.delete(codeKeys);
      removed = deleted == null ? 0 : deleted.intValue();
    }
    redisTemplate.delete(userKey);
    return removed;
  }

  public Optional<Grant> consume(String code) {
    String stored = redisTemplate.opsForValue().getAndDelete(key(code));
    if (stored == null) {
      return Optional.empty();
    }
    int separator = stored.indexOf(':');
    if (separator <= 0) {
      return Optional.empty();
    }
    try {
      return Optional.of(
          new Grant(Long.valueOf(stored.substring(0, separator)), stored.substring(separator + 1)));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  private String key(String code) {
    return KEY_PREFIX + HmacSupport.sha256Hex(code);
  }
}
