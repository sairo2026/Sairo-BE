package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.BillingInvoice.IssueCommand;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPurchaseConsent;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchPaidPromotionTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchRenewalNotice;
import com.sairo.be.domain.billing.repository.PromotionRepository;
import com.sairo.be.domain.billing.repository.UnapprovedOfficeCharges.StoppedSubscriptions;
import com.sairo.be.domain.billing.service.PriceScheduleSelector.PriceSelection;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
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
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public InvoiceIssuer(
      PriceScheduleSelector priceSelector,
      BillingContextService context,
      VatCalculator vatCalculator,
      ConsentChecker consentChecker,
      BillingInvoiceRepository invoiceRepository,
      BillingQueryRepository queryRepository,
      PromotionRepository promotionRepository,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.priceSelector = priceSelector;
    this.context = context;
    this.vatCalculator = vatCalculator;
    this.consentChecker = consentChecker;
    this.invoiceRepository = invoiceRepository;
    this.queryRepository = queryRepository;
    this.promotionRepository = promotionRepository;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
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

  public boolean renewalStoppedByLateFirstPayment(Long subscriptionId) {
    return queryRepository.renewalStoppedByLateFirstPayment(subscriptionId);
  }

  public int revokeCancellationsBeforeRestart(Instant now) {
    return queryRepository.revokeCancellationsBeforeRestart(null, now);
  }

  public StoppedSubscriptions stoppedByUnapprovedOffice(Instant now) {
    return queryRepository.stoppedByUnapprovedOffice(now);
  }

  public boolean stoppedByUnapprovedOffice(Long subscriptionId) {
    return queryRepository.chargeStoppedByUnapprovedOffice(subscriptionId);
  }

  public void requireOfficeApprovedForCharge(Long subscriptionId) {
    if (queryRepository.chargeStoppedByUnapprovedOffice(subscriptionId)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  public boolean launchRenewalConsentMissing(Long officeId, Instant periodStart) {
    return queryRepository.launchRenewalConsentMissing(officeId, periodStart);
  }

  public List<LaunchRenewalNotice> launchRenewalNotices(Instant now, Instant until) {
    return queryRepository.launchRenewalNotices(now, until);
  }

  public boolean launchRenewalInvoiceProofMissing(BillingInvoice invoice) {
    return queryRepository.launchRenewalInvoiceProofMissing(
        invoice.getOfficeId(),
        invoice.getBillingPeriodStart(),
        invoice.getPurchaseConsentId(),
        invoice.getCreatedAt());
  }

  public boolean chargeRefused(Subscription subscription, BillingInvoice invoice) {
    return consentChecker.chargeRefusal(subscription, invoice).isPresent();
  }

  public record RetryPeriod(Instant startsAt, Instant endsAt, Long invoiceId, Long amount) {}

  public RetryPeriod retryPeriod(Subscription subscription, Instant now) {
    return newestUnpaid(subscription)
        .map(
            invoice ->
                new RetryPeriod(
                    invoice.getBillingPeriodStart(),
                    invoice.getBillingPeriodEnd(),
                    invoice.getId(),
                    invoice.getAmount()))
        .orElseGet(
            () -> {
              IssuePeriod period = issuePeriod(subscription, now);
              IssueCommand command = check(subscription, period.startsAt()).command();
              return new RetryPeriod(
                  period.startsAt(),
                  period.endsAt(),
                  null,
                  context.overdueReissueEnabled() && command != null ? command.amount() : null);
            });
  }

  record IssuePeriod(Instant startsAt, Instant endsAt) {}

  IssuePeriod issuePeriod(Subscription subscription, Instant now) {
    return missingPeriod(subscription, now)
        .orElseGet(() -> new IssuePeriod(now, BillingPeriods.boundary(now, 1)));
  }

  Optional<IssuePeriod> missingPeriod(Subscription subscription, Instant now) {
    boolean pastDue =
        subscription.getStatus() == SubscriptionStatus.PAST_DUE_GRACE
            || subscription.getStatus() == SubscriptionStatus.PAST_DUE_RESTRICTED;
    Instant startsAt = subscription.getCurrentPeriodEnd();
    if (!context.overdueReissueEnabled()
        || !pastDue
        || startsAt == null
        || startsAt.isAfter(now)
        || newestUnpaid(subscription).isPresent()
        || invoiceRepository
            .findBySubscriptionIdAndBillingPeriodStart(subscription.getId(), startsAt)
            .isPresent()) {
      return Optional.empty();
    }
    Instant endsAt = BillingJobService.nextBoundary(subscription.getCycleAnchorAt(), startsAt);
    return endsAt.isAfter(now) ? Optional.of(new IssuePeriod(startsAt, endsAt)) : Optional.empty();
  }

  boolean replacedByNewConsent(Subscription subscription, BillingInvoice invoice) {
    return context.overdueReissueEnabled()
        && subscription.getStatus() == SubscriptionStatus.ENDED
        && "SUBSCRIPTION".equals(invoice.getInvoiceKind())
        && !queryRepository.hasFlatRateContract(subscription.getOfficeId())
        && consentChecker
            .latest(subscription.getId())
            .filter(SubscriptionPurchaseConsent::isAgreed)
            .filter(consent -> !consent.getId().equals(invoice.getPurchaseConsentId()))
            .filter(consent -> consent.getRecordedAt().isAfter(invoice.getCreatedAt()))
            .isPresent();
  }

  private Optional<BillingInvoice> newestUnpaid(Subscription subscription) {
    return invoiceRepository
        .findBySubscriptionIdAndStatusIn(
            subscription.getId(), List.of(InvoiceStatus.UNBILLED, InvoiceStatus.FAILED))
        .stream()
        .filter(invoice -> !replacedByNewConsent(subscription, invoice))
        .max(Comparator.comparing(BillingInvoice::getBillingPeriodEnd));
  }

  private static boolean restartsWhilePastDue(Subscription subscription, Instant periodStart) {
    return subscription.getStatus() != SubscriptionStatus.ENDED
        && ConsentChecker.startsNewCycle(subscription, periodStart);
  }

  public boolean retryRefused(Subscription subscription, Instant now) {
    return newestUnpaid(subscription)
        .map(
            invoice ->
                !BillingChargeService.isSupportedPgAmount(invoice.getAmount())
                    || chargeRefused(subscription, invoice))
        .orElseGet(
            () ->
                check(subscription, issuePeriod(subscription, now).startsAt()).gate()
                    != IssueGate.READY);
  }

  public enum RetryBlockedReason {
    NEW_CONSENT_REQUIRED,
    BILLING_DAY_CHANGED,
    CONSENT_NOT_RENEWABLE,
    SEAT_LIMIT_EXCEEDED
  }

  public Optional<RetryBlockedReason> retryBlockedReasonShownToOwner(
      Subscription subscription, Instant now) {
    boolean payable =
        switch (subscription.getStatus()) {
          case PAST_DUE_GRACE, PAST_DUE_RESTRICTED -> true;
          case ENDED -> BillingPeriods.isInReturnPeriod(subscription.getEndedAt(), now);
          default -> false;
        };
    if (!payable
        || (!queryRepository.hasFlatRateContract(subscription.getOfficeId())
            && context.legacyAccess(subscription)
                == BillingContextService.LegacyAccess.REFUND_CLOSED)) {
      return Optional.empty();
    }
    return retryBlockedReason(subscription, now);
  }

  private Optional<RetryBlockedReason> retryBlockedReason(Subscription subscription, Instant now) {
    if (!retryRefused(subscription, now)) {
      return Optional.empty();
    }
    Long officeId = subscription.getOfficeId();
    Optional<BillingInvoice> invoice = newestUnpaid(subscription);
    Instant periodStart =
        invoice
            .map(BillingInvoice::getBillingPeriodStart)
            .orElseGet(() -> issuePeriod(subscription, now).startsAt());
    Long consentId =
        invoice
            .map(BillingInvoice::getPurchaseConsentId)
            .or(
                () ->
                    consentChecker
                        .latest(subscription.getId())
                        .map(SubscriptionPurchaseConsent::getId))
            .orElse(null);
    boolean flatRate = queryRepository.hasFlatRateContract(officeId);
    boolean ended = subscription.getStatus() == SubscriptionStatus.ENDED;
    boolean unsettled = queryRepository.launchRenewalUnsettled(officeId, periodStart);
    if (unsettled
        && (queryRepository.launchRenewalInvoiceProofMissing(
                officeId,
                periodStart,
                consentId,
                invoice.map(BillingInvoice::getCreatedAt).orElse(null))
            || !consentChecker.matchesCurrentTerms(consentId))) {
      return Optional.of(RetryBlockedReason.CONSENT_NOT_RENEWABLE);
    }
    if (invoice
            .map(unpaid -> consentChecker.needsAnotherInvoice(subscription, unpaid))
            .orElseGet(() -> restartsWhilePastDue(subscription, periodStart))
        || consentChecker.changesAgreedBillingDay(subscription, consentId, periodStart)) {
      return Optional.of(RetryBlockedReason.BILLING_DAY_CHANGED);
    }
    Optional<FlatRateTerms> terms = queryRepository.findFlatRateTerms(officeId);
    long amount =
        invoice
            .map(BillingInvoice::getAmount)
            .or(() -> terms.map(FlatRateTerms::monthlyAmountWon))
            .orElse(0L);
    if (consentChecker.findValid(subscription.getId(), amount).isEmpty()
        || (flatRate && !queryRepository.latestConsentIsFlatRatePaid(subscription.getId()))) {
      return Optional.of(
          ended && flatRate
              ? RetryBlockedReason.CONSENT_NOT_RENEWABLE
              : RetryBlockedReason.NEW_CONSENT_REQUIRED);
    }
    return terms
        .filter(found -> invoice.isEmpty())
        .filter(found -> context.billableMembers(officeId) > found.memberLimit())
        .map(found -> RetryBlockedReason.SEAT_LIMIT_EXCEEDED);
  }

  boolean subscriptionChargeRouteExists(Subscription subscription) {
    return queryRepository.hasFlatRateContract(subscription.getOfficeId())
        || context.legacyPurchaseAvailable(subscription);
  }

  public enum IssueGate {
    READY,
    CONSENT_MISSING,
    BLOCKED
  }

  public record IssueCheck(IssueGate gate, IssueCommand command) {

    static IssueCheck blocked() {
      return new IssueCheck(IssueGate.BLOCKED, null);
    }

    static IssueCheck consentMissing() {
      return new IssueCheck(IssueGate.CONSENT_MISSING, null);
    }

    static IssueCheck ready(IssueCommand command) {
      return new IssueCheck(IssueGate.READY, command);
    }
  }

  /** 청구서를 만들 때와 같은 판정을 부작용 없이 돌린다. 사전 안내가 실제 청구 가능 여부를 같은 기준으로 가른다. */
  public IssueCheck check(Subscription subscription, Instant periodStart) {
    try {
      return prepare(subscription, periodStart, periodStart, periodStart);
    } catch (BusinessException e) {
      return IssueCheck.blocked();
    }
  }

  public Optional<BillingInvoice> issue(
      Subscription subscription, Instant periodStart, Instant periodEnd, Instant dueAt) {
    advisoryLock.lockForTransaction(BillingKeyService.lockKey(subscription.getOfficeId()));
    IssueCheck check = prepare(subscription, periodStart, periodEnd, dueAt);
    if (check.gate() != IssueGate.READY) {
      return Optional.empty();
    }
    return Optional.of(invoiceRepository.saveAndFlush(BillingInvoice.issue(check.command())));
  }

  private IssueCheck prepare(
      Subscription subscription, Instant periodStart, Instant periodEnd, Instant dueAt) {
    if (restartsWhilePastDue(subscription, periodStart)) {
      return IssueCheck.blocked();
    }
    if (queryRepository.hasFlatRateContract(subscription.getOfficeId())) {
      return prepareFlatRate(subscription, periodStart, periodEnd, dueAt);
    }
    if (!context.legacyPurchaseAvailable(subscription)
        || promotionRepository.requiresReconciliation(subscription.getId())) {
      return IssueCheck.blocked();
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
      return IssueCheck.consentMissing();
    }
    if (promotionRepository
        .conversionBoundary(subscription.getId())
        .filter(boundary -> !consent.get().getRecordedAt().isAfter(boundary))
        .isPresent()) {
      return IssueCheck.blocked();
    }
    long vat = vatCalculator.vatAmount(amount);
    return IssueCheck.ready(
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
            queryRepository.findPublishedSupplierVersion().orElse(null),
            clock.instant()));
  }

  static String flatRatePriceVersion(
      FlatRateTerms terms, Optional<LaunchPaidPromotionTerms> firstPaymentPromotion) {
    String version = "FLAT-" + terms.planCode() + "-" + terms.priceRevision();
    return firstPaymentPromotion
        .map(promotion -> version + "-LPP" + promotion.discountPercent())
        .orElse(version);
  }

  private IssueCheck prepareFlatRate(
      Subscription subscription, Instant periodStart, Instant periodEnd, Instant dueAt) {
    Long officeId = subscription.getOfficeId();
    if (promotionRepository.requiresReconciliation(subscription.getId())) {
      return IssueCheck.blocked();
    }
    Optional<FlatRateTerms> found = queryRepository.findFlatRateTerms(officeId);
    if (found.isEmpty() || !queryRepository.hasFlatRatePaidConsent(officeId)) {
      return IssueCheck.blocked();
    }
    FlatRateTerms terms = found.get();
    long amount = terms.monthlyAmountWon();
    long vat = terms.vatAmountWon();
    String priceVersion = flatRatePriceVersion(terms, Optional.empty());
    if (LaunchPaidPromotionService.KIND.equals(terms.kind())) {
      Optional<LaunchPaidPromotionTerms> promotion =
          queryRepository.findLaunchPaidPromotionTerms(officeId);
      if (promotion.isEmpty()) {
        return IssueCheck.blocked();
      }
      if (promotion.get().benefitRecorded()) {
        // 무료 개월에는 청구서를 만들지 않는다. 정상 요금 갱신은 무료 기간 끝부터다.
        if (periodStart.isBefore(promotion.get().freePeriodEndsAt())
            || queryRepository.launchRenewalConsentMissing(officeId, periodStart)) {
          return IssueCheck.blocked();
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
      return IssueCheck.blocked();
    }
    Optional<SubscriptionPurchaseConsent> consent =
        consentChecker.findValid(subscription.getId(), amount);
    if (consent.isEmpty()) {
      return IssueCheck.consentMissing();
    }
    if (!queryRepository.flatRatePaidConsentChargeable(consent.get().getId())
        || queryRepository.launchRenewalInvoiceProofMissing(
            officeId, periodStart, consent.get().getId(), null)
        || consentChecker.changesAgreedBillingDay(subscription, consent.get().getId(), periodStart)
        || promotionRepository
            .conversionBoundary(subscription.getId())
            .filter(boundary -> !consent.get().getRecordedAt().isAfter(boundary))
            .isPresent()) {
      return IssueCheck.blocked();
    }
    return IssueCheck.ready(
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
            queryRepository.findPublishedSupplierVersion().orElse(null),
            clock.instant()));
  }
}
