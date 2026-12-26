package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.repository.AppLoginCodeRepository.Grant;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.RequestRateLimiter;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AppSessionServiceTest {

  private static final String VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
  private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
  private static final String CODE = "c".repeat(43);

  private final AppLoginCodeRepository codes = mock(AppLoginCodeRepository.class);
  private final AppUserRepository users = mock(AppUserRepository.class);
  private final MemberPrincipalFactory principalFactory = mock(MemberPrincipalFactory.class);
  private final RequestRateLimiter limiter = mock(RequestRateLimiter.class);
  private final AppSessionService service =
      new AppSessionService(
          codes,
          users,
          principalFactory,
          limiter,
          new KakaoAppLoginProperties(List.of("sairo-test://auth/kakao")));
  private final AppSessionService disabledService =
      new AppSessionService(
          codes, users, principalFactory, limiter, KakaoAppLoginProperties.disabled());

  @Test
  void RFC7636_부록_B의_값으로_챌린지를_계산한다() {
    assertThat(AppSessionService.challengeOf(VERIFIER)).isEqualTo(CHALLENGE);
  }

  @Test
  void 검증기가_맞으면_정상_계정으로_교환된다() {
    AppUser user = AppUser.registerWithKakao("6001001", "홍길동");
    when(codes.consume(CODE)).thenReturn(Optional.of(new Grant(5L, CHALLENGE)));
    when(users.findForShare(5L)).thenReturn(Optional.of(user));

    service.exchange(CODE, VERIFIER, "203.0.113.9");

    verify(principalFactory).create(user);
    verify(limiter).hit(MobileRateLimits.APP_LOGIN_EXCHANGE_IP, "203.0.113.9");
  }

  @Test
  void 허용_목록이_비면_이미_발급된_코드도_교환하지_않고_코드를_소비하지도_않는다() {
    when(codes.consume(CODE)).thenReturn(Optional.of(new Grant(5L, CHALLENGE)));

    assertThatThrownBy(() -> disabledService.exchange(CODE, VERIFIER, "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));

    verify(limiter).hit(MobileRateLimits.APP_LOGIN_EXCHANGE_IP, "203.0.113.9");
    verifyNoInteractions(codes, users, principalFactory);
  }

  @Test
  void 카카오_연결이_해제된_계정은_교환되지_않는다() {
    AppUser unlinked = AppUser.registerWithKakao("6001003", "해제");
    unlinked.applyKakaoUnlinkedByProvider(java.time.Instant.now());
    when(codes.consume(CODE)).thenReturn(Optional.of(new Grant(7L, CHALLENGE)));
    when(users.findForShare(7L)).thenReturn(Optional.of(unlinked));

    assertThatThrownBy(() -> service.exchange(CODE, VERIFIER, "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));

    verifyNoInteractions(principalFactory);
  }

  @Test
  void 세션_발급_뒤_재확인은_연결이_남은_활성_계정만_통과한다() {
    AppUser linked = AppUser.registerWithKakao("6001004", "연결");
    AppUser unlinked = AppUser.registerWithKakao("6001005", "해제");
    unlinked.applyKakaoUnlinkedByProvider(java.time.Instant.now());
    when(users.findForShare(8L)).thenReturn(Optional.of(linked));
    when(users.findForShare(9L)).thenReturn(Optional.of(unlinked));
    when(users.findForShare(10L)).thenReturn(Optional.empty());

    service.confirmStillLinked(8L);

    for (long id : new long[] {9L, 10L}) {
      assertThatThrownBy(() -> service.confirmStillLinked(id))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));
    }
  }

  @Test
  void 검증기가_다르면_거절하고_계정은_조회하지_않는다() {
    when(codes.consume(CODE)).thenReturn(Optional.of(new Grant(5L, CHALLENGE)));

    assertThatThrownBy(() -> service.exchange(CODE, "x".repeat(43), "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));

    verify(codes).consume(CODE);
    verify(users, never()).findForShare(any());
    verifyNoInteractions(principalFactory);
  }

  @Test
  void 코드_형식이_틀리면_저장소를_조회하지_않는다() {
    assertThatThrownBy(() -> service.exchange("short", VERIFIER, "203.0.113.9"))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> service.exchange(null, VERIFIER, "203.0.113.9"))
        .isInstanceOf(BusinessException.class);

    verifyNoInteractions(codes);
  }

  @Test
  void 없는_코드와_비활성_계정은_같은_오류다() {
    when(codes.consume(CODE)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.exchange(CODE, VERIFIER, "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));

    AppUser withdrawn = AppUser.registerWithKakao("6001002", "탈퇴");
    withdrawn.withdraw(java.time.Instant.now());
    when(codes.consume("d".repeat(43))).thenReturn(Optional.of(new Grant(6L, CHALLENGE)));
    when(users.findForShare(6L)).thenReturn(Optional.of(withdrawn));
    assertThatThrownBy(() -> service.exchange("d".repeat(43), VERIFIER, "203.0.113.9"))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.APP_LOGIN_CODE_INVALID));
  }
}
