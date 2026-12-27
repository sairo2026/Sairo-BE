package com.sairo.be.domain.auth.repository;

import com.sairo.be.global.port.AppLoginCodePurge;
import com.sairo.be.global.security.SessionEpoch;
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

  public record Grant(Long userId, long epoch, String challenge) {}

  private final StringRedisTemplate redisTemplate;
  private final SessionEpoch sessionEpoch;

  public void save(String code, Long userId, String challenge, Duration timeToLive) {
    long epoch = sessionEpoch.current(userId);
    String codeKey = key(code);
    String userKey = USER_KEY_PREFIX + userId;
    redisTemplate.opsForSet().add(userKey, codeKey);
    redisTemplate.expire(userKey, timeToLive);
    redisTemplate.opsForValue().set(codeKey, userId + ":" + epoch + ":" + challenge, timeToLive);
    if (sessionEpoch.current(userId) != epoch) {
      redisTemplate.delete(codeKey);
      redisTemplate.opsForSet().remove(userKey, codeKey);
    }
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
    String[] parts = stored.split(":", 3);
    if (parts.length != 3) {
      return Optional.empty();
    }
    try {
      return Optional.of(new Grant(Long.valueOf(parts[0]), Long.parseLong(parts[1]), parts[2]));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  private String key(String code) {
    return KEY_PREFIX + HmacSupport.sha256Hex(code);
  }
}
