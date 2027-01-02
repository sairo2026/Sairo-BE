package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class BillingContextService {

  private final SubscriptionRepository subscriptionRepository;
  private final BillingQueryRepository queryRepository;
  private final Clock clock;
  private final boolean generalFirstPaidEnabled;
  private final boolean launchPaidPromotionEnabled;
  private final Set<Long> launchPaidPromotionTestOfficeIds;
  private final boolean legacyPurchaseEnabled;
  private final LiveBillingOpenings openings;
  private final boolean revokedOfficeSettlementEnabled;
  private final boolean overdueReissueEnabled;

  public BillingContextService(
      SubscriptionRepository subscriptionRepository,
      BillingQueryRepository queryRepository,
      Clock clock,
      boolean generalFirstPaidEnabled,
      boolean launchPaidPromotionEnabled) {
    this(
        subscriptionRepository,
        queryRepository,
        clock,
        generalFirstPaidEnabled,
        launchPaidPromotionEnabled,
        List.of());
  }

  public BillingContextService(
      SubscriptionRepository subscriptionRepository,
      BillingQueryRepository queryRepository,
      Clock clock,
      boolean generalFirstPaidEnabled,
      boolean launchPaidPromotionEnabled,
      List<Long> launchPaidPromotionTestOfficeIds) {
    this(
        subscriptionRepository,
        queryRepository,
        clock,
        generalFirstPaidEnabled,
        launchPaidPromotionEnabled,
        launchPaidPromotionTestOfficeIds,
        true);
  }

  public BillingContextService(
      SubscriptionRepository subscriptionRepository,
      BillingQueryRepository queryRepository,
      Clock clock,
      boolean generalFirstPaidEnabled,
      boolean launchPaidPromotionEnabled,
      List<Long> launchPaidPromotionTestOfficeIds,
      boolean legacyPurchaseEnabled) {
    this(
        subscriptionRepository,
        queryRepository,
        clock,
        generalFirstPaidEnabled,
        launchPaidPromotionEnabled,
        launchPaidPromotionTestOfficeIds,
        legacyPurchaseEnabled,
        null);
  }

  public BillingContextService(
      SubscriptionRepository subscriptionRepository,
      BillingQueryRepository queryRepository,
      Clock clock,
      boolean generalFirstPaidEnabled,
      boolean launchPaidPromotionEnabled,
      List<Long> launchPaidPromotionTestOfficeIds,
      boolean legacyPurchaseEnabled,
      LiveBillingOpenings openings) {
    this(
        subscriptionRepository,
        queryRepository,
        clock,
        generalFirstPaidEnabled,
        launchPaidPromotionEnabled,
        launchPaidPromotionTestOfficeIds,
        legacyPurchaseEnabled,
        openings,
        false,
        false);
  }

  @Autowired
  public BillingContextService(
      SubscriptionRepository subscriptionRepository,
      BillingQueryRepository queryRepository,
      Clock clock,
      @Value("${sairo.billing.flat-rate-general-first-paid-enabled:false}")
          boolean generalFirstPaidEnabled,
      @Value("${sairo.billing.launch-paid-promotion-enabled:false}")
          boolean launchPaidPromotionEnabled,
      @Value("${sairo.billing.launch-paid-promotion-test-office-ids:}")
          List<Long> launchPaidPromotionTestOfficeIds,
      @Value("${sairo.billing.legacy-purchase-enabled:true}") boolean legacyPurchaseEnabled,
      LiveBillingOpenings openings,
      @Value("${sairo.billing.revoked-office-settlement-enabled:false}")
          boolean revokedOfficeSettlementEnabled,
      @Value("${sairo.billing.overdue-reissue-enabled:false}") boolean overdueReissueEnabled) {
    this.openings = openings;
    this.overdueReissueEnabled = overdueReissueEnabled;
    this.revokedOfficeSettlementEnabled = revokedOfficeSettlementEnabled;
    this.subscriptionRepository = subscriptionRepository;
    this.queryRepository = queryRepository;
    this.clock = clock;
    this.generalFirstPaidEnabled = generalFirstPaidEnabled;
    this.launchPaidPromotionEnabled = launchPaidPromotionEnabled;
    this.launchPaidPromotionTestOfficeIds =
        launchPaidPromotionTestOfficeIds == null
            ? Set.of()
            : Set.copyOf(launchPaidPromotionTestOfficeIds);
    this.legacyPurchaseEnabled = legacyPurchaseEnabled;
  }

  public Subscription requireSubscription(Long officeId) {
    return subscriptionRepository
        .findByOfficeId(officeId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public void requireSameSubscription(Long officeId, Long subscriptionId) {
    if (subscriptionId != null && !subscriptionId.equals(requireSubscription(officeId).getId())) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
  }

  /** 확정 가격과 다른 기존 좌석 요금표 구매 경로다. 운영에서는 설정으로 닫고 계약 기반 경로만 연다. */
  public void requireLegacyPurchaseAvailable(Subscription subscription) {
    if (!legacyPurchaseAvailable(subscription)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  boolean overdueReissueEnabled() {
    return overdueReissueEnabled;
  }

  boolean allowsNewLegacyPurchase() {
    return legacyPurchaseEnabled;
  }

  public boolean legacyPurchaseAvailable(Subscription subscription) {
    return legacyAccess(subscription) == LegacyAccess.AVAILABLE;
  }

  enum LegacyAccess {
    AVAILABLE,
    UNAVAILABLE,
    REFUND_CLOSED
  }

  LegacyAccess legacyAccess(Subscription subscription) {
    if (!legacyPurchaseEnabled
        && subscription.getStatus() == SubscriptionStatus.ENDED
        && !BillingPeriods.isInReturnPeriod(subscription.getEndedAt(), now())) {
      return LegacyAccess.UNAVAILABLE;
    }
    boolean eligible =
        legacyPurchaseEnabled
            || subscription.getCurrentPeriodStart() != null
            || (subscription.getTrialStartedAt() != null
                && queryRepository.hasSignedLegacyTrialPurchase(subscription.getId()));
    if (!eligible && subscription.getStatus() != SubscriptionStatus.ENDED) {
      return LegacyAccess.UNAVAILABLE;
    }
    // 전액 환불로 닫힌 출시 계약의 유료 기간은 옛 좌석 요금의 구매 이력이 아니다.
    if (queryRepository.hasLaunchRefundClosure(subscription.getOfficeId(), subscription.getId())) {
      return LegacyAccess.REFUND_CLOSED;
    }
    return eligible
            && !queryRepository.hasLaunchTrialEntitlement(subscription.getId())
            && !queryRepository.hasFlatRateContract(subscription.getOfficeId())
        ? LegacyAccess.AVAILABLE
        : LegacyAccess.UNAVAILABLE;
  }

  public boolean legacyPurchaseAvailable(Long officeId) {
    return subscriptionRepository
        .findByOfficeId(officeId)
        .map(this::legacyPurchaseAvailable)
        .orElse(legacyPurchaseEnabled);
  }

  public void requirePaidRouteAvailable(Subscription subscription) {
    if (queryRepository.hasFlatRateContract(subscription.getOfficeId())) {
      boolean consented = queryRepository.hasFlatRatePaidConsent(subscription.getOfficeId());
      if ((!consented && !restartsAfterReapproval(subscription.getOfficeId()))
          || !queryRepository.flatRateChargeOpen(subscription.getOfficeId())) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      if (subscription.getStatus() == SubscriptionStatus.PRE_PAYMENT
          && queryRepository
              .findFlatRateTerms(subscription.getOfficeId())
              .filter(
                  terms ->
                      ("GENERAL_FIRST_PAID".equals(terms.kind())
                              && !generalFirstPaidOpenFor(subscription.getOfficeId()))
                          || (!launchPaidPromotionOpenFor(subscription.getOfficeId())
                              && LaunchPaidPromotionService.KIND.equals(terms.kind())))
              .isPresent()) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      if (!consented) {
        throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
      }
      return;
    }
    requireLegacyPurchaseAvailable(subscription);
  }

  void requireOfficeNotRevoked(Long officeId) {
    if (revokedOfficeSettlementEnabled && queryRepository.purchaseStoppedByRevocation(officeId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  boolean restartsAfterReapproval(Long officeId) {
    return revokedOfficeSettlementEnabled && queryRepository.restartsAfterReapproval(officeId);
  }

  boolean cardUsable(BillingCustomer customer) {
    return customer.hasBillingKey()
        && !(revokedOfficeSettlementEnabled
            && queryRepository.cardPredatesResumption(customer.getOfficeId()));
  }

  boolean generalFirstPaidOpenFor(Long officeId) {
    return !isInternalTestOffice(officeId)
        && (generalFirstPaidEnabled || generalFirstPaidOfficeOpen(officeId));
  }

  boolean generalFirstPaidOfficeOpen(Long officeId) {
    return officeId != null
        && openings != null
        && !isInternalTestOffice(officeId)
        && openings.isOpen(officeId);
  }

  boolean isInternalTestOffice(Long officeId) {
    return openings != null
        && (openings.isNewInternalTestOffice(officeId)
            || openings.isClassifiedInternalTestOffice(officeId));
  }

  void lockOpeningForTransaction(Long officeId) {
    if (openings != null) {
      openings.lockSharedForTransaction(officeId);
    }
  }

  boolean launchPaidPromotionOpenFor(Long officeId) {
    if (openings != null && openings.isNewInternalTestOffice(officeId)) {
      return openings.internalTestManualPaymentOpen(officeId);
    }
    return launchPaidPromotionEnabled
        || (officeId != null && launchPaidPromotionTestOfficeIds.contains(officeId))
        || (officeId != null && openings != null && openings.isOpen(officeId));
  }

  public int billableMembers(Long officeId) {
    return Math.max(1, queryRepository.countBillableMembers(officeId));
  }

  public SubscriptionPlan displayPlan(Subscription subscription) {
    return displayPlan(subscription, billableMembers(subscription.getOfficeId()));
  }

  public SubscriptionPlan displayPlan(Subscription subscription, int memberCount) {
    return PriceCalculator.displayPlan(
        subscription.getStatus(), subscription.getPlan(), memberCount);
  }

  public Instant now() {
    return clock.instant();
  }

  public Instant referenceTimeFor(Long officeId) {
    return subscriptionRepository
        .findByOfficeId(officeId)
        .map(this::referenceTime)
        .orElseGet(clock::instant);
  }

  public Instant referenceTime(Subscription subscription) {
    Instant now = clock.instant();
    Instant first = subscription.getFirstBillingScheduledAt();
    return first != null && first.isAfter(now) ? first : now;
  }
}
