package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.SecurityEventLogCapture;
import com.sairo.be.global.web.ClientRequestInfo;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LoginSecurityEventLogTest {

  private static final String EMAIL = "agent@example.com";

  @Test
  void 비밀번호가_틀리면_이메일_없이_LOGIN_FAILURE_한_줄을_남긴다() {
    var users = mock(AppUserRepository.class);
    var hasher = mock(PasswordHasher.class);
    var guard = mock(PasswordAttemptGuard.class);
    var user = mock(AppUser.class);
    when(users.findIdByEmail(EMAIL)).thenReturn(Optional.of(42L));
    when(users.findById(42L)).thenReturn(Optional.of(user));
    when(user.isActive()).thenReturn(true);
    when(user.getEmail()).thenReturn(EMAIL);
    when(user.hasEmailLogin()).thenReturn(true);
    when(user.getPasswordHash()).thenReturn("fixture-hash");
    when(hasher.matches("wrong-password", "fixture-hash")).thenReturn(false);
    when(guard.recordFailureState(EMAIL))
        .thenReturn(new PasswordAttemptGuard.FailureState(1, null));
    var service =
        new EmailLoginService(
            users,
            hasher,
            mock(RequestRateLimiter.class),
            mock(LoginHistoryService.class),
            mock(MemberPrincipalFactory.class),
            guard,
            mock(AdvisoryLock.class));

    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      assertThatThrownBy(
              () ->
                  service.login(
                      EMAIL,
                      "wrong-password",
                      new ClientRequestInfo("203.0.113.9", null),
                      principal -> {}))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_CREDENTIALS));

      assertThat(capture.lines())
          .containsExactly("SECURITY_EVENT type=LOGIN_FAILURE outcome=FAILED");
    }
  }

  @Test
  void 연속_실패로_잠금이_걸리는_순간에만_LOGIN_LOCKOUT을_남긴다() {
    var limiter = mock(RequestRateLimiter.class);
    int max = PasswordAttemptGuard.maxAttempts();
    when(limiter.increment(eq(AuthRateLimits.LOGIN_FAILURE), anyString()))
        .thenReturn(new RequestRateLimiter.Result(max - 1, 0))
        .thenReturn(new RequestRateLimiter.Result(max, 0));
    when(limiter.increment(eq(AuthRateLimits.LOGIN_LOCK), any()))
        .thenReturn(new RequestRateLimiter.Result(1, 0));
    var guard =
        new PasswordAttemptGuard(
            limiter, Clock.fixed(Instant.parse("2026-12-07T00:00:00Z"), ZoneOffset.UTC));

    try (SecurityEventLogCapture capture = new SecurityEventLogCapture()) {
      guard.recordFailureState(EMAIL);
      assertThat(capture.lines()).isEmpty();

      guard.recordFailureState(EMAIL);
      assertThat(capture.lines())
          .containsExactly("SECURITY_EVENT type=LOGIN_LOCKOUT outcome=DETECTED");
    }
  }
}
