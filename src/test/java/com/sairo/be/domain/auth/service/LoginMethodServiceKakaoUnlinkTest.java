package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.domain.legal.service.KakaoUnlinkEventService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.util.ReflectionTestUtils;

class LoginMethodServiceKakaoUnlinkTest {

  private final AppUserRepository users = mock(AppUserRepository.class);
  private final AppLoginCodeRepository codes = mock(AppLoginCodeRepository.class);
  private final KakaoUnlinkEventService events = mock(KakaoUnlinkEventService.class);
  private final SessionEpoch epoch = mock(SessionEpoch.class);
  private final LoginMethodService service =
      new LoginMethodService(
          users,
          mock(UnusedAccountMergeService.class),
          mock(AccountMergeTicketService.class),
          mock(PasswordResetTokenRepository.class),
          mock(AdvisoryLock.class),
          mock(SignedTicketService.class),
          mock(PasswordPolicy.class),
          mock(PasswordHasher.class),
          mock(StepUpState.class),
          events,
          codes,
          epoch,
          Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"), ZoneOffset.UTC));

  private AppUser userWithBothLogins() {
    Instant now = Instant.parse("2026-12-01T00:00:00Z");
    AppUser user =
        AppUser.registerWithEmail("a@example.com", "hash", "홍길동", "010-1234-5678", now, now);
    user.linkKakao("6001001", now);
    ReflectionTestUtils.setField(user, "id", 5L);
    return user;
  }

  @Test
  void 설정에서_카카오_연결을_해제하면_행을_잠그고_미사용_앱_로그인_코드를_지운다() {
    AppUser user = userWithBothLogins();
    when(users.findForUpdate(5L)).thenReturn(Optional.of(user));

    service.unlink(5L, "kakao", new MockHttpSession());

    InOrder order = inOrder(users, events, epoch, codes);
    order.verify(users).findForUpdate(5L);
    order.verify(events).enqueueOutbound(5L, "6001001");
    order.verify(epoch).advance(5L);
    order.verify(codes).purgeAll(5L);
    assertThat(user.hasKakaoLogin()).isFalse();
  }

  @Test
  void 이메일_연결_해제는_앱_로그인_코드를_건드리지_않는다() {
    AppUser user = userWithBothLogins();
    when(users.findForUpdate(5L)).thenReturn(Optional.of(user));

    service.unlink(5L, "email", new MockHttpSession());

    verify(codes, never()).purgeAll(any());
    verify(epoch, never()).advance(any());
  }

  @Test
  void 마지막_로그인_수단이면_해제하지_않고_코드도_지우지_않는다() {
    AppUser kakaoOnly = AppUser.registerWithKakao("6001002", "카카오만");
    ReflectionTestUtils.setField(kakaoOnly, "id", 6L);
    when(users.findForUpdate(6L)).thenReturn(Optional.of(kakaoOnly));

    assertThatThrownBy(() -> service.unlink(6L, "kakao", new MockHttpSession()))
        .isInstanceOf(BusinessException.class);

    verify(codes, never()).purgeAll(any());
  }
}
