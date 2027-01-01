package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.auth.entity.TermsAgreement;
import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.billing.dto.response.SubscriptionCurrentResponse;
import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPurchaseConsent;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.ApprovedAgreementRow;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LatestInvoiceRow;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchPaidPromotionTerms;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.PromotionRepository;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.billing.service.PriceScheduleSelector.PriceSelection;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
@Transactional(readOnly = true)
public class SubscriptionCurrentService {

  public static final String PURCHASE_TERMS_CODE = "SUBSCRIPTION_PURCHASE";

  private final BillingContextService context;
  private final PriceScheduleSelector priceSelector;
  private final PurchaseQuoteService purchaseQuote;
  private final BillingQueryRepository queryRepository;
  private final BillingCustomerRepository customerRepository;
  private final SubscriptionPurchaseConsentRepository consentRepository;
  private final TermsAgreementRepository termsAgreementRepository;
  private final TermsCatalogService termsCatalogService;
  private final PromotionRepository promotionRepository;
  private final VatCalculator vatCalculator;
  private final BillingKeyService billingKeyService;
  private final HeldChargeOrders heldOrders;
  private final InvoiceIssuer invoiceIssuer;
  private final BillingChargeService chargeService;

  public SubscriptionCurrentService(
      BillingContextService context,
      PriceScheduleSelector priceSelector,
      PurchaseQuoteService purchaseQuote,
      BillingQueryRepository queryRepository,
      BillingCustomerRepository customerRepository,
      SubscriptionPurchaseConsentRepository consentRepository,
      TermsAgreementRepository termsAgreementRepository,
      TermsCatalogService termsCatalogService,
      PromotionRepository promotionRepository,
      VatCalculator vatCalculator,
      BillingKeyService billingKeyService,
      HeldChargeOrders heldOrders,
      InvoiceIssuer invoiceIssuer,
      BillingChargeService chargeService) {
    this.context = context;
    this.priceSelector = priceSelector;
    this.purchaseQuote = purchaseQuote;
    this.queryRepository = queryRepository;
    this.customerRepository = customerRepository;
    this.consentRepository = consentRepository;
    this.termsAgreementRepository = termsAgreementRepository;
    this.termsCatalogService = termsCatalogService;
    this.promotionRepository = promotionRepository;
    this.vatCalculator = vatCalculator;
    this.billingKeyService = billingKeyService;
    this.heldOrders = heldOrders;
    this.invoiceIssuer = invoiceIssuer;
    this.chargeService = chargeService;
  }

  public SubscriptionCurrentResponse current(StaffPrincipal principal) {
    Long officeId = principal.officeId();
    Subscription subscription = context.requireSubscription(officeId);
    Instant now = context.now();
    int memberCount = context.billableMembers(officeId);
    SubscriptionStatus status = subscription.getStatus();
    Optional<Instant> cancellation =
        queryRepository.findActiveCancellationEffectiveAt(subscription.getId());

    var legacyAccess = context.legacyAccess(subscription);
    boolean legacyPurchaseAvailable = legacyAccess == BillingContextService.LegacyAccess.AVAILABLE;
    boolean promotionActive = promotionRepository.activeGrantForOffice(officeId).isPresent();
    boolean promotionConversionPending =
        promotionRepository.conversionBoundary(subscription.getId()).isPresent();
    Optional<FlatRateTerms> contract = queryRepository.findFlatRateTerms(officeId);
    boolean refundClosed =
        contract.isEmpty() && legacyAccess == BillingContextService.LegacyAccess.REFUND_CLOSED;
    boolean legacyPriceAvailable =
        legacyPurchaseAvailable || (!refundClosed && context.allowsNewLegacyPurchase());
    boolean hasPrice = contract.isPresent() || legacyPriceAvailable;
    Instant scheduledChargeAt =
        promotionActive
                || !hasPrice
                || queryRepository.renewalStoppedByLateFirstPayment(subscription.getId())
            ? null
            : nextChargeAt(subscription, cancellation.isPresent());
    Instant nextChargeAt =
        scheduledChargeAt != null
                && contract
                    .filter(terms -> LaunchPaidPromotionService.KIND.equals(terms.kind()))
                    .isPresent()
                && queryRepository.launchRenewalConsentMissing(officeId, scheduledChargeAt)
            ? null
            : scheduledChargeAt;
    Optional<Long> contractAmount = contract.map(FlatRateTerms::monthlyAmountWon);
    Optional<PriceSelection> selection =
        legacyPriceAvailable
            ? priceSelector.find(officeId, context.referenceTime(subscription))
            : Optional.empty();
    Long consentAmount =
        contractAmount.orElseGet(
            () ->
                selection
                    .map(found -> PriceCalculator.monthlyAmount(found.table(), memberCount))
                    .orElse(null));
    Optional<LaunchPaidPromotionTerms> firstPaymentPromotion =
        status == SubscriptionStatus.PRE_PAYMENT
                && contract
                    .filter(terms -> LaunchPaidPromotionService.KIND.equals(terms.kind()))
                    .isPresent()
            ? queryRepository
                .findLaunchPaidPromotionTerms(officeId)
                .filter(terms -> !terms.benefitRecorded())
            : Optional.empty();
    Optional<ApprovedAgreementRow> agreement = queryRepository.findApprovedAgreement(officeId);
    Optional<SubscriptionCurrentResponse.StartCustomer> startCustomer =
        agreement.map(this::toStartCustomer);
    String approvedAgreementPriceVersion =
        agreement
            .filter(row -> !now.isBefore(row.priceStartsAt()) && now.isBefore(row.priceEndsAt()))
            .flatMap(
                row -> startCustomer.map(SubscriptionCurrentResponse.StartCustomer::priceVersion))
            .orElse(null);
    String priceVersion =
        contract
            .map(terms -> InvoiceIssuer.flatRatePriceVersion(terms, firstPaymentPromotion))
            .orElseGet(
                () -> selection.map(PriceSelection::version).orElse(approvedAgreementPriceVersion));
    Long nextChargeAmount =
        status == SubscriptionStatus.PRE_PAYMENT
            ? firstPaymentPromotion
                .map(LaunchPaidPromotionTerms::firstPaymentAmountWon)
                .orElseGet(
                    () ->
                        contractAmount.orElseGet(
                            () ->
                                legacyPriceAvailable
                                    ? prePaymentAmount(officeId, subscription)
                                    : null))
            : nextChargeAt == null
                ? null
                : contractAmount.orElseGet(
                    () ->
                        priceSelector
                            .find(officeId, nextChargeAt)
                            .map(found -> PriceCalculator.monthlyAmount(found.table(), memberCount))
                            .orElse(null));

    AmountBreakdown nextChargeBreakdown =
        nextChargeAmount == null
            ? null
            : status == SubscriptionStatus.PRE_PAYMENT && firstPaymentPromotion.isPresent()
                ? AmountBreakdown.ofStoredVat(
                    firstPaymentPromotion.get().firstPaymentAmountWon(),
                    firstPaymentPromotion.get().firstPaymentVatAmountWon())
                : contract
                    .map(
                        terms ->
                            AmountBreakdown.ofStoredVat(
                                terms.monthlyAmountWon(), terms.vatAmountWon()))
                    .orElseGet(
                        () -> AmountBreakdown.legacy(nextChargeAmount, vatCalculator.rateBp()));

    boolean pastDue =
        status == SubscriptionStatus.PAST_DUE_GRACE
            || status == SubscriptionStatus.PAST_DUE_RESTRICTED;
    boolean inReturnPeriod =
        status == SubscriptionStatus.ENDED
            && BillingPeriods.isInReturnPeriod(subscription.getEndedAt(), now);
    boolean retryTarget =
        (pastDue || inReturnPeriod)
            && chargeService.canChargeRegisteredCard(subscription)
            && !invoiceIssuer.retryRefused(subscription, now);

    Optional<BillingCustomer> customer = customerRepository.findByOfficeId(officeId);
    boolean hasBillingKey = customer.map(BillingCustomer::hasBillingKey).orElse(false);
    SubscriptionCurrentResponse.PaymentMethod paymentMethod =
        hasBillingKey
            ? new SubscriptionCurrentResponse.PaymentMethod(
                customer.get().getCardIssuer(),
                customer.get().trustedLastFour(),
                toDisplayOffset(customer.get().getBillingKeyRegisteredAt()))
            : null;

    Optional<LatestInvoiceRow> latest = queryRepository.findLatestInvoice(officeId);
    List<Long> onHold =
        heldOrders.invoicesBlockingPayment(
            subscription.getId(),
            (!pastDue && status != SubscriptionStatus.ACTIVE)
                || invoiceIssuer.hasReplacedInvoice(subscription, now));
    boolean validConsent =
        hasPrice
            && hasValidConsent(subscription, consentAmount)
            && !queryRepository.repaymentNeedsNewConsent(subscription.getId(), now)
            && !needsConsentForThisCard(subscription, contract);
    boolean usableCard = customer.filter(context::cardUsable).isPresent();
    boolean canRetryPayment =
        retryTarget
            && !refundClosed
            && invoiceIssuer.hasUnpaidInvoice(subscription)
            && onHold.isEmpty()
            && !queryRepository.hasInProgressInvoice(officeId);
    ErrorCode blockedReason = billingKeyService.registrationBlockedReason(officeId);

    return new SubscriptionCurrentResponse(
        status.name(),
        context.displayPlan(subscription, memberCount).name(),
        memberCount,
        priceVersion,
        startCustomer.orElse(null),
        queryRepository.countPendingPriceChangeNotices(officeId),
        status == SubscriptionStatus.TRIAL ? toDisplayOffset(subscription.getTrialEndsAt()) : null,
        toDisplayOffset(currentPeriodEnd(subscription)),
        toDisplayOffset(nextChargeAt),
        nextChargeAmount,
        promotionActive || promotionConversionPending || !hasPrice
            ? null
            : toDisplayOffset(subscription.getFirstBillingScheduledAt()),
        toDisplayOffset(subscription.getPrePaymentSince()),
        pastDue ? toDisplayOffset(subscription.getPastDueSince()) : null,
        pastDue && subscription.getPastDueSince() != null
            ? toDisplayOffset(
                subscription.getPastDueSince().plus(BillingPeriods.PAST_DUE_RESTRICT_AFTER))
            : null,
        pastDue && subscription.getPastDueSince() != null
            ? toDisplayOffset(
                subscription.getPastDueSince().plus(BillingPeriods.PAST_DUE_TERMINATE_AFTER))
            : null,
        toDisplayOffset(cancellation.orElse(null)),
        queryRepository.outstandingAmount(officeId),
        canRetryPayment,
        latestInvoice(latest, onHold),
        paymentMethod,
        new SubscriptionCurrentResponse.Readiness(
            validConsent,
            usableCard,
            legacyPurchaseAvailable,
            blockedReason == null,
            blockedReason == null ? null : blockedReason.name(),
            reapprovalRestart(officeId, usableCard, validConsent),
            invoiceIssuer.retryBlockedReasonShownToOwner(subscription, now).orElse(null)),
        inReturnPeriod,
        inReturnPeriod
            ? toDisplayOffset(BillingPeriods.returnPeriodEnd(subscription.getEndedAt()))
            : null,
        officeId,
        toDisplayOffset(subscription.getCreatedAt()),
        toDisplayOffset(subscription.getUpdatedAt()),
        subscription.getVersion(),
        subscription.getId(),
        nextChargeBreakdown,
        PriceCalculator.displaysStoredPlan(status, subscription.getPlan())
            ? SubscriptionCurrentResponse.PlanBasis.STORED
            : SubscriptionCurrentResponse.PlanBasis.MEMBER_COUNT,
        contract.map(FlatRateTerms::planCode).orElse(null),
        canRetryPayment ? retryPeriod(subscription, now) : null);
  }

  private SubscriptionCurrentResponse.RetryPeriod retryPeriod(
      Subscription subscription, Instant now) {
    return invoiceIssuer
        .retryPeriod(subscription, now)
        .map(
            period ->
                new SubscriptionCurrentResponse.RetryPeriod(
                    toDisplayOffset(period.startsAt()),
                    toDisplayOffset(period.endsAt()),
                    toDisplayOffset(period.endsAt()),
                    period.amount()))
        .orElse(null);
  }

  private static SubscriptionCurrentResponse.LatestInvoice latestInvoice(
      Optional<LatestInvoiceRow> latest, List<Long> onHold) {
    if (!onHold.isEmpty()) {
      Long invoiceId =
          latest.map(LatestInvoiceRow::id).filter(onHold::contains).orElseGet(onHold::getLast);
      return new SubscriptionCurrentResponse.LatestInvoice(
          invoiceId, InvoiceStatus.VERIFYING.name(), null, null);
    }
    return latest
        .map(
            row ->
                new SubscriptionCurrentResponse.LatestInvoice(
                    row.id(),
                    row.status(),
                    toDisplayOffset(row.nextRetryAt()),
                    row.lastFailureCategory()))
        .orElse(null);
  }

  private Long prePaymentAmount(Long officeId, Subscription subscription) {
    try {
      return purchaseQuote.quote(officeId, subscription).totalAmountInclVat();
    } catch (BusinessException e) {
      if (e.getErrorCode() == ErrorCode.PRICE_SCHEDULE_NOT_PUBLISHED) {
        return null;
      }
      throw e;
    }
  }

  private SubscriptionCurrentResponse.StartCustomer toStartCustomer(ApprovedAgreementRow row) {
    String version =
        queryRepository.findPriceById(row.priceScheduleId()).map(p -> p.version()).orElse(null);
    return new SubscriptionCurrentResponse.StartCustomer(
        row.id(), version, toDisplayOffset(row.priceEndsAt()));
  }

  private Instant nextChargeAt(Subscription subscription, boolean cancellationReserved) {
    if (cancellationReserved) {
      return null;
    }
    return switch (subscription.getStatus()) {
      case TRIAL -> subscription.getFirstBillingScheduledAt();
      case ACTIVE, PAST_DUE_GRACE, PAST_DUE_RESTRICTED -> subscription.getCurrentPeriodEnd();
      case PRE_PAYMENT, SUSPENDED, ENDED -> null;
    };
  }

  private Instant currentPeriodEnd(Subscription subscription) {
    return switch (subscription.getStatus()) {
      case TRIAL -> subscription.getTrialEndsAt();
      case ACTIVE, PAST_DUE_GRACE, PAST_DUE_RESTRICTED -> subscription.getCurrentPeriodEnd();
      case PRE_PAYMENT ->
          subscription.getPrePaymentSince() == null
              ? null
              : subscription.getPrePaymentSince().plus(BillingPeriods.PRE_PAYMENT_LIMIT);
      case SUSPENDED ->
          subscription.getSuspendedAt() == null
              ? null
              : subscription.getSuspendedAt().plus(BillingPeriods.RETURN_PERIOD);
      case ENDED -> subscription.getEndedAt();
    };
  }

  private SubscriptionCurrentResponse.ReapprovalRestart reapprovalRestart(
      Long officeId, boolean usableCard, boolean validConsent) {
    if ((usableCard && validConsent) || !context.restartsAfterReapproval(officeId)) {
      return null;
    }
    if (usableCard) {
      return SubscriptionCurrentResponse.ReapprovalRestart.CONSENT;
    }
    return validConsent
        ? SubscriptionCurrentResponse.ReapprovalRestart.CARD
        : SubscriptionCurrentResponse.ReapprovalRestart.CARD_AND_CONSENT;
  }

  private boolean needsConsentForThisCard(
      Subscription subscription, Optional<FlatRateTerms> contract) {
    if (subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT || contract.isEmpty()) {
      return false;
    }
    boolean chargeable =
        consentRepository
            .findFirstBySubscriptionIdOrderByIdDesc(subscription.getId())
            .filter(consent -> queryRepository.flatRatePaidConsentChargeable(consent.getId()))
            .isPresent();
    return !chargeable
        || (LaunchPaidPromotionService.KIND.equals(contract.get().kind())
            && queryRepository.cardRegisteredAfterLatestPaidConsent(contract.get().contractId()));
  }

  private boolean hasValidConsent(Subscription subscription, Long expectedAmount) {
    Optional<SubscriptionPurchaseConsent> latest =
        consentRepository.findFirstBySubscriptionIdOrderByIdDesc(subscription.getId());
    if (latest.isEmpty()
        || !latest.get().isAgreed()
        || queryRepository.isConsentOfWithdrawnContract(latest.get().getId())) {
      return false;
    }
    if (promotionRepository
        .conversionBoundary(subscription.getId())
        .filter(boundary -> !latest.get().getRecordedAt().isAfter(boundary))
        .isPresent()) {
      return false;
    }
    Optional<TermsAgreement> agreement =
        termsAgreementRepository.findById(latest.get().getTermsAgreementId());
    if (agreement.isEmpty()
        || !termsCatalogService.isAgreementCurrent(
            PURCHASE_TERMS_CODE, agreement.get().getTermsVersion())) {
      return false;
    }
    return expectedAmount == null || expectedAmount <= latest.get().getAmountLimit();
  }
}
