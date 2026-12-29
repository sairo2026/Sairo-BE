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
import lombok.extern.slf4j.Slf4j;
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

  public UnusedAccountMergeService(
      AppUserRepository appUserRepository,
      UnusedAccountRepository unusedAccounts,
      DeletionQueueService deletionQueueService,
      SessionTerminator sessionTerminator,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.appUserRepository = appUserRepository;
    this.unusedAccounts = unusedAccounts;
    this.deletionQueueService = deletionQueueService;
    this.sessionTerminator = sessionTerminator;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void closeForKakao(Long keptUserId, Long otherUserId, boolean agreed) {
    close(keptUserId, otherUserId, agreed, ErrorCode.KAKAO_ALREADY_LINKED);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void closeForEmail(Long keptUserId, Long otherUserId, boolean agreed) {
    close(keptUserId, otherUserId, agreed, ErrorCode.EMAIL_ALREADY_REGISTERED);
  }

  private void close(Long keptUserId, Long otherUserId, boolean agreed, ErrorCode conflict) {
    advisoryLock.lockForTransaction("password-reset:" + otherUserId);
    advisoryLock.lockForTransaction("membership:user:" + otherUserId);
    AppUser other =
        appUserRepository
            .findForUpdate(otherUserId)
            .orElseThrow(() -> new BusinessException(conflict));
    boolean onlyProvenMethod =
        conflict == ErrorCode.KAKAO_ALREADY_LINKED
            ? other.getEmail() == null
            : other.getKakaoProviderKey() == null;
    if (!other.isActive() || !onlyProvenMethod || !unusedAccounts.isUnused(otherUserId)) {
      throw new BusinessException(conflict);
    }
    if (!agreed) {
      throw BusinessException.withFieldErrors(
          conflict,
          List.of(
              new FieldErrorItem(
                  CONSENT_FIELD, FieldErrorCode.REQUIRED, "사용하지 않은 계정을 닫고 합치는 데 동의가 필요합니다.")));
    }
    Instant now = clock.instant();
    other.closeUnused(now);
    appUserRepository.flush();
    deletionQueueService.enqueueMemberDeletion(otherUserId);
    sessionTerminator.terminateAll(otherUserId);
    log.info("사용하지 않은 계정을 닫고 로그인수단을 옮김 userId={} closedUserId={}", keptUserId, otherUserId);
  }
}
