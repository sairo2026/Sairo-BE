package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AuthMessageExpiryTest {

  private final MailSender sender = mock(MailSender.class);
  private final AuthMailComposer composer = new AuthMailComposer(sender, "https://example.com");

  @Test
  void 인증_메일은_늦게_나가도_실제_만료_시각을_한국_시각으로_알린다() {
    composer.sendVerificationLink(
        "agent@example.com",
        EmailVerificationPurpose.SIGNUP,
        "token",
        Instant.parse("2026-12-31T15:05:59Z"));

    assertThat(body())
        .contains("링크는 1월 1일 00:05까지 한 번만")
        .endsWith("\nhttps://example.com/signup/verify-email?token=token");
  }

  @Test
  void 재설정_메일도_실제_만료_시각을_한국_시각으로_알린다() {
    composer.sendPasswordResetLink(
        "agent@example.com", "token", Instant.parse("2026-12-31T15:05:59Z"));

    assertThat(body())
        .contains("링크는 1월 1일 00:05까지 한 번만")
        .endsWith("\nhttps://example.com/password/reset?token=token");
  }

  private String body() {
    ArgumentCaptor<MailMessage> sent = ArgumentCaptor.forClass(MailMessage.class);
    verify(sender).send(sent.capture());
    return sent.getValue().body();
  }
}
