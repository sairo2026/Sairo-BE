package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.BillingInvoice.IssueCommand;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPurchaseConsent;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchPaidPromotionTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchRenewalNotice;
import com.sairo.be.domain.billing.repository.PromotionRepository;
import com.sairo.be.domain.billing.service.PriceScheduleSelector.PriceSelection;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class InvoiceIssuer {

  private final PriceScheduleSelector priceSelector;
  private final BillingContextService context;
  private final VatCalculator vatCalculator;
  private final ConsentChecker consentChecker;
  private final BillingInvoiceRepository invoiceRepository;
  private final BillingQueryRepository queryRepository;
  private final PromotionRepository promotionRepository;

  public InvoiceIssuer(
      PriceScheduleSelector priceSelector,
      BillingContextService context,
      VatCalculator vatCalculator,
      ConsentChecker consentChecker,
      BillingInvoiceRepository invoiceRepository,
      BillingQueryRepository queryRepository,
      PromotionRepository promotionRepository) {
    this.priceSelector = priceSelector;
    this.context = context;
    this.vatCalculator = vatCalculator;
    this.consentChecker = consentChecker;
    this.invoiceRepository = invoiceRepository;
    this.queryRepository = queryRepository;
    this.promotionRepository = promotionRepository;
  }

  public boolean flatRateConsentMissing(Subscription subscription) {
    return queryRepository.hasFlatRateContract(subscription.getOfficeId())
        && !queryRepository.latestConsentIsFlatRatePaid(subscription.getId());
  }

  public boolean awaitsLaunchPaidPromotionFirstPayment(Long officeId) {
    return queryRepository.awaitsLaunchPaidPromotionFirstPayment(officeId);
  }

  /** 출시 유료 프로모션 신청 기간 안에서 아직 신청할 수 있는 사무소인지 본다. */
  public boolean launchPaidPromotionApplicable(Long officeId, Instant now) {
    return queryRepository.launchPaidPromotionApplicable(officeId, now);
  }

  public boolean launchRenewalConsentMissing(Long officeId, Instant periodStart) {
    return queryRepository.launchRenewalConsentMissing(officeId, periodStart);
  }

  public List<LaunchRenewalNotice> launchRenewalNotices(Instant now, Instant until) {
    return queryRepository.launchRenewalNotices(now, until);
  }

  public boolean launchRenewalInvoiceProofMissing(BillingInvoice invoice) {
    return queryRepository.launchRenewalInvoiceProofMissing(
        invoice.getOfficeId(), invoice.getBillingPeriodStart(), invoice.getPurchaseConsentId());
  }

  boolean subscriptionChargeRouteExists(Subscription subscription) {
    return queryRepository.hasFlatRateContract(subscription.getOfficeId())
        || context.legacyPurchaseAvailable(subscription);
  }

  public Optional<BillingInvoice> issue(
      Subscription subscription, Instant periodStart, Instant periodEnd, Instant dueAt) {
    if (queryRepository.hasFlatRateContract(subscription.getOfficeId())) {
      return issueFlatRate(subscription, periodStart, periodEnd, dueAt);
    }
    if (!context.legacyPurchaseAvailable(subscription)
        || promotionRepository.requiresReconciliation(subscription.getId())) {
      return Optional.empty();
    }
    Long officeId = subscription.getOfficeId();
    PriceSelection selection = priceSelector.select(officeId, periodStart);
    int memberCount = context.billableMembers(officeId);
    long amount = PriceCalculator.monthlyAmount(selection.table(), memberCount);
    // 0원 혜택은 별도 내부 거래로 처리해야 한다. 미청구 청구서를 만들고 PG에 보내지 않는다.
    BillingChargeService.requireSupportedPgAmount(amount);
    Optional<SubscriptionPurchaseConsent> consent =
        consentChecker.findValid(subscription.getId(), amount);
    if (consent.isEmpty()) {
      return Optional.empty();
    }
    if (promotionRepository
        .conversionBoundary(subscription.getId())
        .filter(boundary -> !consent.get().getRecordedAt().isAfter(boundary))
        .isPresent()) {
      return Optional.empty();
    }
    long vat = vatCalculator.vatAmount(amount);
    BillingInvoice invoice =
        BillingInvoice.issue(
            new IssueCommand(
                officeId,
                subscription.getId(),
                periodStart,
                periodEnd,
                amount,
                memberCount,
                selection.version(),
                consentChecker.consentVersion(consent.get()).orElse(null),
                consent.get().getAmountLimit(),
                consent.get().getRecordedAt(),
                consent.get().getId(),
                dueAt,
                amount - vat,
                vat,
                vatCalculator.rateBp(),
                queryRepository.findPublishedSupplierVersion().orElse(null)));
    return Optional.of(invoiceRepository.saveAndFlush(invoice));
  }

  static String flatRatePriceVersion(
      FlatRateTerms terms, Optional<LaunchPaidPromotionTerms> firstPaymentPromotion) {
    String version = "FLAT-" + terms.planCode() + "-" + terms.priceRevision();
    return firstPaymentPromotion
        .map(promotion -> version + "-LPP" + promotion.discountPercent())
        .orElse(version);
  }

  private Optional<BillingInvoice> issueFlatRate(
      Subscription subscription, Instant periodStart, Instant periodEnd, Instant dueAt) {
    Long officeId = subscription.getOfficeId();
    if (promotionRepository.requiresReconciliation(subscription.getId())) {
      return Optional.empty();
    }
    Optional<FlatRateTerms> found = queryRepository.findFlatRateTerms(officeId);
    if (found.isEmpty() || !queryRepository.hasFlatRatePaidConsent(officeId)) {
      return Optional.empty();
    }
    FlatRateTerms terms = found.get();
    long amount = terms.monthlyAmountWon();
    long vat = terms.vatAmountWon();
    String priceVersion = flatRatePriceVersion(terms, Optional.empty());
    if (LaunchPaidPromotionService.KIND.equals(terms.kind())) {
      Optional<LaunchPaidPromotionTerms> promotion =
          queryRepository.findLaunchPaidPromotionTerms(officeId);
      if (promotion.isEmpty()) {
        return Optional.empty();
      }
      if (promotion.get().benefitRecorded()) {
        // 무료 개월에는 청구서를 만들지 않는다. 정상 요금 갱신은 무료 기간 끝부터다.
        if (periodStart.isBefore(promotion.get().freePeriodEndsAt())
            || queryRepository.launchRenewalConsentMissing(officeId, periodStart)) {
          return Optional.empty();
        }
      } else {
        // 첫 할인 결제는 첫 결제 시각부터 한 달(KST 달력)이다. DB 검사와 같은 경계를 쓰도록 마이크로초로 맞춘다.
        amount = promotion.get().firstPaymentAmountWon();
        vat = promotion.get().firstPaymentVatAmountWon();
        priceVersion = flatRatePriceVersion(terms, promotion);
        periodStart = periodStart.truncatedTo(ChronoUnit.MICROS);
        periodEnd = BillingPeriods.boundary(periodStart, 1);
      }
    }
    BillingChargeService.requireSupportedPgAmount(amount);
    if (context.billableMembers(officeId) > terms.memberLimit()) {
      return Optional.empty();
    }
    Optional<SubscriptionPurchaseConsent> consent =
        consentChecker.findValid(subscription.getId(), amount);
    if (consent.isEmpty()
        || !queryRepository.flatRatePaidConsentChargeable(consent.get().getId())
        || queryRepository.launchRenewalInvoiceProofMissing(
            officeId, periodStart, consent.get().getId())
        || promotionRepository
            .conversionBoundary(subscription.getId())
            .filter(boundary -> !consent.get().getRecordedAt().isAfter(boundary))
            .isPresent()) {
      return Optional.empty();
    }
    BillingInvoice invoice =
        BillingInvoice.issue(
            new IssueCommand(
                officeId,
                subscription.getId(),
                periodStart,
                periodEnd,
                amount,
                terms.memberLimit(),
                priceVersion,
                consentChecker.consentVersion(consent.get()).orElse(null),
                consent.get().getAmountLimit(),
                consent.get().getRecordedAt(),
                consent.get().getId(),
                dueAt,
                amount - vat,
                vat,
                terms.vatRateBp(),
                queryRepository.findPublishedSupplierVersion().orElse(null)));
    return Optional.of(invoiceRepository.saveAndFlush(invoice));
  }
}
