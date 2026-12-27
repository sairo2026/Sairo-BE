package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.repository.AppLoginCodeRepository;
import com.sairo.be.domain.auth.service.KakaoAppLoginService.AppLoginContext;
import com.sairo.be.domain.auth.service.OAuthStateService.AppBinding;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SessionEpoch;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.TokenGenerator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

class KakaoAppLoginServiceTest {

  private static final String APP_URI = "sairo-test://auth/kakao";
  private static final String CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
  private static final String IP = "203.0.113.9";

  private final OAuthStateService states = mock(OAuthStateService.class);
  private final RequestRateLimiter limiter = mock(RequestRateLimiter.class);
  private final SessionEpoch epoch = mock(SessionEpoch.class);
  private final AppLoginCodeRepository codes = mock(AppLoginCodeRepository.class);
  private final TokenGenerator tokens = mock(TokenGenerator.class);
  private final KakaoAppLoginService service = serviceWith(List.of(APP_URI));

  private KakaoAppLoginService serviceWith(List<String> allowed) {
    return new KakaoAppLoginService(
        new KakaoAppLoginProperties(allowed), codes, tokens, states, limiter, epoch);
  }

  @Test
  void 로그인_전_세대는_이미_아는_사용자의_현재_세대이고_모르면_0이다() {
    when(epoch.current(5L)).thenReturn(4L);

    assertThat(service.snapshotBeforeLogin(Optional.of(5L)))
        .isEqualTo(new KakaoAppLoginService.LoginSnapshot(5L, 4L));
    assertThat(service.snapshotBeforeLogin(Optional.empty()))
        .isEqualTo(new KakaoAppLoginService.LoginSnapshot(null, 0L));
  }

  @Test
  void 코드는_로그인_전에_읽은_세대로_발급하고_사용자가_다르면_0으로_발급한다() {
    when(tokens.randomToken()).thenReturn("tok");
    AppLoginContext context = new AppLoginContext(APP_URI, CHALLENGE);

    service.issueCode(5L, new KakaoAppLoginService.LoginSnapshot(5L, 4L), context);
    service.issueCode(6L, new KakaoAppLoginService.LoginSnapshot(5L, 4L), context);
    service.issueCode(7L, new KakaoAppLoginService.LoginSnapshot(null, 0L), context);

    verify(codes).save("tok", 5L, 4L, CHALLENGE, KakaoAppLoginService.CODE_TIME_TO_LIVE);
    verify(codes).save("tok", 6L, 0L, CHALLENGE, KakaoAppLoginService.CODE_TIME_TO_LIVE);
    verify(codes).save("tok", 7L, 0L, CHALLENGE, KakaoAppLoginService.CODE_TIME_TO_LIVE);
    verify(epoch, never()).current(7L);
  }

  @Test
  void 웹_시작은_앱_값이_없으면_그대로_비어_있고_한도도_세지_않는다() {
    assertThat(service.parseStart(null, null, null, KakaoAuthFlow.LOGIN, IP)).isEmpty();
    assertThat(service.parseStart(null, null, null, KakaoAuthFlow.GRANT, IP)).isEmpty();

    verifyNoInteractions(limiter, states);
  }

  @Test
  void 앱_시작은_IP별_한도를_세고_맥락을_돌려준다() {
    Optional<AppLoginContext> context =
        service.parseStart("app", CHALLENGE, APP_URI, KakaoAuthFlow.LOGIN, IP);

    assertThat(context).contains(new AppLoginContext(APP_URI, CHALLENGE));
    verify(limiter).hit(MobileRateLimits.APP_LOGIN_START_IP, IP);
  }

  @Test
  void 허용_목록이_비면_한도를_세기_전에_막는다() {
    KakaoAppLoginService disabled = serviceWith(List.of());

    assertThatThrownBy(
            () -> disabled.parseStart("app", CHALLENGE, APP_URI, KakaoAuthFlow.LOGIN, IP))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));

    verifyNoInteractions(limiter, states);
  }

  @Test
  void 잘못된_앱_값은_거절하고_상태를_만들지_않는다() {
    assertThatThrownBy(
            () ->
                service.parseStart("app", CHALLENGE, "sairo-test://evil", KakaoAuthFlow.LOGIN, IP))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> service.parseStart("app", "short", APP_URI, KakaoAuthFlow.LOGIN, IP))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> service.parseStart("app", CHALLENGE, APP_URI, KakaoAuthFlow.GRANT, IP))
        .isInstanceOf(BusinessException.class);

    verifyNoInteractions(states);
  }

  @Test
  void 콜백은_세션이_없으면_상태를_소비하지_않고_빈_값이다() {
    assertThat(service.consumeState(null, "state", IP)).isEmpty();

    verify(limiter).hit(MobileRateLimits.APP_LOGIN_CALLBACK_IP, IP);
    verify(states, never())
        .consumeApp(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void 콜백은_상태에_묶인_맥락을_돌려준다() {
    MockHttpSession session = new MockHttpSession();
    when(states.consumeApp(session.getId(), "state"))
        .thenReturn(Optional.of(new AppBinding(APP_URI, CHALLENGE)));

    assertThat(service.consumeState(session, "state", IP))
        .contains(new AppLoginContext(APP_URI, CHALLENGE));
  }

  @Test
  void 콜백_때_허용_목록에서_빠진_복귀_주소나_깨진_챌린지는_거절한다() {
    MockHttpSession session = new MockHttpSession();
    when(states.consumeApp(session.getId(), "removed"))
        .thenReturn(Optional.of(new AppBinding("sairo-test://gone", CHALLENGE)));
    when(states.consumeApp(session.getId(), "broken"))
        .thenReturn(Optional.of(new AppBinding(APP_URI, "short")));

    assertThat(service.consumeState(session, "removed", IP)).isEmpty();
    assertThat(service.consumeState(session, "broken", IP)).isEmpty();
  }

  @Test
  void 콜백은_세션_속성을_읽거나_쓰지_않는다() {
    MockHttpSession session = new MockHttpSession();
    session.setAttribute("KAKAO_AUTH_FLOW", "GRANT");
    when(states.consumeApp(session.getId(), "state"))
        .thenReturn(Optional.of(new AppBinding(APP_URI, CHALLENGE)));

    service.consumeState(session, "state", IP);

    assertThat(session.getAttribute("KAKAO_AUTH_FLOW")).isEqualTo("GRANT");
    assertThat(session.isInvalid()).isFalse();
  }
}
