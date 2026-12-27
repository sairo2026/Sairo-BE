package com.sairo.be.domain.auth.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.support.HmacSupport;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@SuppressWarnings("unchecked")
class AppLoginCodeRepositoryTest {

  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private final SetOperations<String, String> sets = mock(SetOperations.class);
  private final SessionEpoch epoch = mock(SessionEpoch.class);
  private final AppLoginCodeRepository repository = new AppLoginCodeRepository(redis, epoch);

  @BeforeEach
  void stubOperations() {
    when(redis.opsForValue()).thenReturn(values);
    when(redis.opsForSet()).thenReturn(sets);
  }

  private static String codeKey(String code) {
    return AppLoginCodeRepository.KEY_PREFIX + HmacSupport.sha256Hex(code);
  }

  @Test
  void 코드를_저장하면_색인을_먼저_넣고_본문에_세션_세대를_함께_남긴다() {
    when(epoch.current(5L)).thenReturn(7L);

    repository.save("code-1", 5L, 7L, "challenge", Duration.ofSeconds(60));

    InOrder order = inOrder(sets, values);
    order.verify(sets).add(AppLoginCodeRepository.USER_KEY_PREFIX + "5", codeKey("code-1"));
    order.verify(values).set(codeKey("code-1"), "5:7:challenge", Duration.ofSeconds(60));
    verify(redis).expire(AppLoginCodeRepository.USER_KEY_PREFIX + "5", Duration.ofSeconds(60));
    verify(redis, never()).delete(codeKey("code-1"));
  }

  @Test
  void 저장하는_사이_세션_세대가_바뀌면_방금_쓴_본문과_색인을_지운다() {
    when(epoch.current(5L)).thenReturn(8L);

    repository.save("code-1", 5L, 7L, "challenge", Duration.ofSeconds(60));

    verify(redis).delete(codeKey("code-1"));
    verify(sets).remove(AppLoginCodeRepository.USER_KEY_PREFIX + "5", codeKey("code-1"));
  }

  @Test
  void 소비하면_사용자와_세션_세대와_챌린지를_돌려주고_모양이_틀린_값은_거절한다() {
    when(values.getAndDelete(codeKey("ok"))).thenReturn("5:7:abc");
    when(values.getAndDelete(codeKey("old"))).thenReturn("5:abc");
    when(values.getAndDelete(codeKey("bad"))).thenReturn("5:x:abc");

    assertThat(repository.consume("ok")).contains(new AppLoginCodeRepository.Grant(5L, 7L, "abc"));
    assertThat(repository.consume("old")).isEmpty();
    assertThat(repository.consume("bad")).isEmpty();
  }

  @Test
  void 사용자의_미사용_코드를_모두_지우고_색인도_지운다() {
    String userKey = AppLoginCodeRepository.USER_KEY_PREFIX + "5";
    Set<String> keys = Set.of(codeKey("a"), codeKey("b"));
    when(sets.members(userKey)).thenReturn(keys);
    when(redis.delete(keys)).thenReturn(2L);

    assertThat(repository.purgeAll(5L)).isEqualTo(2);

    verify(redis).delete(keys);
    verify(redis).delete(userKey);
  }

  @Test
  void 지울_코드가_없으면_코드_삭제를_부르지_않고_색인만_지운다() {
    String userKey = AppLoginCodeRepository.USER_KEY_PREFIX + "6";
    when(sets.members(userKey)).thenReturn(Set.of());

    assertThat(repository.purgeAll(6L)).isZero();

    verify(redis, never()).delete(anyCollection());
    verify(redis).delete(userKey);
  }
}
