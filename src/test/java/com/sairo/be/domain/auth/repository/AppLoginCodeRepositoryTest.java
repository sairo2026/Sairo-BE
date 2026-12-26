package com.sairo.be.domain.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.support.HmacSupport;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@SuppressWarnings("unchecked")
class AppLoginCodeRepositoryTest {

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private final SetOperations<String, String> sets = mock(SetOperations.class);
  private final AppLoginCodeRepository repository = new AppLoginCodeRepository(redis);

  @BeforeEach
  void stubOperations() {
    when(redis.opsForValue()).thenReturn(values);
    when(redis.opsForSet()).thenReturn(sets);
  }

  private static String codeKey(String code) {
    return AppLoginCodeRepository.KEY_PREFIX + HmacSupport.sha256Hex(code);
  }

  @Test
  void 코드를_저장하면_사용자별_색인에도_같은_만료로_남긴다() {
    repository.save("code-1", 5L, "challenge", Duration.ofSeconds(60));

    verify(values).set(codeKey("code-1"), "5:challenge", Duration.ofSeconds(60));
    verify(sets).add(AppLoginCodeRepository.USER_KEY_PREFIX + "5", codeKey("code-1"));
    verify(redis).expire(AppLoginCodeRepository.USER_KEY_PREFIX + "5", Duration.ofSeconds(60));
  }

  @Test
  void 사용자의_미사용_코드를_모두_지우고_색인도_지운다() {
    String userKey = AppLoginCodeRepository.USER_KEY_PREFIX + "5";
    Set<String> keys = Set.of(codeKey("a"), codeKey("b"));
    when(sets.members(userKey)).thenReturn(keys);
    when(redis.delete(keys)).thenReturn(2L);

    assertThat(repository.purgeForUser(5L)).isEqualTo(2);

    verify(redis).delete(keys);
    verify(redis).delete(userKey);
  }

  @Test
  void 지울_코드가_없으면_코드_삭제를_부르지_않고_색인만_지운다() {
    String userKey = AppLoginCodeRepository.USER_KEY_PREFIX + "6";
    when(sets.members(userKey)).thenReturn(Set.of());

    assertThat(repository.purgeForUser(6L)).isZero();

    verify(redis, never()).delete(anyCollection());
    verify(redis).delete(userKey);
  }
}
