package com.sairo.be.domain.billing.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.dto.request.ConfirmedRetryRequest;
import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.dto.response.SubscriptionStateResponse;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.BillingChargeService.ChargeOutcome;
import com.sairo.be.domain.billing.service.BillingChargeService.ConfirmedFirstPayment;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class DirectPaymentService {

  private static final List<InvoiceStatus> UNPAID =
      List.of(InvoiceStatus.UNBILLED, InvoiceStatus.FAILED);
  private static final List<InvoiceStatus> IN_PROGRESS =
      List.of(InvoiceStatus.PROCESSING, InvoiceStatus.VERIFYING);

  private final BillingContextService context;
  private final ResubscriptionAccess resubscriptions;
  private final SubscriptionRepository subscriptionRepository;
  private final BillingInvoiceRepository invoiceRepository;
  private final BillingCustomerRepository customerRepository;
  private final BillingQueryRepository queryRepository;
  private final InvoiceIssuer invoiceIssuer;
  private final ConsentChecker consentChecker;
  private final BillingChargeService chargeService;
  private final HeldChargeOrders heldOrders;
  private final LiveChargingGuard liveChargingGuard;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;

  public DirectPaymentService(
      BillingContextService context,
      ResubscriptionAccess resubscriptions,
      SubscriptionRepository subscriptionRepository,
      BillingInvoiceRepository invoiceRepository,
      BillingCustomerRepository customerRepository,
      BillingQueryRepository queryRepository,
      InvoiceIssuer invoiceIssuer,
      ConsentChecker consentChecker,
      BillingChargeService chargeService,
      HeldChargeOrders heldOrders,
      LiveChargingGuard liveChargingGuard,
      AdvisoryLock advisoryLock,
      TransactionTemplate transactionTemplate,
      Clock clock) {
    this.context = context;
    this.resubscriptions = resubscriptions;
    this.subscriptionRepository = subscriptionRepository;
    this.invoiceRepository = invoiceRepository;
    this.customerRepository = customerRepository;
    this.queryRepository = queryRepository;
    this.invoiceIssuer = invoiceIssuer;
    this.consentChecker = consentChecker;
    this.chargeService = chargeService;
    this.heldOrders = heldOrders;
    this.liveChargingGuard = liveChargingGuard;
    this.advisoryLock = advisoryLock;
    this.transactionTemplate = transactionTemplate;
    this.clock = clock;
  }

  public SubscriptionStateResponse firstPayment(
      StaffPrincipal principal, FirstPaymentRequest request) {
    liveChargingGuard.requireChargeAllowed(principal.officeId());
    Long invoiceId =
        transactionTemplate.execute(
            status -> {
              Subscription subscription = lockedSubscription(principal.officeId());
              if (subscription.getStatus() != SubscriptionStatus.PRE_PAYMENT) {
                resubscriptions.requirePayable(principal.officeId(), clock.instant());
              }
              return prepareInvoice(subscription, true, request).getId();
            });
    return respond(principal.officeId(), chargeService.chargeFirstPayment(invoiceId, request));
  }

  public SubscriptionStateResponse retryPayment(StaffPrincipal principal) {
    liveChargingGuard.requireChargeAllowed(principal.officeId());
    Long invoiceId =
        transactionTemplate.execute(
            status -> {
              Subscription subscription = retryableSubscription(principal.officeId());
              return prepareInvoice(subscription, false, null).getId();
            });
    return respond(principal.officeId(), chargeService.charge(invoiceId));
  }

  public SubscriptionStateResponse confirmedRetry(
      StaffPrincipal principal, ConfirmedRetryRequest request) {
    Long officeId = principal.officeId();
    liveChargingGuard.requireChargeAllowed(officeId);
    long invoiceId =
        request.invoiceId() != null ? request.invoiceId() : issueConfirmed(officeId, request);
    return respond(
        officeId,
        chargeService.chargeConfirmedRetry(
            invoiceId, () -> verifyConfirmedRetry(officeId, invoiceId, request.amount())));
  }

  private long issueConfirmed(Long officeId, ConfirmedRetryRequest request) {
    if (!context.overdueReissueEnabled()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    return transactionTemplate.execute(
        status -> {
          Subscription subscription = retryableSubscription(officeId);
          Instant now = clock.instant();
          InvoiceIssuer.RetryPeriod shown = invoiceIssuer.retryPeriod(subscription, now);
          if (shown.invoiceId() != null) {
            throw new BusinessException(ErrorCode.INVALID_TRANSITION);
          }
          BillingInvoice invoice = prepareInvoice(subscription, false, null);
          if (invoice.getAmount() != request.amount()
              || !TimeRules.displayDate(invoice.getBillingPeriodStart())
                  .equals(request.startsOn())) {
            throw new BusinessException(ErrorCode.QUOTE_SUPERSEDED);
          }
          return invoice.getId();
        });
  }

  private void verifyConfirmedRetry(Long officeId, long invoiceId, long amount) {
    Subscription subscription = retryableSubscription(officeId);
    context.requirePaidRouteAvailable(subscription);
    if (!invoiceRepository
        .findBySubscriptionIdAndStatusIn(subscription.getId(), IN_PROGRESS)
        .isEmpty()) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    List<BillingInvoice> unpaid =
        invoiceRepository.findBySubscriptionIdAndStatusIn(subscription.getId(), UNPAID);
    if (unpaid.size() != 1) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    BillingInvoice invoice = unpaid.get(0);
    if (!officeId.equals(invoice.getOfficeId())
        || !"SUBSCRIPTION".equals(invoice.getInvoiceKind())
        || invoice.getId() != invoiceId
        || invoice.getAmount() != amount
        || invoiceIssuer.replacedByNewConsent(subscription, invoice)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (consentChecker.findValid(subscription.getId(), invoice.getAmount()).isEmpty()) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
  }

  private Subscription retryableSubscription(Long officeId) {
    Subscription subscription = lockedSubscription(officeId);
    Instant now = clock.instant();
    SubscriptionStatus current = subscription.getStatus();
    boolean pastDue =
        current == SubscriptionStatus.PAST_DUE_GRACE
            || current == SubscriptionStatus.PAST_DUE_RESTRICTED;
    boolean returnPeriod =
        current == SubscriptionStatus.ENDED
            && BillingPeriods.isInReturnPeriod(subscription.getEndedAt(), now)
            && !resubscriptions.replacesRetry(officeId);
    if (!pastDue && !returnPeriod) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return subscription;
  }

  private Subscription lockedSubscription(Long officeId) {
    Long subscriptionId =
        subscriptionRepository
            .findIdByOfficeId(officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    advisoryLock.lockForTransaction("billing:subscription:" + subscriptionId);
    return subscriptionRepository
        .findById(subscriptionId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private BillingInvoice prepareInvoice(
      Subscription subscription, boolean firstPayment, FirstPaymentRequest request) {
    if (queryRepository.chargeRefusedByUnapprovedOffice(subscription.getId())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    context.requirePaidRouteAvailable(subscription);
    if (!invoiceRepository
        .findBySubscriptionIdAndStatusIn(subscription.getId(), IN_PROGRESS)
        .isEmpty()) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    boolean hasKey =
        customerRepository
            .findByOfficeId(subscription.getOfficeId())
            .map(context::cardUsable)
            .orElse(false);
    if (!hasKey) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    Optional<ConfirmedFirstPayment> confirmed =
        firstPayment
            ? chargeService.confirmFirstPaymentTerms(subscription.getOfficeId(), request)
            : Optional.empty();
    List<BillingInvoice> unpaid =
        invoiceRepository.findBySubscriptionIdAndStatusIn(subscription.getId(), UNPAID);
    if ((firstPayment
            || subscription.getStatus() == SubscriptionStatus.ENDED
            || invoiceIssuer.missingPeriod(subscription, clock.instant()).isPresent())
        && heldOrders.onSubscription(subscription.getId())) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    if (confirmed.isPresent()) {
      if (chargeService.cardReplacedAfterPromotionConsent(confirmed.get())) {
        throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
      }
      cancelSupersededFirstPaymentInvoices(unpaid, confirmed.get());
    }
    unpaid.stream()
        .filter(invoice -> invoiceIssuer.replacedByNewConsent(subscription, invoice))
        .forEach(BillingInvoice::markCancelled);
    Optional<BillingInvoice> reusable =
        unpaid.stream()
            .filter(BillingInvoice::isUnpaid)
            .max(
                (first, second) ->
                    first.getBillingPeriodEnd().compareTo(second.getBillingPeriodEnd()));
    if (reusable.isPresent()) {
      if (consentChecker.findValid(subscription.getId(), reusable.get().getAmount()).isEmpty()) {
        throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
      }
      return reusable.get();
    }
    Instant now = clock.instant();
    InvoiceIssuer.IssuePeriod period = invoiceIssuer.issuePeriod(subscription, now);
    return invoiceIssuer
        .issue(subscription, period.startsAt(), period.endsAt(), now)
        .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED));
  }

  private void cancelSupersededFirstPaymentInvoices(
      List<BillingInvoice> unpaid, ConfirmedFirstPayment terms) {
    for (BillingInvoice invoice : unpaid) {
      if ("SUBSCRIPTION".equals(invoice.getInvoiceKind())
          && chargeService.replacesFirstPaymentInvoice(terms, invoice)) {
        invoice.markCancelled();
      }
    }
  }

  private SubscriptionStateResponse respond(Long officeId, ChargeOutcome outcome) {
    if (outcome.invoiceStatus() == InvoiceStatus.FAILED) {
      throw new BusinessException(ErrorCode.PAYMENT_FAILED);
    }
    return state(officeId, outcome);
  }

  private SubscriptionStateResponse state(Long officeId, ChargeOutcome outcome) {
    Subscription subscription = context.requireSubscription(officeId);
    Instant now = clock.instant();
    Optional<Instant> cancellation =
        queryRepository.findActiveCancellationEffectiveAt(subscription.getId());
    boolean inReturn =
        subscription.getStatus() == SubscriptionStatus.ENDED
            && BillingPeriods.isInReturnPeriod(subscription.getEndedAt(), now);
    return new SubscriptionStateResponse(
        subscription.getStatus().name(),
        context.displayPlan(subscription).name(),
        subscription.getStatus() == SubscriptionStatus.TRIAL
            ? toDisplayOffset(subscription.getTrialEndsAt())
            : null,
        toDisplayOffset(subscription.getCurrentPeriodEnd()),
        toDisplayOffset(subscription.getPastDueSince()),
        toDisplayOffset(cancellation.orElse(null)),
        queryRepository.outstandingAmount(officeId),
        inReturn,
        inReturn
            ? toDisplayOffset(BillingPeriods.returnPeriodEnd(subscription.getEndedAt()))
            : null,
        officeId,
        toDisplayOffset(subscription.getCreatedAt()),
        toDisplayOffset(subscription.getUpdatedAt()),
        subscription.getVersion(),
        subscription.getId(),
        outcome.invoiceId(),
        outcome.invoiceStatus().name());
  }
}
