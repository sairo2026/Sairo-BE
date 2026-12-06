package com.sairo.be.demo.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.sairo.be.demo.config.DemoProperties;
import com.sairo.be.demo.support.DemoTestTokens;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DemoLoginServiceTest {

  private final RequestRateLimiter rateLimiter = mock(RequestRateLimiter.class);
  private final String ownerToken = DemoTestTokens.random();
  private final String opsToken = DemoTestTokens.random();

  private DemoLoginService service(String tokens) {
    return new DemoLoginService(
        new DemoProperties(false, false, tokens),
        rateLimiter,
        null,
        null,
        null,
        null,
        null,
        null,
        Clock.systemUTC(),
        "https://demo.invalid");
  }

  @Test
  void 토큰_설정이_없으면_엔드포인트가_없는_것처럼_404로_답한다() {
    DemoLoginService service = service("");

    assertThatThrownBy(
            () ->
                service.loginMember(
                    "owner",
                    ownerToken,
                    new MockHttpServletRequest(),
                    new MockHttpServletResponse()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
    assertThatThrownBy(
            () ->
                service.loginOperator(
                    "ops", opsToken, new MockHttpServletRequest(), new MockHttpServletResponse()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
    verify(rateLimiter, never()).hit(any(), anyString());
  }

  @Test
  void 틀리거나_없는_토큰은_세션을_만들기_전에_403으로_거부한다() {
    DemoLoginService service = service("owner=" + ownerToken + ",ops=" + opsToken);

    for (String token : new String[] {null, "", DemoTestTokens.random(), opsToken}) {
      assertThatThrownBy(
              () ->
                  service.loginMember(
                      "owner", token, new MockHttpServletRequest(), new MockHttpServletResponse()))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    }
    assertThatThrownBy(
            () ->
                service.loginOperator(
                    "owner",
                    ownerToken,
                    new MockHttpServletRequest(),
                    new MockHttpServletResponse()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    verify(rateLimiter, org.mockito.Mockito.times(5)).hit(any(), anyString());
  }

  @Test
  void 운영자_persona가_구성원_경로로_오면_운영자_로그인_경로로_보낸다() {
    DemoLoginService service = service("ops=" + opsToken);

    String location =
        service.loginMember(
            "ops", opsToken, new MockHttpServletRequest(), new MockHttpServletResponse());

    assertThat(location)
        .startsWith(DemoLoginService.OPERATOR_LOGIN_PATH + "?persona=ops&token=")
        .endsWith(opsToken);
  }
}
