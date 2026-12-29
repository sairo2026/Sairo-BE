package com.sairo.be.global.security.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.SecurityEventLogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

class AccessInterceptorSecurityLogTest {

  static class Probe {
    @RequiresAccess(AccessPermission.OWNER)
    public void handle() {}
  }

  static class MemberAuthentication extends AbstractAuthenticationToken
      implements TypedAuthentication {

    MemberAuthentication() {
      super(java.util.List.of());
      setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
      return null;
    }

    @Override
    public Object getPrincipal() {
      return "member";
    }

    @Override
    public PrincipalType principalType() {
      return PrincipalType.MEMBER;
    }

    @Override
    public AccessSubject accessSubject() {
      return AccessSubject.member(1L, 2L, 3L, StaffRole.AGENT);
    }
  }

  @AfterEach
  void clearContext() {
    SecurityContextHolder.clearContext();
  }

  private static MockHttpServletRequest request() {
    MockHttpServletRequest request =
        new MockHttpServletRequest("GET", "/api/offices/123456/secret-member@example.com");
    request.setAttribute(
        HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/offices/{officeId}/{name}");
    return request;
  }

  private static AccessInterceptor interceptor(ErrorCode denial) {
    AccessPolicy policy = mock(AccessPolicy.class);
    doThrow(new BusinessException(denial)).when(policy).check(any());
    return new AccessInterceptor(policy, null, null, "http://localhost:3000");
  }

  private static HandlerMethod handler() throws NoSuchMethodException {
    return new HandlerMethod(new Probe(), Probe.class.getMethod("handle"));
  }

  @Test
  void 로그인한_구성원이_403으로_막히면_라우트_템플릿과_역할만_남긴다() throws Exception {
    SecurityContextHolder.getContext().setAuthentication(new MemberAuthentication());
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      assertThatThrownBy(
              () ->
                  interceptor(ErrorCode.FORBIDDEN)
                      .preHandle(request(), new MockHttpServletResponse(), handler()))
          .isInstanceOf(BusinessException.class);

      assertThat(capture.lines())
          .containsExactly(
              "SECURITY_EVENT type=ACCESS_DENIED_BURST_CANDIDATE outcome=DENIED"
                  + " route=/api/offices/{officeId}/{name} principal=MEMBER role=AGENT");
      assertThat(capture.lines().get(0)).doesNotContain("123456").doesNotContain("example.com");
    }
  }

  @Test
  void 로그인하지_않은_요청의_403도_주체_없이_남긴다() throws Exception {
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      assertThatThrownBy(
              () ->
                  interceptor(ErrorCode.FORBIDDEN)
                      .preHandle(request(), new MockHttpServletResponse(), handler()))
          .isInstanceOf(BusinessException.class);

      assertThat(capture.lines())
          .containsExactly(
              "SECURITY_EVENT type=ACCESS_DENIED_BURST_CANDIDATE outcome=DENIED"
                  + " route=/api/offices/{officeId}/{name}");
    }
  }

  @Test
  void 인증이_없어서_막힌_401은_남기지_않는다() throws Exception {
    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      assertThatThrownBy(
              () ->
                  interceptor(ErrorCode.UNAUTHENTICATED)
                      .preHandle(request(), new MockHttpServletResponse(), handler()))
          .isInstanceOf(BusinessException.class);

      assertThat(capture.lines()).isEmpty();
    }
  }
}
