package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.response.PasswordResetLinkResponse;
import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.entity.PasswordResetToken;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.PasswordResetTokenRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.RequestRateLimiter;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Slf4j
public class PasswordResetService {

  private final AppUserRepository appUserRepository;
  private final PasswordResetTokenRepository tokenRepository;
  private final PasswordResetTokenIssuer tokenIssuer;
  private final AdvisoryLock advisoryLock;
  private final PasswordPolicy passwordPolicy;
  private final PasswordHasher passwordHasher;
  private final SessionTerminator sessionTerminator;
  private final AuthMailComposer mailComposer;
  private final RequestRateLimiter rateLimiter;
  private final PasswordAttemptGuard attemptGuard;
  private final AuthBackgroundTasks backgroundTasks;
  private final Clock clock;

  public PasswordResetService(
      AppUserRepository appUserRepository,
      PasswordResetTokenRepository tokenRepository,
      PasswordResetTokenIssuer tokenIssuer,
      AdvisoryLock advisoryLock,
      PasswordPolicy passwordPolicy,
      PasswordHasher passwordHasher,
      SessionTerminator sessionTerminator,
      AuthMailComposer mailComposer,
      RequestRateLimiter rateLimiter,
      PasswordAttemptGuard attemptGuard,
      AuthBackgroundTasks backgroundTasks,
      Clock clock) {
    this.appUserRepository = appUserRepository;
    this.tokenRepository = tokenRepository;
    this.tokenIssuer = tokenIssuer;
    this.advisoryLock = advisoryLock;
    this.passwordPolicy = passwordPolicy;
    this.passwordHasher = passwordHasher;
    this.sessionTerminator = sessionTerminator;
    this.mailComposer = mailComposer;
    this.rateLimiter = rateLimiter;
    this.attemptGuard = attemptGuard;
    this.backgroundTasks = backgroundTasks;
    this.clock = clock;
  }

  public PasswordResetLinkResponse requestReset(String rawEmail, String clientIp) {
    String email = EmailVerificationService.normalizeEmail(rawEmail);
    try (AuthBackgroundTasks.Slot slot = backgroundTasks.reserve()) {
      rateLimiter.hit(AuthRateLimits.PASSWORD_RESET_IP, clientIp);
      rateLimiter.hit(AuthRateLimits.PASSWORD_RESET_INTERVAL, email);
      rateLimiter.hit(AuthRateLimits.PASSWORD_RESET_HOURLY, email);
      long latestId = tokenRepository.latestId();
      slot.run("password-reset-link", () -> sendResetLink(email, latestId));
      return new PasswordResetLinkResponse(true);
    }
  }

  private void sendResetLink(String email, long latestIdWhenRequested) {
    Optional<IssuedLink> link = tokenIssuer.issueToken(email, latestIdWhenRequested);
    if (link.isEmpty()) {
      return;
    }
    try {
      mailComposer.sendPasswordResetLink(email, link.get().token(), link.get().expiresAt());
    } catch (MailDeliveryException e) {
      log.warn("비밀번호 재설정 메일 발송 실패 permanent={} code={}", e.isPermanent(), e.code());
    }
  }

  @Transactional
  public void reset(String token, String newPassword, String clientIp) {
    rateLimiter.hit(AuthRateLimits.PASSWORD_RESET_IP, clientIp);
    passwordPolicy.validateNewPassword("newPassword", newPassword);
    PasswordResetToken stored =
        tokenRepository
            .findByTokenHash(HmacSupport.sha256Hex(token.strip()))
            .orElseThrow(() -> new BusinessException(ErrorCode.TOKEN_INVALID));
    if (!stored.isUsable()) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    // 이메일 변경 및 토큰 발급과 같은 잠금을 먼저 획득한 뒤 토큰 행을 갱신한다.
    advisoryLock.lockForTransaction("password-reset:" + stored.getUserId());
    Instant now = clock.instant();
    if (stored.isExpiredAt(now)) {
      throw new BusinessException(ErrorCode.TOKEN_EXPIRED);
    }
    if (tokenRepository.consume(stored.getId(), now) != 1) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    AppUser user =
        appUserRepository
            .findById(stored.getUserId())
            .filter(AppUser::isActive)
            .orElseThrow(() -> new BusinessException(ErrorCode.TOKEN_INVALID));
    if (!user.hasEmailLogin()
        || (user.getEmailVerifiedAt() != null
            && user.getEmailVerifiedAt().isAfter(stored.getIssuedAt()))) {
      throw new BusinessException(ErrorCode.TOKEN_INVALID);
    }
    user.changePassword(passwordHasher.hash(newPassword));
    sessionTerminator.terminateAll(user.getId());
    attemptGuard.reset(user.getEmail());
  }
}
