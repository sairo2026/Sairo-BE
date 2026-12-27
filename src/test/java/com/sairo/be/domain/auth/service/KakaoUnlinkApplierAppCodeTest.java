package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.legal.service.KakaoUnlinkEventService;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.security.SessionTerminator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

class KakaoUnlinkApplierAppCodeTest {

  private final AppUserRepository users = mock(AppUserRepository.class);
  private final KakaoUnlinkEventService events = mock(KakaoUnlinkEventService.class);
  private final SessionTerminator terminator = mock(SessionTerminator.class);
  private final AppLoginCodeRepository codes = mock(AppLoginCodeRepository.class);
  private final SessionEpoch epoch = mock(SessionEpoch.class);
  private final KakaoProperties properties = mock(KakaoProperties.class);
  private final KakaoUnlinkApplier applier =
      new KakaoUnlinkApplier(
          users,
          events,
          terminator,
          codes,
          epoch,
          properties,
          Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC));

  @Test
  void 연결_해제가_적용되면_그_사용자의_미사용_앱_로그인_코드를_지운다() {
    AppUser user = AppUser.registerWithKakao("6001001", "홍길동");
    ReflectionTestUtils.setField(user, "id", 5L);
    when(properties.appId()).thenReturn("app-1");
    when(users.findByKakaoProviderKeyForUpdate("6001001")).thenReturn(Optional.of(user));

    applier.apply("app-1", "6001001", "UNLINK_FROM_KAKAO_ACCOUNT");

    InOrder order = inOrder(epoch, codes);
    order.verify(epoch).advance(5L);
    order.verify(codes).purgeAll(5L);
    verify(terminator).terminateAll(5L);
    assertThat(user.hasKakaoLogin()).isFalse();
  }

  @Test
  void 적용되지_않는_연결_해제는_코드를_건드리지_않는다() {
    when(properties.appId()).thenReturn("app-1");

    applier.apply("other-app", "6001001", "UNLINK_FROM_KAKAO_ACCOUNT");

    verifyNoInteractions(codes, epoch);
  }
}
