package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AccountStatus;
import com.sairo.be.domain.auth.entity.EmailVerificationPurpose;
import com.sairo.be.domain.auth.entity.EmailVerificationToken;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.EmailVerificationTokenRepository;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class EmailVerificationTokenIssuer {

  private final AppUserRepository appUserRepository;
  private final EmailVerificationTokenRepository tokenRepository;
  private final AdvisoryLock advisoryLock;
  private final TokenGenerator tokenGenerator;
  private final Clock clock;

  public EmailVerificationTokenIssuer(
      AppUserRepository appUserRepository,
      EmailVerificationTokenRepository tokenRepository,
      AdvisoryLock advisoryLock,
      TokenGenerator tokenGenerator,
      Clock clock) {
    this.appUserRepository = appUserRepository;
    this.tokenRepository = tokenRepository;
    this.advisoryLock = advisoryLock;
    this.tokenGenerator = tokenGenerator;
    this.clock = clock;
  }

  @Transactional(timeout = AuthBackgroundTasks.DATABASE_LIMIT_SECONDS)
  public IssuedLink issue(Long userId, String email, EmailVerificationPurpose purpose) {
    advisoryLock.lockForTransaction("email-verification:" + email);
    return replace(userId, email, purpose);
  }

  @Transactional(timeout = AuthBackgroundTasks.DATABASE_LIMIT_SECONDS)
  public Optional<IssuedLink> issueRecovery(String email) {
    if (!appUserRepository.existsByEmailAndEmailVerifiedAtIsNotNullAndAccountStatus(
        email, AccountStatus.ACTIVE)) {
      return Optional.empty();
    }
    advisoryLock.lockForTransaction("email-verification:" + email);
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
