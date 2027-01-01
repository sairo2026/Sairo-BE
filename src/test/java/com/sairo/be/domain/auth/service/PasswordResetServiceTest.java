package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.PasswordResetToken;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.BlockedResetMailRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;

@ExtendWith(OutputCaptureExtension.class)
class PasswordResetServiceTest {

  @Test
  void 끄기_직전까지_세지_못한_막힌_메일은_건수만_경고로_남긴다(CapturedOutput output) {
    var issuer = mock(PasswordResetTokenIssuer.class);
    when(issuer.issueToken("member@example.test")).thenReturn(Optional.of("test-link"));
    var mail = mock(AuthMailComposer.class);
    doThrow(new MailDeliveryException(true, false, true, MailDeliveryException.SUPPRESSED))
        .when(mail)
        .sendPasswordResetLink(any(), any());
    var counts = mock(BlockedResetMailRepository.class);
    doThrow(new QueryTimeoutException("시간 초과")).when(counts).count(any(), any());
    var service =
        new PasswordResetService(
            mock(AppUserRepository.class),
            mock(PasswordResetTokenRepository.class),
            issuer,
            mock(AdvisoryLock.class),
            mock(PasswordPolicy.class),
            mock(PasswordHasher.class),
            mock(SessionTerminator.class),
            mail,
            mock(RequestRateLimiter.class),
            mock(PasswordAttemptGuard.class),
            counts,
            Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC));
    service.requestReset("member@example.test", "127.0.0.1");

    service.recordBlockedMailsBeforeStopping();

    assertThat(output).contains("막힌 비밀번호 재설정 메일 1건을 세지 못했습니다.");
    assertThat(output).doesNotContain("member@example.test", "test-link");
  }

  @Test
  void 사용자_잠금을_잡기_전에는_토큰_행을_갱신하지_않는다() {
    Instant now = Instant.parse("2026-12-03T00:00:00Z");
    var tokens = mock(PasswordResetTokenRepository.class);
    var lock = mock(AdvisoryLock.class);
    var stored = mock(PasswordResetToken.class);
    when(stored.isUsable()).thenReturn(true);
    when(stored.getUserId()).thenReturn(42L);
    when(stored.getId()).thenReturn(10L);
    when(tokens.findByTokenHash(HmacSupport.sha256Hex("test-link")))
        .thenReturn(Optional.of(stored));
    var service =
        new PasswordResetService(
            mock(AppUserRepository.class),
            tokens,
            mock(PasswordResetTokenIssuer.class),
            lock,
            mock(PasswordPolicy.class),
            mock(PasswordHasher.class),
            mock(SessionTerminator.class),
            mock(AuthMailComposer.class),
            mock(RequestRateLimiter.class),
            mock(PasswordAttemptGuard.class),
            mock(BlockedResetMailRepository.class),
            Clock.fixed(now, ZoneOffset.UTC));

    assertThatThrownBy(() -> service.reset("test-link", "TestPass#123", "127.0.0.1"))
        .isInstanceOf(BusinessException.class);
    var order = inOrder(lock, tokens);
    order.verify(lock).lockForTransaction("password-reset:42");
    order.verify(tokens).consume(10L, now);
  }
}
