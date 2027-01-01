package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.entity.EmailVerificationToken;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.EmailVerificationTokenRepository;
import com.sairo.be.global.security.SignedTicketService;
import com.sairo.be.global.security.access.LaunchAccess;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class EmailVerificationExpiryTest {

  private static final String EMAIL = "agent@example.com";
  private static final String TOKEN = "issued-token";
  private static final Instant ISSUED_AT = Instant.parse("2026-01-01T00:00:00Z");
  private static final Duration BEFORE_EXPIRY =
      EmailVerificationToken.VALIDITY.minus(Duration.ofSeconds(1));

  private final EmailVerificationTokenRepository tokens =
      mock(EmailVerificationTokenRepository.class);
  private final AuthMailComposer mail = mock(AuthMailComposer.class);
  private final Clock clock = mock(Clock.class);
  private final AtomicReference<Instant> now = new AtomicReference<>(ISSUED_AT.plus(BEFORE_EXPIRY));

  @Test
  void 조회가_늦어_그_사이_만료된_인증_링크는_보내지_않는다() {
    requestLinkReadAfter(Duration.ofSeconds(2));

    verify(tokens).findByTokenHash(HmacSupport.sha256Hex(TOKEN));
    verify(mail, never()).sendVerificationLink(anyString(), any(), anyString(), any());
  }

  @Test
  void 조회한_뒤에도_남은_인증_링크는_보낸다() {
    requestLinkReadAfter(Duration.ZERO);

    verify(mail)
        .sendVerificationLink(
            EMAIL,
            EmailVerificationPurpose.SIGNUP,
            TOKEN,
            ISSUED_AT.plus(EmailVerificationToken.VALIDITY));
  }

  private void requestLinkReadAfter(Duration delay) {
    LaunchAccess launch = mock(LaunchAccess.class, RETURNS_DEEP_STUBS);
    when(launch.availability().memberSignup()).thenReturn(true);
    EmailVerificationTokenIssuer issuer = mock(EmailVerificationTokenIssuer.class);
    when(issuer.issue(null, EMAIL, EmailVerificationPurpose.SIGNUP))
        .thenReturn(new IssuedLink(TOKEN, ISSUED_AT.plus(EmailVerificationToken.VALIDITY)));
    SignedTicketService tickets = mock(SignedTicketService.class, RETURNS_DEEP_STUBS);
    when(tickets.issue(any(), anyString(), anyString(), eq(null), any()).token())
        .thenReturn("ticket");
    when(clock.instant()).thenAnswer(call -> now.get());
    when(tokens.findByTokenHash(HmacSupport.sha256Hex(TOKEN)))
        .thenAnswer(
            call -> {
              now.updateAndGet(at -> at.plus(delay));
              return Optional.of(
                  EmailVerificationToken.issue(
                      null,
                      EMAIL,
                      EmailVerificationPurpose.SIGNUP,
                      HmacSupport.sha256Hex(TOKEN),
                      ISSUED_AT));
            });

    var response =
        new EmailVerificationService(
                mock(AppUserRepository.class),
                tokens,
                issuer,
                mail,
                tickets,
                mock(RequestRateLimiter.class),
                clock,
                launch,
                new AuthBackgroundTasks("sync"))
            .sendSignup(EMAIL, "127.0.0.1");

    assertThat(response.accepted()).isTrue();
  }
}
