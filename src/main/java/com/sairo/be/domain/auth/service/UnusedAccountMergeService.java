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
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
  public AppUser requireClosable(Long lockedUserId, Long holderUserId, ErrorCode conflict) {
    if (!enabled || !holderUserId.equals(lockedUserId)) {
      throw new BusinessException(conflict);
    }
    AppUser other =
        appUserRepository.findById(holderUserId).orElseThrow(() -> new BusinessException(conflict));
    boolean onlyProvenMethod =
        conflict == ErrorCode.KAKAO_ALREADY_LINKED
            ? other.getEmail() == null
            : other.getKakaoProviderKey() == null;
    if (!other.isActive()
        || !onlyProvenMethod
        || !unusedAccounts.isUnused(holderUserId, clock.instant())) {
      throw new BusinessException(conflict);
    }
    return other;
  }

  public BusinessException consentRequired(
      AppUser other, ErrorCode conflict, Map<String, Object> ticket) {
    Map<String, Object> details = new LinkedHashMap<>(ticket);
    Map<String, Object> account = new LinkedHashMap<>();
    if (!AppUser.PENDING_NAME.equals(other.getName())) {
      account.put("maskedName", maskName(other.getName()));
    }
    account.put("joinedOn", TimeRules.displayDate(other.getCreatedAt()));
    details.put("mergeAccount", account);
    return BusinessException.withFieldErrors(
        conflict,
        List.of(
            new FieldErrorItem(
                CONSENT_FIELD, FieldErrorCode.REQUIRED, "사용하지 않은 계정을 닫고 합치는 데 동의가 필요합니다.")),
        details);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void close(Long keptUserId, AppUser other) {
    other.closeUnused(clock.instant());
    appUserRepository.flush();
    deletionQueueService.enqueueMemberDeletion(other.getId());
    sessionTerminator.terminateAll(other.getId());
    log.info("사용하지 않은 계정을 닫고 로그인수단을 옮김 userId={} closedUserId={}", keptUserId, other.getId());
  }

  static String maskName(String name) {
    int[] letters = name == null ? new int[0] : name.strip().codePoints().toArray();
    if (letters.length < 2) {
      return "*";
    }
    String first = Character.toString(letters[0]);
    return letters.length == 2
        ? first + "*"
        : first + "*".repeat(letters.length - 2) + Character.toString(letters[letters.length - 1]);
  }
}
