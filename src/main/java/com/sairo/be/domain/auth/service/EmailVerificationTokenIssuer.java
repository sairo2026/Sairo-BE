package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.entity.EmailVerificationToken;
import com.sairo.be.domain.auth.repository.EmailVerificationTokenRepository;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Profile("!migrate")
@Component
public class EmailVerificationTokenIssuer {

  private static final int LIMIT_SECONDS = 20;

  private final EmailVerificationTokenRepository tokenRepository;
  private final AdvisoryLock advisoryLock;
  private final TokenGenerator tokenGenerator;
  private final Clock clock;

  public EmailVerificationTokenIssuer(
      EmailVerificationTokenRepository tokenRepository,
      AdvisoryLock advisoryLock,
      TokenGenerator tokenGenerator,
      Clock clock) {
    this.tokenRepository = tokenRepository;
    this.advisoryLock = advisoryLock;
    this.tokenGenerator = tokenGenerator;
    this.clock = clock;
  }

  @Transactional(timeout = LIMIT_SECONDS)
  public IssuedLink issue(Long userId, String email, EmailVerificationPurpose purpose) {
    advisoryLock.lockForTransaction("email-verification:" + email);
    return replace(userId, email, purpose);
  }

  @Transactional(timeout = LIMIT_SECONDS)
  public Optional<IssuedLink> issueRecovery(String email, long latestIdWhenRequested) {
    advisoryLock.lockForTransaction("email-verification:" + email);
    if (tokenRepository.existsByEmailAndIdGreaterThan(email, latestIdWhenRequested)) {
      log.info("AUTH_BACKGROUND_STALE task=signup-email-recovery");
      return Optional.empty();
    }
    return Optional.of(replace(null, email, EmailVerificationPurpose.SIGNUP));
  }

  private IssuedLink replace(Long userId, String email, EmailVerificationPurpose purpose) {
    Instant now = clock.instant();
    tokenRepository.supersedeActive(email, now);
    String token = tokenGenerator.randomToken();
    EmailVerificationToken stored =
        tokenRepository.saveAndFlush(
            EmailVerificationToken.issue(
                userId, email, purpose, HmacSupport.sha256Hex(token), now));
    return new IssuedLink(token, stored.getExpiresAt());
  }
}
