package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.entity.AuthMethod;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.global.support.SecurityEventLog;
import com.sairo.be.global.web.ClientRequestInfo;
import java.util.Optional;
import java.util.function.Consumer;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class EmailLoginService {

  private final AppUserRepository appUserRepository;
  private final PasswordHasher passwordHasher;
  private final RequestRateLimiter rateLimiter;
  private final LoginHistoryService loginHistoryService;
  private final MemberPrincipalFactory principalFactory;
  private final PasswordAttemptGuard attemptGuard;
  private final AdvisoryLock advisoryLock;

  public EmailLoginService(
      AppUserRepository appUserRepository,
      PasswordHasher passwordHasher,
      RequestRateLimiter rateLimiter,
      LoginHistoryService loginHistoryService,
      MemberPrincipalFactory principalFactory,
      PasswordAttemptGuard attemptGuard,
      AdvisoryLock advisoryLock) {
    this.appUserRepository = appUserRepository;
    this.passwordHasher = passwordHasher;
    this.rateLimiter = rateLimiter;
    this.loginHistoryService = loginHistoryService;
    this.principalFactory = principalFactory;
    this.attemptGuard = attemptGuard;
    this.advisoryLock = advisoryLock;
  }

  @Transactional(noRollbackFor = BusinessException.class)
  public StaffPrincipal login(
      String rawEmail,
      String password,
      ClientRequestInfo client,
      Consumer<StaffPrincipal> issueSession) {
    String email = EmailVerificationService.normalizeEmail(rawEmail);
    rateLimiter.hit(AuthRateLimits.LOGIN_IP, client.ipAddress());
    attemptGuard.assertNotLocked(email);

    Optional<Long> id = appUserRepository.findIdByEmail(email);
    Optional<AppUser> found = Optional.empty();
    if (id.isPresent()) {
      advisoryLock.lockForTransaction("password-reset:" + id.get());
      attemptGuard.assertNotLocked(email);
      found =
          appUserRepository
              .findById(id.get())
              .filter(
                  user -> user.isActive() && user.hasEmailLogin() && email.equals(user.getEmail()));
    }
    if (found.isEmpty()) {
      passwordHasher.spendComparisonTime(password);
      throw invalidCredentials(recordFailure(email, null));
    }
    AppUser user = found.get();
    if (!passwordHasher.matches(password, user.getPasswordHash())) {
      throw invalidCredentials(recordFailure(email, user));
    }
    attemptGuard.reset(email);
    user.recordLoginSuccess();
    loginHistoryService.record(user.getId(), AuthMethod.EMAIL, client);
    StaffPrincipal principal = principalFactory.create(user);
    appUserRepository.flush();
    issueSession.accept(principal);
    return principal;
  }

  private PasswordAttemptGuard.FailureState recordFailure(String email, AppUser user) {
    PasswordAttemptGuard.FailureState state = attemptGuard.recordFailureState(email);
    SecurityEventLog.of(SecurityEventLog.Type.LOGIN_FAILURE).log();
    if (user != null) {
      user.recordLoginFailure(user.getFailedLoginCount() + 1, state.lockedUntil());
    }
    return state;
  }

  private static BusinessException invalidCredentials(PasswordAttemptGuard.FailureState state) {
    return BusinessException.invalidCredentials(
        state.failedCount(),
        state.remainingAttempts(),
        PasswordAttemptGuard.maxAttempts(),
        PasswordAttemptGuard.lockMinutes());
  }
}
