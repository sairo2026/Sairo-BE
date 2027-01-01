package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.PlatformTransactionManager;

@ExtendWith(OutputCaptureExtension.class)
class PasswordResetServiceTest {

  private static final IssuedLink LINK =
      new IssuedLink("test-link", Instant.parse("2026-12-03T00:30:00Z"));

  @Test
  void 끄기_직전까지_세지_못한_막힌_메일은_건수만_경고로_남긴다(CapturedOutput output) {
    var issuer = mock(PasswordResetTokenIssuer.class);
    when(issuer.issueToken("member@example.test")).thenReturn(Optional.of(LINK));
    var mail = mock(AuthMailComposer.class);
    doThrow(new MailDeliveryException(true, false, true, MailDeliveryException.SUPPRESSED))
        .when(mail)
        .sendPasswordResetLink(any(), any(), any());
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
            new AuthBackgroundTasks("sync"),
            mock(PlatformTransactionManager.class),
            Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC));
    service.requestReset("member@example.test", "127.0.0.1");

    service.recordBlockedMailsBeforeStopping();

    assertThat(output).contains("막힌 비밀번호 재설정 메일 1건을 세지 못했습니다.");
    assertThat(output).doesNotContain("member@example.test", "test-link");
  }

  @Test
  void 막힌_메일_기록은_요청을_기다리게_하지_않고_5초_안에_끝낸다() throws Exception {
    var counts = mock(BlockedResetMailRepository.class);
    var release = new CountDownLatch(1);
    var counting = new CountDownLatch(1);
    doAnswer(
            call -> {
              counting.countDown();
              return release.await(30, TimeUnit.SECONDS);
            })
        .when(counts)
        .count(any(), any());
    var transactions = mock(PlatformTransactionManager.class);
    var tasks = new AuthBackgroundTasks("async");
    var requests = Executors.newSingleThreadExecutor();
    try {
      var service = blockedMailService(counts, tasks, transactions, () -> {});

      requests
          .submit(() -> service.requestReset("member@example.test", "127.0.0.1"))
          .get(10, TimeUnit.SECONDS);

      assertThat(counting.await(10, TimeUnit.SECONDS)).isTrue();
      verify(transactions)
          .getTransaction(
              argThat(
                  transaction ->
                      transaction.getTimeout() == AuthBackgroundTasks.DATABASE_LIMIT_SECONDS));
    } finally {
      release.countDown();
      requests.shutdownNow();
      tasks.stop();
    }
  }

  @Test
  void 제한시간에_끊긴_발송은_기록을_미루고_서버를_끌_때_남긴다() {
    var counts = mock(BlockedResetMailRepository.class);
    var service =
        blockedMailService(
            counts,
            new AuthBackgroundTasks("sync"),
            mock(PlatformTransactionManager.class),
            () -> Thread.currentThread().interrupt());
    try {
      service.requestReset("member@example.test", "127.0.0.1");
    } finally {
      assertThat(Thread.interrupted()).isTrue();
    }
    verifyNoInteractions(counts);

    service.recordBlockedMailsBeforeStopping();

    verify(counts).count(HmacSupport.sha256Hex("test-link"), Instant.parse("2026-12-03T00:00:00Z"));
  }

  private static PasswordResetService blockedMailService(
      BlockedResetMailRepository counts,
      AuthBackgroundTasks tasks,
      PlatformTransactionManager transactions,
      Runnable beforeFailure) {
    var issuer = mock(PasswordResetTokenIssuer.class);
    when(issuer.issueToken("member@example.test")).thenReturn(Optional.of(LINK));
    var mail = mock(AuthMailComposer.class);
    doAnswer(
            call -> {
              beforeFailure.run();
              throw new MailDeliveryException(true, false, true, MailDeliveryException.SUPPRESSED);
            })
        .when(mail)
        .sendPasswordResetLink(any(), any(), any());
    return new PasswordResetService(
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
        tasks,
        transactions,
        Clock.fixed(Instant.parse("2026-12-03T00:00:00Z"), ZoneOffset.UTC));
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
            new AuthBackgroundTasks("sync"),
            mock(PlatformTransactionManager.class),
            Clock.fixed(now, ZoneOffset.UTC));

    assertThatThrownBy(() -> service.reset("test-link", "TestPass#123", "127.0.0.1"))
        .isInstanceOf(BusinessException.class);
    var order = inOrder(lock, tokens);
    order.verify(lock).lockForTransaction("password-reset:42");
    order.verify(tokens).consume(10L, now);
  }
}
