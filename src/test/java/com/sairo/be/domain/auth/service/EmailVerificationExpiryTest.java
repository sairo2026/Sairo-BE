package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.EmailVerificationTokenRepository;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class EmailVerificationExpiryTest {

  private static final String EMAIL = "agent@example.com";
  private static final Instant EXPIRES_AT = Instant.parse("2026-01-01T00:30:00Z");

  @Test
  void 인증_메일에는_발급할_때_저장한_만료_시각을_넘긴다() {
    AuthMailComposer mail = mock(AuthMailComposer.class);
    LaunchAccess launch = mock(LaunchAccess.class, RETURNS_DEEP_STUBS);
    when(launch.availability().memberSignup()).thenReturn(true);
    EmailVerificationTokenIssuer issuer = mock(EmailVerificationTokenIssuer.class);
    when(issuer.issue(null, EMAIL, EmailVerificationPurpose.SIGNUP))
        .thenReturn(new IssuedLink("issued-token", EXPIRES_AT));
    SignedTicketService tickets = mock(SignedTicketService.class, RETURNS_DEEP_STUBS);
    when(tickets.issue(any(), anyString(), anyString(), eq(null), any()).token())
        .thenReturn("ticket");

    var response =
        new EmailVerificationService(
                mock(AppUserRepository.class),
                mock(EmailVerificationTokenRepository.class),
                issuer,
                mail,
                tickets,
                mock(RequestRateLimiter.class),
                Clock.systemUTC(),
                launch,
                new AuthBackgroundTasks("sync"))
            .sendSignup(EMAIL, "127.0.0.1");

    assertThat(response.accepted()).isTrue();
    verify(mail)
        .sendVerificationLink(EMAIL, EmailVerificationPurpose.SIGNUP, "issued-token", EXPIRES_AT);
  }
}
