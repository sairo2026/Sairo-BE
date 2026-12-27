package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.KakaoAppLoginService;
import com.sairo.be.domain.auth.service.KakaoAppLoginService.AppLoginContext;
import com.sairo.be.domain.auth.service.KakaoAppLoginService.LoginSnapshot;
import com.sairo.be.domain.auth.service.KakaoAuthFlow;
import com.sairo.be.domain.auth.service.KakaoAuthorizationService;
import com.sairo.be.domain.auth.service.KakaoLoginService;
import com.sairo.be.domain.auth.service.KakaoLoginService.KakaoLoginOutcome;
import com.sairo.be.global.security.MemberSessionManager;
import com.sairo.be.global.security.StaffPrincipal;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

class AuthControllerAppCallbackTest {

  private static final String FRONT = "http://localhost:3000";

  private final KakaoAuthorizationService authorization = mock(KakaoAuthorizationService.class);
  private final KakaoLoginService login = mock(KakaoLoginService.class);
  private final KakaoAppLoginService appLogin = mock(KakaoAppLoginService.class);
  private final AuthController controller =
      new AuthController(
          authorization,
          login,
          mock(AccessContextService.class),
          mock(MemberSessionManager.class),
          appLogin,
          FRONT);

  private final MockHttpServletRequest request = new MockHttpServletRequest();
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  @Test
  void 앱_형식_state가_저장소에서_사라져도_웹_경로로_넘기지_않고_웹_세션_속성을_건드리지_않는다() throws Exception {
    MockHttpSession session = (MockHttpSession) request.getSession(true);
    session.setAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE, "LOGIN");
    when(appLogin.isAppState("app.expired")).thenReturn(true);
    when(appLogin.consumeState(any(), eq("app.expired"), any())).thenReturn(Optional.empty());

    controller.callback("kakao-code", "app.expired", null, request, response);

    assertThat(response.getRedirectedUrl()).isEqualTo(FRONT + "/login?error=auth_failed");
    assertThat(session.getAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE)).isEqualTo("LOGIN");
    assertThat(session.isInvalid()).isFalse();
    verifyNoInteractions(login);
    verify(authorization, org.mockito.Mockito.never())
        .resolveProviderKey(any(), any(), anyString(), anyString(), any());
  }

  @Test
  void 앱_콜백은_사용자_조회_직후_로그인_처리_전에_세션_세대를_읽어_그_값으로_코드를_발급한다() throws Exception {
    MockHttpSession session = (MockHttpSession) request.getSession(true);
    session.setAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE, "LOGIN");
    AppLoginContext context = new AppLoginContext("sairo-test://auth/kakao", "c".repeat(43));
    LoginSnapshot snapshot = new LoginSnapshot(5L, 4L);
    StaffPrincipal principal = new StaffPrincipal(5L, null, null, "홍길동", null);
    when(appLogin.isAppState("app.ok")).thenReturn(true);
    when(appLogin.consumeState(any(), eq("app.ok"), any())).thenReturn(Optional.of(context));
    when(authorization.resolveAppProviderKey("kakao-code", null)).thenReturn(Optional.of("6001"));
    when(login.findUserId("6001")).thenReturn(Optional.of(5L));
    when(appLogin.snapshotBeforeLogin(Optional.of(5L))).thenReturn(snapshot);
    when(login.loginOrRegister(eq("6001"), any()))
        .thenReturn(Optional.of(new KakaoLoginOutcome(principal, true)));
    when(appLogin.issueCode(5L, snapshot, context)).thenReturn("issued");
    when(appLogin.successLocation(context, "issued")).thenReturn("sairo-test://auth/kakao?code=x");

    controller.callback("kakao-code", "app.ok", null, request, response);

    InOrder order = inOrder(login, appLogin);
    order.verify(login).findUserId("6001");
    order.verify(appLogin).snapshotBeforeLogin(Optional.of(5L));
    order.verify(login).loginOrRegister(eq("6001"), any());
    order.verify(appLogin).issueCode(5L, snapshot, context);
    assertThat(response.getHeader("Location")).isEqualTo("sairo-test://auth/kakao?code=x");
  }

  @Test
  void 웹_형식_state는_이전처럼_웹_경로로_처리한다() throws Exception {
    MockHttpSession session = (MockHttpSession) request.getSession(true);
    session.setAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE, "LOGIN");
    when(appLogin.isAppState("plain-state")).thenReturn(false);
    when(authorization.resolveProviderKey(
            session, KakaoAuthFlow.LOGIN, "kakao-code", "plain-state", null))
        .thenReturn(Optional.empty());

    controller.callback("kakao-code", "plain-state", null, request, response);

    assertThat(response.getRedirectedUrl()).isEqualTo(FRONT + "/login?error=auth_failed");
    verify(authorization)
        .resolveProviderKey(session, KakaoAuthFlow.LOGIN, "kakao-code", "plain-state", null);
    verify(appLogin, org.mockito.Mockito.never()).consumeState(any(), anyString(), any());
  }
}
