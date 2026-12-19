package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.simple.JdbcClient;

class CountJobStoreFailureTest {

  @SuppressWarnings("unchecked")
  @Test
  void Redis가_끊기면_작업_접수는_즉시_실패하고_실행_자리를_붙잡지_않는다() {
    var redis = mock(StringRedisTemplate.class);
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    when(values.get(org.mockito.ArgumentMatchers.anyString()))
        .thenThrow(new RedisConnectionFailureException("끊김"));
    var service =
        new CountJobService(
            new CountJobStore(redis),
            mock(JdbcClient.class),
            Clock.systemUTC(),
            new SimpleMeterRegistry(),
            1,
            60_000,
            600,
            30);
    var principal = new StaffPrincipal(1L, 1L, 7L, "시험", StaffRole.OWNER);
    for (int i = 0; i < 3; i++) {
      assertThatThrownBy(
              () -> service.start(principal, CountJobKind.CUSTOMER, "조건", (who, m, t) -> 1))
          .isInstanceOf(RedisConnectionFailureException.class);
    }
    assertThat(service).isNotNull();
  }
}
