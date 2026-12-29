package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.repository.AppUserRepository;
import com.sairo.be.domain.auth.repository.UnusedAccountRepository;
import com.sairo.be.domain.legal.service.DeletionQueueService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.SessionTerminator;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Profile("!migrate")
@Service
public class UnusedAccountMergeService {

  private static final String CONSENT_FIELD = "mergeUnusedAccount";

  private final AppUserRepository appUserRepository;
  private final UnusedAccountRepository unusedAccounts;
  private final DeletionQueueService deletionQueueService;
  private final SessionTerminator sessionTerminator;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;
  private final boolean enabled;

  public UnusedAccountMergeService(
      AppUserRepository appUserRepository,
      UnusedAccountRepository unusedAccounts,
      DeletionQueueService deletionQueueService,
      SessionTerminator sessionTerminator,
      AdvisoryLock advisoryLock,
      Clock clock,
      @Value("${sairo.auth.account-merge.enabled:false}") boolean enabled) {
    this.appUserRepository = appUserRepository;
    this.unusedAccounts = unusedAccounts;
    this.deletionQueueService = deletionQueueService;
    this.sessionTerminator = sessionTerminator;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
    this.enabled = enabled;
  }

  public boolean isEnabled() {
    return enabled;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lockAccounts(Long keptUserId, Long otherUserId) {
    SortedSet<Long> accounts = new TreeSet<>();
    accounts.add(keptUserId);
    if (otherUserId != null) {
      accounts.add(otherUserId);
    }
    accounts.forEach(id -> advisoryLock.lockForTransaction("password-reset:" + id));
    accounts.forEach(appUserRepository::findForUpdate);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void close(
      Long keptUserId, Long lockedUserId, Long holderUserId, boolean agreed, ErrorCode conflict) {
    if (!enabled || !holderUserId.equals(lockedUserId)) {
      throw new BusinessException(conflict);
    }
    AppUser other =
        appUserRepository.findById(holderUserId).orElseThrow(() -> new BusinessException(conflict));
    boolean onlyProvenMethod =
        conflict == ErrorCode.KAKAO_ALREADY_LINKED
            ? other.getEmail() == null
            : other.getKakaoProviderKey() == null;
    Instant now = clock.instant();
    if (!other.isActive() || !onlyProvenMethod || !unusedAccounts.isUnused(holderUserId, now)) {
      throw new BusinessException(conflict);
    }
    if (!agreed) {
      throw BusinessException.withFieldErrors(
          conflict,
          List.of(
              new FieldErrorItem(
                  CONSENT_FIELD, FieldErrorCode.REQUIRED, "사용하지 않은 계정을 닫고 합치는 데 동의가 필요합니다.")));
    }
    other.closeUnused(now);
    appUserRepository.flush();
    deletionQueueService.enqueueMemberDeletion(holderUserId);
    sessionTerminator.terminateAll(holderUserId);
    log.info("사용하지 않은 계정을 닫고 로그인수단을 옮김 userId={} closedUserId={}", keptUserId, holderUserId);
  }
}
