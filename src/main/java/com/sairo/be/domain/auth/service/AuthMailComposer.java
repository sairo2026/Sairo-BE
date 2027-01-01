package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.entity.PasswordResetToken;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.support.TimeRules;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class AuthMailComposer {

  private static final Logger log = LoggerFactory.getLogger(AuthMailComposer.class);
  private static final DateTimeFormatter EXPIRY = DateTimeFormatter.ofPattern("M월 d일 HH:mm");

  private final MailSender mailSender;
  private final String frontendBaseUrl;

  public AuthMailComposer(
      MailSender mailSender,
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl) {
    this.mailSender = mailSender;
    this.frontendBaseUrl = frontendBaseUrl;
  }

  public void sendVerificationLink(
      String email, EmailVerificationPurpose purpose, String token, Instant expiresAt) {
    String path =
        switch (purpose) {
          case SIGNUP -> "/signup/verify-email";
          case LINK -> "/settings/login-methods/verify-email";
          case CHANGE -> "/settings/contact/verify-email";
        };
    String link = frontendBaseUrl + path + "?token=" + token;
    mailSender.send(
        new MailMessage(
            email,
            "[사이로] 이메일 인증 링크",
            "아래 링크로 이메일 인증을 완료해 주세요. 링크는 "
                + EXPIRY.format(TimeRules.toDisplay(expiresAt))
                + "까지 한 번만 사용할 수 있습니다.\n"
                + link,
            null,
            null,
            "AUTH_EMAIL_" + purpose.name(),
            null));
  }

  public void sendPasswordResetLink(String email, String token) {
    String link = frontendBaseUrl + "/password/reset?token=" + token;
    mailSender.send(
        new MailMessage(
            email,
            "[사이로] 비밀번호 재설정 링크",
            "아래 링크로 비밀번호를 다시 설정해 주세요. 링크는 "
                + PasswordResetToken.VALIDITY.toMinutes()
                + "분 동안 한 번만 사용할 수 있습니다.\n"
                + link,
            null,
            null,
            "AUTH_PASSWORD_RESET",
            null));
  }

  public void sendNotice(String email, String subject, String body, String eventCode) {
    try {
      mailSender.send(new MailMessage(email, subject, body).withEventCode(eventCode));
    } catch (RuntimeException e) {
      log.warn("안내 메일 발송 실패 reason={}", e.getClass().getSimpleName());
    }
  }
}
