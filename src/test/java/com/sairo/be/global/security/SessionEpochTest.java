package com.sairo.be.global.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@SuppressWarnings("unchecked")
class SessionEpochTest {

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private final SessionEpoch epoch = new SessionEpoch(redis);

  SessionEpochTest() {
    when(redis.opsForValue()).thenReturn(values);
  }

  @Test
  void 값이_없으면_0이고_있으면_그_값이다() {
    when(values.get(SessionEpoch.KEY_PREFIX + "1")).thenReturn(null);
    when(values.get(SessionEpoch.KEY_PREFIX + "2")).thenReturn("5");
    when(values.get(SessionEpoch.KEY_PREFIX + "3")).thenReturn("깨짐");

    assertThat(epoch.current(1L)).isZero();
    assertThat(epoch.current(2L)).isEqualTo(5L);
    assertThat(epoch.current(3L)).isEqualTo(-1L);
  }

  @Test
  void 올리면_값을_하나_늘리고_만료를_갱신한다() {
    epoch.advance(7L);

    verify(values).increment(SessionEpoch.KEY_PREFIX + "7");
    verify(redis).expire(SessionEpoch.KEY_PREFIX + "7", Duration.ofDays(30));
  }
}
