package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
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

  public BillingContextService(
      SubscriptionRepository subscriptionRepository,
      BillingQueryRepository queryRepository,
      Clock clock,
      @Value("${sairo.billing.flat-rate-general-first-paid-enabled:false}")
          boolean generalFirstPaidEnabled,
      @Value("${sairo.billing.launch-paid-promotion-enabled:false}")
          boolean launchPaidPromotionEnabled) {
    this.subscriptionRepository = subscriptionRepository;
    this.queryRepository = queryRepository;
    this.clock = clock;
    this.generalFirstPaidEnabled = generalFirstPaidEnabled;
    this.launchPaidPromotionEnabled = launchPaidPromotionEnabled;
  }

  public Subscription requireSubscription(Long officeId) {
    return subscriptionRepository
        .findByOfficeId(officeId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public void requireLegacyPurchaseAvailable(Subscription subscription) {
    if (queryRepository.hasLaunchTrialEntitlement(subscription.getId())
        || queryRepository.hasFlatRateContract(subscription.getOfficeId())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public void requirePaidRouteAvailable(Subscription subscription) {
    if (queryRepository.hasFlatRateContract(subscription.getOfficeId())) {
      if (!queryRepository.hasFlatRatePaidConsent(subscription.getOfficeId())
          || !queryRepository.flatRateChargeOpen(subscription.getOfficeId())) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      if (subscription.getStatus() == SubscriptionStatus.PRE_PAYMENT
          && queryRepository
              .findFlatRateTerms(subscription.getOfficeId())
              .filter(
                  terms ->
                      (!generalFirstPaidEnabled && "GENERAL_FIRST_PAID".equals(terms.kind()))
                          || (!launchPaidPromotionEnabled
                              && LaunchPaidPromotionService.KIND.equals(terms.kind())))
              .isPresent()) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      return;
    }
    requireLegacyPurchaseAvailable(subscription);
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
