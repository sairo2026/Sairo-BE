package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPurchaseConsent;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ConsentChecker {

  private final SubscriptionPurchaseConsentRepository consentRepository;
  private final TermsAgreementRepository termsAgreementRepository;
  private final TermsCatalogService termsCatalogService;
  private final BillingQueryRepository queryRepository;
  private final Clock clock;

  public ConsentChecker(
      SubscriptionPurchaseConsentRepository consentRepository,
      TermsAgreementRepository termsAgreementRepository,
      TermsCatalogService termsCatalogService,
      BillingQueryRepository queryRepository,
      Clock clock) {
    this.consentRepository = consentRepository;
    this.termsAgreementRepository = termsAgreementRepository;
    this.termsCatalogService = termsCatalogService;
    this.queryRepository = queryRepository;
    this.clock = clock;
  }

  public Optional<SubscriptionPurchaseConsent> latest(Long subscriptionId) {
    return consentRepository.findFirstBySubscriptionIdOrderByIdDesc(subscriptionId);
  }

  public Optional<SubscriptionPurchaseConsent> findValid(Long subscriptionId, long amount) {
    return latest(subscriptionId)
        .filter(SubscriptionPurchaseConsent::isAgreed)
        .filter(consent -> amount <= consent.getAmountLimit())
        .filter(consent -> !queryRepository.isConsentOfWithdrawnContract(consent.getId()))
        .filter(this::matchesCurrentTerms);
  }

  public Optional<ErrorCode> chargeRefusal(Subscription subscription, BillingInvoice invoice) {
    if (!"SUBSCRIPTION".equals(invoice.getInvoiceKind())) {
      return Optional.empty();
    }
    Long officeId = invoice.getOfficeId();
    if (findValid(subscription.getId(), invoice.getAmount()).isEmpty()
        || (queryRepository.hasFlatRateContract(officeId)
            && !queryRepository.latestConsentIsFlatRatePaid(subscription.getId()))) {
      return Optional.of(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    Long consentId = invoice.getPurchaseConsentId();
    Instant periodStart = invoice.getBillingPeriodStart();
    if (queryRepository.launchRenewalInvoiceProofMissing(
            officeId, periodStart, consentId, invoice.getCreatedAt())
        || (queryRepository.launchRenewalUnsettled(officeId, periodStart)
            && !matchesCurrentTerms(consentId))
        || changesAgreedBillingDay(subscription, consentId, periodStart)) {
      return Optional.of(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    return Optional.empty();
  }

  boolean matchesCurrentTerms(Long purchaseConsentId) {
    return consentRepository
        .findById(purchaseConsentId)
        .filter(this::matchesCurrentTerms)
        .isPresent();
  }

  boolean changesAgreedBillingDay(
      Subscription subscription, Long purchaseConsentId, Instant periodStart) {
    if (!startsNewCycle(subscription, periodStart) || purchaseConsentId == null) {
      return false;
    }
    return queryRepository.consentNamesAnotherBillingDay(purchaseConsentId, periodStart)
        || (subscription.getStatus() == SubscriptionStatus.ENDED
            && !TimeRules.displayDate(periodStart).equals(TimeRules.displayDate(clock.instant()))
            && queryRepository.agreedBillingDay(purchaseConsentId).isPresent());
  }

  boolean replacedOnTheAgreedBillingDay(
      Subscription subscription, BillingInvoice invoice, Instant now) {
    return "SUBSCRIPTION".equals(invoice.getInvoiceKind())
        && changesAgreedBillingDay(
            subscription, invoice.getPurchaseConsentId(), invoice.getBillingPeriodStart())
        && latest(subscription.getId())
            .filter(consent -> !changesAgreedBillingDay(subscription, consent.getId(), now))
            .isPresent();
  }

  Optional<Instant> restartDayEndsAt(Subscription subscription, BillingInvoice invoice) {
    return subscription.getStatus() == SubscriptionStatus.ENDED
            && "SUBSCRIPTION".equals(invoice.getInvoiceKind())
            && invoice.getPurchaseConsentId() != null
            && queryRepository.agreedBillingDay(invoice.getPurchaseConsentId()).isPresent()
        ? Optional.of(
            TimeRules.endOfDisplayDayExclusive(
                TimeRules.displayDate(invoice.getBillingPeriodStart())))
        : Optional.empty();
  }

  Instant periodEnd(
      Subscription subscription, Long purchaseConsentId, Instant periodStart, Instant periodEnd) {
    return startsNewCycle(subscription, periodStart) && purchaseConsentId != null
        ? queryRepository
            .agreedBillingDay(purchaseConsentId)
            .map(day -> BillingPeriods.boundaryOnDay(periodStart, day))
            .orElse(periodEnd)
        : periodEnd;
  }

  static boolean startsNewCycle(Subscription subscription, Instant periodStart) {
    return switch (subscription.getStatus()) {
      case ENDED -> true;
      case PAST_DUE_GRACE, PAST_DUE_RESTRICTED ->
          periodStart.isAfter(subscription.getCurrentPeriodEnd());
      default -> false;
    };
  }

  Optional<Instant> nextReconsentRequiredAt(BillingInvoice invoice) {
    return "SUBSCRIPTION".equals(invoice.getInvoiceKind())
        ? termsCatalogService.nextReconsentRequiredAt(PurchaseConsentService.PURCHASE_TERMS_CODE)
        : Optional.empty();
  }

  /**
   * 동의한 약관 버전이 지금 시행 버전과 같거나, 그 뒤 시행된 버전이 모두 재동의를 요구하지 않으면 기존 동의를 그대로 쓴다. 재동의가 필요한 버전이 끼어 있으면 새로
   * 동의해야 한다.
   */
  private boolean matchesCurrentTerms(SubscriptionPurchaseConsent consent) {
    return termsAgreementRepository
        .findById(consent.getTermsAgreementId())
        .map(
            agreement ->
                termsCatalogService.isAgreementCurrent(
                    PurchaseConsentService.PURCHASE_TERMS_CODE, agreement.getTermsVersion()))
        .orElse(false);
  }

  public Optional<String> consentVersion(SubscriptionPurchaseConsent consent) {
    return termsAgreementRepository
        .findById(consent.getTermsAgreementId())
        .map(agreement -> agreement.getTermsVersion());
  }
}
