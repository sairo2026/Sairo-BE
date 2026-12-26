package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.service.OAuthStateService.AppBinding;
import com.sairo.be.global.port.KakaoOAuthPort;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

class KakaoAuthorizationServiceAppTest {

  private final KakaoOAuthPort port = mock(KakaoOAuthPort.class);
  private final OAuthStateService stateService = mock(OAuthStateService.class);
  private final KakaoAuthorizationService service =
      new KakaoAuthorizationService(port, stateService);

  @Test
  void 앱_시작은_세션_속성을_바꾸지_않고_상태에_맥락을_묶는다() {
    MockHttpSession session = new MockHttpSession();
    session.setAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE, "GRANT");
    AppBinding binding = new AppBinding("sairo-test://auth/kakao", "c".repeat(43));
    when(stateService.issueApp(session.getId(), binding)).thenReturn("app-state");
    when(port.buildAuthorizeUrl(anyString(), any())).thenReturn("https://kauth.example/authorize");

    String url = service.startApp(session, binding);

    assertThat(url).isEqualTo("https://kauth.example/authorize");
    assertThat(session.getAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE)).isEqualTo("GRANT");
    verify(port).buildAuthorizeUrl("app-state", KakaoAuthFlow.LOGIN.portFlow());
  }

  @Test
  void 웹_시작은_이전처럼_흐름_속성을_세션에_남기고_웹_상태를_만든다() {
    MockHttpSession session = new MockHttpSession();
    when(stateService.issue(session.getId())).thenReturn("web-state");
    when(port.buildAuthorizeUrl(anyString(), any())).thenReturn("https://kauth.example/authorize");

    service.start(session, KakaoAuthFlow.LOGIN);

    assertThat(session.getAttribute(KakaoAuthorizationService.FLOW_ATTRIBUTE)).isEqualTo("LOGIN");
    verify(stateService).issue(session.getId());
    verify(port).buildAuthorizeUrl("web-state", KakaoAuthFlow.LOGIN.portFlow());
  }

  @Test
  void 앱_콜백은_카카오_오류나_빈_코드면_카카오를_호출하지_않는다() {
    assertThat(service.resolveAppProviderKey(null, null)).isEmpty();
    assertThat(service.resolveAppProviderKey(" ", null)).isEmpty();
    assertThat(service.resolveAppProviderKey("code", "access_denied")).isEmpty();

    verifyNoInteractions(port);
  }

  @Test
  void 앱_콜백은_코드로_카카오_사용자_키를_돌려준다() {
    when(port.exchangeToken("code", KakaoAuthFlow.LOGIN.portFlow())).thenReturn("access");
    when(port.fetchUserId("access")).thenReturn(6001001L);

    assertThat(service.resolveAppProviderKey("code", null)).isEqualTo(Optional.of("6001001"));
  }
}
