package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.auth.entity.PasswordResetToken;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.BlockedResetMailRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PasswordResetServiceTest {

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
