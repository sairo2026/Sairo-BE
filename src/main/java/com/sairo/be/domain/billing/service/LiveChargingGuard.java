package com.sairo.be.domain.billing.service;

import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class LiveChargingGuard {

  private static final String TEST_KEY_PREFIX = "test_";
  private static final long SKIP_WARN_INTERVAL_MILLIS = Duration.ofHours(1).toMillis();

  private final boolean liveKey;
  private final Set<Long> testOfficeIds;
  private final boolean publicLiveBillingEnabled;
  private final BillingProperties billingProperties;
  private final LiveBillingOpenings openings;
  private final Clock clock;
  private final AtomicLong lastSkipWarnMillis = new AtomicLong(Long.MIN_VALUE);

  public LiveChargingGuard(BillingProperties billingProperties, String tossSecretKey, Clock clock) {
    this(billingProperties, tossSecretKey, "", clock);
  }

  public LiveChargingGuard(
      BillingProperties billingProperties,
      String tossSecretKey,
      String tossLiveSecretKey,
      Clock clock) {
    this(billingProperties, tossSecretKey, tossLiveSecretKey, clock, false, List.of());
  }

  public LiveChargingGuard(
      BillingProperties billingProperties,
      String tossSecretKey,
      String tossLiveSecretKey,
      Clock clock,
      boolean publicLiveBillingEnabled,
      List<Long> testOfficeIds) {
    this(
        billingProperties,
        tossSecretKey,
        tossLiveSecretKey,
        clock,
        publicLiveBillingEnabled,
        testOfficeIds,
        null);
  }

  @Autowired
  public LiveChargingGuard(
      BillingProperties billingProperties,
      @Value("${sairo.toss.secret-key:}") String tossSecretKey,
      @Value("${sairo.toss.live-secret-key:}") String tossLiveSecretKey,
      Clock clock,
      @Value("${sairo.billing.public-live-billing-enabled:false}") boolean publicLiveBillingEnabled,
      @Value("${sairo.billing.live-billing-test-office-ids:}") List<Long> testOfficeIds,
      LiveBillingOpenings openings) {
    this.billingProperties = billingProperties;
    this.openings = openings;
    this.clock = clock;
    this.publicLiveBillingEnabled = publicLiveBillingEnabled;
    this.testOfficeIds = testOfficeIds == null ? Set.of() : Set.copyOf(testOfficeIds);
    String key = tossSecretKey == null ? "" : tossSecretKey.trim();
    String liveConfigured = tossLiveSecretKey == null ? "" : tossLiveSecretKey.trim();
    this.liveKey =
        !liveConfigured.isEmpty() || (!key.isEmpty() && !key.startsWith(TEST_KEY_PREFIX));
  }

  @PostConstruct
  void warnWhenBlocked() {
    if (!canCharge()) {
      log.warn("라이브 결제 키가 설정되어 있으나 청구 시작 스위치가 꺼져 있어 모든 실결제가 차단됩니다.");
    }
    if (canCharge() && !canRunScheduledCharges()) {
      log.warn("라이브 결제 키가 설정되어 있고 전체 개방 전이라 자동 청구 배치는 닫혀 있고 수동 결제만 허용됩니다.");
    }
  }

  public boolean canCharge() {
    return !liveKey || billingProperties.chargingStarted();
  }

  public boolean canRunScheduledCharges() {
    return !liveKey
        || (billingProperties.chargingStarted() && (publicLiveBillingEnabled || anyOfficeOpened()));
  }

  private boolean anyOfficeOpened() {
    return openings != null && openings.anyOpen();
  }

  private boolean officeOpened(Long officeId) {
    return officeId != null && openings != null && openings.isOpen(officeId);
  }

  public boolean isBlockedForScheduledRun(String jobName) {
    if (canRunScheduledCharges()) {
      return false;
    }
    long now = clock.millis();
    long last = lastSkipWarnMillis.get();
    if ((last == Long.MIN_VALUE || now - last >= SKIP_WARN_INTERVAL_MILLIS)
        && lastSkipWarnMillis.compareAndSet(last, now)) {
      log.warn("청구 시작 스위치가 꺼져 있거나 전체 개방 전이라 자동 청구 작업을 건너뜁니다. job={}", jobName);
    }
    return true;
  }

  public boolean officeAllowed(Long officeId) {
    if (isNewInternalTestOffice(officeId)) {
      return openings.internalTestManualPaymentOpen(officeId);
    }
    return ordinaryEnvironmentAllowance(officeId) || officeOpened(officeId);
  }

  public boolean allowedByEnvironment(Long officeId) {
    return isNewInternalTestOffice(officeId)
        ? openings.internalTestPaymentApproved(officeId)
        : ordinaryEnvironmentAllowance(officeId);
  }

  public void requireEligibleInternalTestOpening(Long officeId) {
    if (isNewInternalTestOffice(officeId) && !openings.internalTestPaymentApproved(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private boolean isNewInternalTestOffice(Long officeId) {
    return officeId != null && openings != null && openings.isNewInternalTestOffice(officeId);
  }

  private boolean ordinaryEnvironmentAllowance(Long officeId) {
    if (!liveKey) {
      return true;
    }
    return testOfficeIds.isEmpty()
        ? publicLiveBillingEnabled && officeId != null
        : officeId != null && testOfficeIds.contains(officeId);
  }

  public boolean officeAllowedForScheduledRun(Long officeId) {
    if (isNewInternalTestOffice(officeId)) {
      return false;
    }
    if (!liveKey) {
      return true;
    }
    return publicLiveBillingEnabled
        ? ordinaryEnvironmentAllowance(officeId)
        : officeOpened(officeId);
  }

  public boolean officeAllowedForScheduledFirstCharge(Long officeId) {
    return !isNewInternalTestOffice(officeId)
        && (!liveKey || (publicLiveBillingEnabled && ordinaryEnvironmentAllowance(officeId)));
  }

  public void requireScheduledOfficeAllowed(Long officeId) {
    if (!officeAllowedForScheduledRun(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public void requireScheduledFirstChargeOfficeAllowed(Long officeId) {
    if (!officeAllowedForScheduledFirstCharge(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public void requireOfficeAllowed(Long officeId) {
    if (!officeAllowed(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public void requireScheduledChargeAllowed(Long officeId, boolean firstCharge) {
    if (firstCharge) {
      requireScheduledFirstChargeOfficeAllowed(officeId);
    } else {
      requireScheduledOfficeAllowed(officeId);
    }
  }

  public void requireChargeAllowed(Long officeId) {
    requireChargeAllowed();
    requireOfficeAllowed(officeId);
  }

  public void requireChargeAllowed() {
    if (!canCharge()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }
}
