package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.entity.AttemptResult;
import com.sairo.be.domain.billing.entity.BillingChargeAttempt;
import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.FailureCategory;
import com.sairo.be.domain.billing.entity.InvoiceStatus;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionStatus;
import com.sairo.be.domain.billing.repository.BillingChargeAttemptRepository;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.FlatRateTerms;
import com.sairo.be.domain.billing.repository.BillingQueryRepository.LaunchPaidPromotionTerms;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.ChargeCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgAccess;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.PgRoute;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PaymentSendLock;
import com.sairo.be.global.support.SecurityEventLog;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.TokenGenerator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class BillingChargeService {

  private static final String ORDER_NAME = "사이로 구독 이용료";

  /** 토스페이먼츠 자동결제 승인 API는 0원 승인을 지원하지 않고 100원 이상을 안내한다. */
  static final long MIN_PG_CHARGE_AMOUNT = 100;

  static final Duration UNSENT_INVOICE_REUSE = Duration.ofMinutes(1);

  static final Duration UNDECIDED_INVOICE_REUSE = Duration.ofDays(1);

  static final String CHARGE_REFUSED_NOT_FOUND = "CHARGE_NOT_FOUND";

  /** 토스 승인 요청 제한 시간(65초)을 넘겨도 결과를 반영하지 못한 시도는 프로세스가 중단된 것으로 본다. */
  static final Duration STALE_PROCESSING_AFTER = Duration.ofMinutes(15);

  /**
   * 결과를 모르는 승인 요청 뒤 주문 조회가 404여도 이 시간 동안은 실패로 확정하지 않는다. 토스가 늦게 승인하면 새 주문으로 다시 청구해 두 번 승인될 수 있기
   * 때문이다. 첫 자동 재시도 간격과 같다.
   */
  static final Duration ORDER_NOT_FOUND_CONFIRM_AFTER = Duration.ofHours(1);

  static final Duration SEND_WITHIN = Duration.ofSeconds(30);

  private final BillingInvoiceRepository invoiceRepository;
  private final BillingChargeAttemptRepository attemptRepository;
  private final SubscriptionRepository subscriptionRepository;
  private final BillingCustomerRepository customerRepository;
  private final BillingQueryRepository queryRepository;
  private final BillingContextService context;
  private final ConsentChecker consentChecker;
  private final PaymentGatewayRouter paymentGatewayRouter;
  private final TextCipher billingKeyCipher;
  private final TokenGenerator tokenGenerator;
  private final AdvisoryLock advisoryLock;
  private final SubscriptionTransitions transitions;
  private final TransactionTemplate transactionTemplate;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final LiveChargingGuard liveChargingGuard;
  private final LateApprovalRefunds lateApprovalRefunds;
  private final LaunchPaidPromotionBenefits launchPaidPromotionBenefits;
  private final InternalTestOffices internalTestOffices;
  private final PaymentSendLock paymentSendLock;
  private final Clock clock;

  public BillingChargeService(
      BillingInvoiceRepository invoiceRepository,
      BillingChargeAttemptRepository attemptRepository,
      SubscriptionRepository subscriptionRepository,
      BillingCustomerRepository customerRepository,
      BillingQueryRepository queryRepository,
      BillingContextService context,
      ConsentChecker consentChecker,
      PaymentGatewayRouter paymentGatewayRouter,
      @Qualifier("billingKeyCipher") TextCipher billingKeyCipher,
      TokenGenerator tokenGenerator,
      AdvisoryLock advisoryLock,
      SubscriptionTransitions transitions,
      TransactionTemplate transactionTemplate,
      BillingNoticeDispatcher noticeDispatcher,
      LiveChargingGuard liveChargingGuard,
      LateApprovalRefunds lateApprovalRefunds,
      LaunchPaidPromotionBenefits launchPaidPromotionBenefits,
      InternalTestOffices internalTestOffices,
      PaymentSendLock paymentSendLock,
      Clock clock) {
    this.invoiceRepository = invoiceRepository;
    this.attemptRepository = attemptRepository;
    this.subscriptionRepository = subscriptionRepository;
    this.customerRepository = customerRepository;
    this.queryRepository = queryRepository;
    this.context = context;
    this.consentChecker = consentChecker;
    this.paymentGatewayRouter = paymentGatewayRouter;
    this.billingKeyCipher = billingKeyCipher;
    this.tokenGenerator = tokenGenerator;
    this.advisoryLock = advisoryLock;
    this.transitions = transitions;
    this.transactionTemplate = transactionTemplate;
    this.noticeDispatcher = noticeDispatcher;
    this.liveChargingGuard = liveChargingGuard;
    this.lateApprovalRefunds = lateApprovalRefunds;
    this.launchPaidPromotionBenefits = launchPaidPromotionBenefits;
    this.internalTestOffices = internalTestOffices;
    this.paymentSendLock = paymentSendLock;
    this.clock = clock;
  }

  public ChargeOutcome charge(Long invoiceId) {
    return charge(invoiceId, false, null, ScheduledMode.NONE, null);
  }

  public ChargeOutcome chargeScheduledRenewal(Long invoiceId) {
    return charge(invoiceId, false, null, ScheduledMode.RENEWAL, null);
  }

  public ChargeOutcome chargeScheduledRetry(Long invoiceId, Instant selectedRetryAt) {
    return charge(invoiceId, false, null, ScheduledMode.RENEWAL, selectedRetryAt);
  }

  public ChargeOutcome chargeScheduledFirst(Long invoiceId) {
    return charge(invoiceId, false, null, ScheduledMode.FIRST, null);
  }

  public ChargeOutcome chargeFirstPayment(Long invoiceId, FirstPaymentRequest request) {
    return charge(invoiceId, true, request, ScheduledMode.NONE, null);
  }

  private enum ScheduledMode {
    NONE,
    RENEWAL,
    FIRST
  }

  private ChargeOutcome charge(
      Long invoiceId,
      boolean firstPayment,
      FirstPaymentRequest request,
      ScheduledMode mode,
      Instant selectedRetryAt) {
    liveChargingGuard.requireChargeAllowed();
    try (PaymentSendLock.Held held = holdSending(invoiceId, mode)) {
      Prepared prepared =
          transactionTemplate.execute(
              status -> prepare(invoiceId, firstPayment, request, mode, selectedRetryAt));
      return sendAndApply(held, invoiceId, prepared);
    }
  }

  private PaymentSendLock.Held holdSending(Long invoiceId, ScheduledMode mode) {
    try {
      return paymentSendLock.hold(PaymentSendLock.billingInvoice(invoiceId));
    } catch (BusinessException e) {
      if (mode != ScheduledMode.NONE && e.getErrorCode() == ErrorCode.PAYMENT_VERIFYING) {
        throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
      }
      throw e;
    }
  }

  ChargeOutcome chargeConfirmedRetry(Long invoiceId, Runnable validateLockedSubscription) {
    liveChargingGuard.requireChargeAllowed();
    try (PaymentSendLock.Held held =
        paymentSendLock.hold(PaymentSendLock.billingInvoice(invoiceId))) {
      Prepared prepared =
          transactionTemplate.execute(
              status -> {
                // The office-scoped subscription lock must cover both confirmation and attempt
                // creation.
                validateLockedSubscription.run();
                return prepare(invoiceId, false, null, ScheduledMode.NONE, null);
              });
      return sendAndApply(held, invoiceId, prepared);
    }
  }

  private ChargeOutcome sendAndApply(PaymentSendLock.Held held, Long invoiceId, Prepared prepared) {
    Instant attemptedAt =
        transactionTemplate.execute(status -> requireUnsettled(invoiceId, prepared.attemptId()));
    held.requireStillHeld();
    if (!clock.instant().isBefore(attemptedAt.plus(SEND_WITHIN))) {
      log.warn("만든 지 오래된 결제 시도라 승인 요청을 보내지 않습니다. invoiceId={} reason=stale_attempt", invoiceId);
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    PaymentResult result;
    try {
      result = prepared.route().gateway().charge(prepared.command());
      if (prepared.route().provenance().conflictsWithReportedMerchant(result.merchantId())) {
        log.error(
            "결제 승인 응답의 상점이 청구 출처와 달라 확인 중으로 둡니다. invoiceId={} reason=merchant_mismatch", invoiceId);
        SecurityEventLog.of(SecurityEventLog.Type.PG_MERCHANT_MISMATCH).invoiceId(invoiceId).log();
        result = new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null);
      }
      if (result.status() == PaymentStatus.FAILED
          && PaymentGateway.ORDER_NOT_FOUND.equals(result.failureCode())) {
        result =
            new PaymentResult(PaymentStatus.FAILED, result.paymentKey(), CHARGE_REFUSED_NOT_FOUND);
      }
      if (result.status() == PaymentStatus.FAILED
          && !FailureCategories.isConfirmedDecline(result.failureCode())) {
        log.warn(
            "승인 요청의 실패 사유가 확정 거절이 아니어서 주문 조회로 확정합니다. invoiceId={} code={}",
            invoiceId,
            result.failureCode());
        result = new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null);
      }
      if (result.status() == PaymentStatus.VERIFYING) {
        log.warn("결제 승인 결과가 확정되지 않아 확인 중으로 둡니다. invoiceId={} reason=pg_undetermined", invoiceId);
      }
    } catch (RuntimeException e) {
      log.warn(
          "결제 승인 응답을 받지 못해 확인 중으로 둡니다. invoiceId={} reason={}",
          invoiceId,
          e.getClass().getSimpleName());
      result = new PaymentResult(PaymentStatus.VERIFYING, null, null);
    }
    PaymentResult finalResult = result;
    return applyNoticingBenefitFailure(
        invoiceId,
        finalResult,
        () ->
            transactionTemplate.execute(
                status -> apply(invoiceId, prepared.attemptId(), attemptedAt, finalResult)));
  }

  private Instant requireUnsettled(Long invoiceId, Long attemptId) {
    lockSubscriptionOf(invoiceId);
    BillingChargeAttempt attempt = attemptRepository.findById(attemptId).orElseThrow();
    if (attempt.getResult() != AttemptResult.PROCESSING) {
      log.warn("이미 회수된 결제 시도라 승인 요청을 보내지 않습니다. invoiceId={} reason=settled_attempt", invoiceId);
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    return attempt.getAttemptedAt();
  }

  private Long lockSubscriptionOf(Long invoiceId) {
    Long subscriptionId =
        queryRepository
            .findInvoiceSubscriptionId(invoiceId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    advisoryLock.lockForTransaction("billing:subscription:" + subscriptionId);
    return subscriptionId;
  }

  /**
   * 승인된 결제의 반영이 실패하면 반영 전체가 되돌아가 청구서는 처리 중으로 남고 기존 복구·결과 확인이 다시 반영한다. 그 결제가 출시 유료 프로모션 첫 할인 결제이면 혜택
   * 기록 실패를 별도로 남겨 운영 경보가 알리게 한다. 원래 오류는 그대로 던진다.
   */
  private ChargeOutcome applyNoticingBenefitFailure(
      Long invoiceId, PaymentResult result, Supplier<ChargeOutcome> applying) {
    try {
      return applying.get();
    } catch (RuntimeException e) {
      if (result.status() == PaymentStatus.SUCCEEDED) {
        launchPaidPromotionBenefits.recordFailureIfPromotion(invoiceId, e);
      }
      throw e;
    }
  }

  /**
   * 청구서를 처리 중으로 저장한 뒤 토스 호출이나 결과 반영 전에 프로세스가 중단되면 청구서가 처리 중으로 남는다. 시도에 주문 ID가 이미 저장돼 있으므로 오래된 처리 중
   * 시도를 확인 중으로 바꿔 기존 결제 결과 확인이 토스 조회로 승인·실패를 확정하게 한다. 확정되기 전에는 새 주문을 만들지 않는다.
   */
  public int recoverStaleProcessing(Instant now) {
    Instant threshold = now.minus(STALE_PROCESSING_AFTER);
    int recovered = 0;
    for (BillingInvoice invoice : invoiceRepository.findByStatus(InvoiceStatus.PROCESSING)) {
      Long invoiceId = invoice.getId();
      if (Boolean.TRUE.equals(
          transactionTemplate.execute(status -> markStaleAsVerifying(invoiceId, threshold)))) {
        recovered++;
      }
    }
    return recovered;
  }

  private boolean markStaleAsVerifying(Long invoiceId, Instant threshold) {
    Optional<Long> subscriptionId = queryRepository.findInvoiceSubscriptionId(invoiceId);
    if (subscriptionId.isEmpty()) {
      return false;
    }
    advisoryLock.lockForTransaction("billing:subscription:" + subscriptionId.get());
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElse(null);
    if (invoice == null || invoice.getStatus() != InvoiceStatus.PROCESSING) {
      return false;
    }
    BillingChargeAttempt attempt =
        attemptRepository.findFirstByInvoiceIdOrderByAttemptNoDesc(invoiceId).orElse(null);
    if (attempt == null
        || attempt.getResult() != AttemptResult.PROCESSING
        || attempt.getAttemptedAt().isAfter(threshold)
        || !senderFinished(invoiceId)) {
      return false;
    }
    attempt.markVerifying(null);
    invoice.markVerifying();
    return true;
  }

  /**
   * 확인 중인 청구의 결과를 주문 조회로 확정한다. 주문 조회가 404이면 시도 뒤 {@link #ORDER_NOT_FOUND_CONFIRM_AFTER}가 지날 때까지 확인
   * 중으로 둔다. 확인 중인 청구서는 재시도·재결제 대상이 아니므로 늦은 승인과 새 주문이 겹치지 않는다.
   */
  public Optional<ChargeOutcome> reconcile(Long invoiceId) {
    Optional<InFlight> inFlight =
        transactionTemplate.execute(
            status ->
                attemptRepository
                    .findFirstByInvoiceIdOrderByAttemptNoDesc(invoiceId)
                    .filter(BillingChargeAttempt::isInFlight)
                    .map(
                        attempt ->
                            new InFlight(
                                attempt.getId(),
                                attempt.getPgOrderId(),
                                attempt.getAttemptedAt(),
                                attempt.provenance(),
                                invoiceRepository
                                    .findById(invoiceId)
                                    .map(BillingInvoice::getAmount)
                                    .orElse(null))));
    if (inFlight == null || inFlight.isEmpty()) {
      return Optional.empty();
    }
    PaymentResult result;
    try {
      result =
          paymentGatewayRouter.inquire(
              inFlight.get().orderId(),
              inFlight.get().provenance(),
              inFlight.get().expectedAmount());
    } catch (RuntimeException e) {
      log.warn(
          "확인 중 청구의 주문 조회에 실패했습니다. invoiceId={} reason={}",
          invoiceId,
          e.getClass().getSimpleName());
      return Optional.empty();
    }
    if (result.status() == PaymentStatus.VERIFYING) {
      return Optional.empty();
    }
    boolean orderNotFound =
        result.status() == PaymentStatus.FAILED
            && PaymentGateway.ORDER_NOT_FOUND.equals(result.failureCode());
    if (orderNotFound
        && clock
            .instant()
            .isBefore(inFlight.get().attemptedAt().plus(ORDER_NOT_FOUND_CONFIRM_AFTER))) {
      log.warn(
          "확인 중 청구의 주문이 아직 조회되지 않아 확인 중으로 둡니다. invoiceId={} reason=order_not_found", invoiceId);
      return Optional.empty();
    }
    return Optional.ofNullable(
        applyNoticingBenefitFailure(
            invoiceId,
            result,
            () ->
                transactionTemplate.execute(
                    status -> {
                      lockSubscriptionOf(invoiceId);
                      if (!sendingTimePassed(inFlight.get().attemptId())
                          || !senderFinished(invoiceId)) {
                        return null;
                      }
                      return apply(
                          invoiceId,
                          inFlight.get().attemptId(),
                          inFlight.get().attemptedAt(),
                          result);
                    })));
  }

  private boolean sendingTimePassed(Long attemptId) {
    Instant attemptedAt = attemptRepository.findById(attemptId).orElseThrow().getAttemptedAt();
    return !clock.instant().isBefore(attemptedAt.plus(PaymentSendLock.SEND_ENDS_WITHIN));
  }

  private boolean senderFinished(Long invoiceId) {
    if (advisoryLock.tryLockForTransaction(PaymentSendLock.billingInvoice(invoiceId))) {
      return true;
    }
    log.warn("결제를 보내는 작업자가 아직 끝나지 않아 확정을 미룹니다. invoiceId={}", invoiceId);
    return false;
  }

  Optional<ConfirmedFirstPayment> confirmFirstPaymentTerms(
      Long officeId, FirstPaymentRequest request) {
    Optional<FlatRateTerms> currentContract = queryRepository.findFlatRateTerms(officeId);
    if (currentContract.isEmpty() && request == null) {
      return Optional.empty();
    }
    FlatRateTerms terms =
        currentContract.orElseThrow(() -> new BusinessException(ErrorCode.QUOTE_SUPERSEDED));
    Optional<LaunchPaidPromotionTerms> firstPaymentPromotion =
        LaunchPaidPromotionService.KIND.equals(terms.kind())
            ? queryRepository
                .findLaunchPaidPromotionTerms(officeId)
                .filter(promotion -> !promotion.benefitRecorded())
            : Optional.empty();
    long expectedAmount =
        firstPaymentPromotion
            .map(LaunchPaidPromotionTerms::firstPaymentAmountWon)
            .orElse(terms.monthlyAmountWon());
    if (request == null
        || !terms.contractId().equals(request.contractId())
        || terms.priceRevision() != request.expectedPriceRevision()
        || expectedAmount != request.expectedAmountWon()) {
      throw new BusinessException(ErrorCode.QUOTE_SUPERSEDED);
    }
    return Optional.of(
        new ConfirmedFirstPayment(
            terms.contractId(),
            "GENERAL_FIRST_PAID".equals(terms.kind()),
            firstPaymentPromotion.isPresent(),
            expectedAmount,
            InvoiceIssuer.flatRatePriceVersion(terms, firstPaymentPromotion)));
  }

  record ConfirmedFirstPayment(
      java.util.UUID contractId,
      boolean general,
      boolean promotion,
      long amount,
      String priceVersion) {

    boolean reissuable() {
      return general || promotion;
    }
  }

  boolean cardReplacedAfterPromotionConsent(ConfirmedFirstPayment terms) {
    return terms.promotion()
        && queryRepository.cardRegisteredAfterLatestPaidConsent(terms.contractId());
  }

  record MissingOrders(Map<Long, Instant> closedAt) {

    static final MissingOrders NONE = new MissingOrders(Map.of());

    private boolean contains(BillingChargeAttempt attempt) {
      return attempt.getResult() == AttemptResult.FAILED
          && attempt.getResolvedAt() != null
          && attempt.getResolvedAt().equals(closedAt.get(attempt.getId()));
    }
  }

  boolean replacesFirstPaymentInvoice(
      ConfirmedFirstPayment terms, BillingInvoice invoice, MissingOrders missing) {
    boolean matches = matchesFirstPaymentInvoice(terms, invoice);
    if (matches && !terms.reissuable()) {
      return false;
    }
    List<BillingChargeAttempt> attempts =
        attemptRepository.findByInvoiceIdOrderByAttemptNoAsc(invoice.getId());
    boolean declined = attempts.stream().allMatch(BillingChargeService::declined);
    if (matches
        && attempts.stream().noneMatch(BillingChargeService::canceled)
        && isRecent(invoice, attempts.isEmpty(), declined)
        && isOnTheLatestConsent(invoice)) {
      return false;
    }
    if (!declined
        && !(attempts.stream().allMatch(attempt -> declined(attempt) || missing.contains(attempt))
            && senderFinished(invoice.getId()))) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    return true;
  }

  static boolean declined(BillingChargeAttempt attempt) {
    return attempt.getResult() == AttemptResult.FAILED
        && FailureCategories.isConfirmedDecline(attempt.getFailureReason());
  }

  static boolean canceled(BillingChargeAttempt attempt) {
    return attempt.getResult() == AttemptResult.FAILED
        && FailureCategories.ORDER_CANCELED.equals(attempt.getFailureReason());
  }

  private boolean isRecent(BillingInvoice invoice, boolean unsent, boolean declined) {
    Instant now = clock.instant();
    Instant start = invoice.getBillingPeriodStart();
    if (!declined) {
      return start.isAfter(now.minus(UNDECIDED_INVOICE_REUSE));
    }
    return TimeRules.displayDate(start).equals(TimeRules.displayDate(now))
        && (!unsent || start.isAfter(now.minus(UNSENT_INVOICE_REUSE)));
  }

  private boolean isOnTheLatestConsent(BillingInvoice invoice) {
    return consentChecker
        .findValid(invoice.getSubscriptionId(), invoice.getAmount())
        .filter(consent -> consent.getId().equals(invoice.getPurchaseConsentId()))
        .isPresent();
  }

  boolean matchesFirstPaymentInvoice(ConfirmedFirstPayment terms, BillingInvoice invoice) {
    return "SUBSCRIPTION".equals(invoice.getInvoiceKind())
        && terms.amount() == invoice.getAmount()
        && terms.priceVersion().equals(invoice.getPriceVersion())
        && queryRepository.isPaidConsentForContract(
            invoice.getPurchaseConsentId(), terms.contractId());
  }

  private boolean isPayable(ConfirmedFirstPayment terms, BillingInvoice invoice) {
    return matchesFirstPaymentInvoice(terms, invoice)
        && (!terms.reissuable() || isOnTheLatestConsent(invoice));
  }

  private boolean onlyDeclined(Long invoiceId) {
    return attemptRepository.findByInvoiceIdOrderByAttemptNoAsc(invoiceId).stream()
        .allMatch(BillingChargeService::declined);
  }

  boolean awaitsOrderDecision(BillingInvoice invoice) {
    return queryRepository.hasUnresolvedGatewayPayment(invoice.getSubscriptionId(), invoice.getId())
        || isOrderOnHold(invoice)
        || attemptRepository
            .findFirstByInvoiceIdOrderByAttemptNoDesc(invoice.getId())
            .filter(attempt -> !isDecided(attempt))
            .isPresent();
  }

  private boolean isDecided(BillingChargeAttempt attempt) {
    return declined(attempt)
        || attempt.isOrderNotFound()
        || (canceled(attempt) && queryRepository.gatewayPaymentResolved(attempt.getPgOrderId()));
  }

  private void requireFirstPaymentStillAllowed(
      Long subscriptionId, BillingInvoice invoice, Optional<ConfirmedFirstPayment> confirmed) {
    if (confirmed.filter(ConfirmedFirstPayment::general).isPresent()
        && !context.generalFirstPaidOpenFor(invoice.getOfficeId())) {
      throw GeneralFirstPaidAccess.notOpen(context, invoice.getOfficeId());
    }
    if (confirmed.filter(this::cardReplacedAfterPromotionConsent).isPresent()) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    if (consentChecker
        .findValid(subscriptionId, invoice.getAmount())
        .filter(
            consent ->
                confirmed.isEmpty()
                    || queryRepository.flatRatePaidConsentChargeable(consent.getId()))
        .isEmpty()) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
  }

  private Prepared prepare(
      Long invoiceId,
      boolean firstPayment,
      FirstPaymentRequest request,
      ScheduledMode mode,
      Instant selectedRetryAt) {
    Long subscriptionId = lockSubscriptionOf(invoiceId);
    BillingInvoice invoice =
        invoiceRepository
            .findById(invoiceId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    advisoryLock.lockSharedForTransaction(LiveBillingOpenings.LOCK_PREFIX + invoice.getOfficeId());
    advisoryLock.lockSharedForTransaction(InternalTestOffices.LOCK_PREFIX + invoice.getOfficeId());
    if (mode == ScheduledMode.NONE) {
      liveChargingGuard.requireOfficeAllowed(invoice.getOfficeId());
    } else {
      liveChargingGuard.requireScheduledChargeAllowed(
          invoice.getOfficeId(), mode == ScheduledMode.FIRST);
      internalTestOffices.requireAutomaticBillingAllowed(invoice.getOfficeId());
    }
    advisoryLock.lockForTransaction(BillingKeyService.lockKey(invoice.getOfficeId()));
    if (firstPayment) {
      if (queryRepository.hasFlatRateContract(invoice.getOfficeId())
          && !queryRepository.flatRateChargeOpen(invoice.getOfficeId())) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      var confirmed = confirmFirstPaymentTerms(invoice.getOfficeId(), request);
      requireFirstPaymentStillAllowed(subscriptionId, invoice, confirmed);
      if (confirmed.isPresent() && !isPayable(confirmed.get(), invoice)) {
        throw new BusinessException(
            onlyDeclined(invoiceId) ? ErrorCode.QUOTE_SUPERSEDED : ErrorCode.PAYMENT_VERIFYING);
      }
    }
    if (queryRepository.hasLaunchTrialEntitlement(subscriptionId)
        && !queryRepository.isFlatRatePaidConsent(invoice.getPurchaseConsentId())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    if ("SUBSCRIPTION".equals(invoice.getInvoiceKind())
        && queryRepository.hasFlatRateContract(invoice.getOfficeId())
        && invoice.isUnpaid()
        && !queryRepository.latestConsentIsFlatRatePaid(subscriptionId)) {
      throw new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    if (invoice.getStatus() == InvoiceStatus.PROCESSING
        || invoice.getStatus() == InvoiceStatus.VERIFYING) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    if (!invoice.isUnpaid()
        || (selectedRetryAt != null && !selectedRetryAt.equals(invoice.getNextRetryAt()))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if ("SUBSCRIPTION".equals(invoice.getInvoiceKind())
        && queryRepository.launchRenewalInvoiceProofMissing(
            invoice.getOfficeId(),
            invoice.getBillingPeriodStart(),
            invoice.getPurchaseConsentId())) {
      throw new BusinessException(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    requireSupportedPgAmount(invoice.getAmount());
    Optional<BillingChargeAttempt> last =
        attemptRepository.findFirstByInvoiceIdOrderByAttemptNoDesc(invoiceId);
    if (awaitsOrderDecision(invoice)
        || (firstPayment && queryRepository.hasUnresolvedGatewayPayment(subscriptionId, null))) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    BillingCustomer customer =
        customerRepository
            .findByOfficeId(invoice.getOfficeId())
            .filter(BillingCustomer::hasBillingKey)
            .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED));
    PgRoute route = chargeRoute(customer.billingKeyProvenance(), invoiceId);
    BillingChargeAttempt attempt =
        attemptRepository.saveAndFlush(
            last.filter(BillingChargeAttempt::isOrderNotFound)
                .map(missing -> sameOrderAgain(missing, route.provenance(), customer))
                .orElseGet(() -> newOrder(invoiceId, last, route.provenance())));
    invoice.markProcessing();
    invoiceRepository.saveAndFlush(invoice);
    return new Prepared(
        attempt.getId(),
        route,
        new ChargeCommand(
            billingKeyCipher.decrypt(customer.getBillingKeyEncrypted()),
            customer.getTossCustomerKey(),
            attempt.getPgOrderId(),
            invoice.getAmount(),
            ORDER_NAME,
            attempt.getIdempotencyKey()));
  }

  private boolean isOrderOnHold(BillingInvoice invoice) {
    return attemptRepository
        .findFirstByInvoiceIdOrderByAttemptNoDesc(invoice.getId())
        .filter(BillingChargeAttempt::isOrderNotFound)
        .flatMap(
            missing ->
                customerRepository
                    .findByOfficeId(invoice.getOfficeId())
                    .filter(BillingCustomer::hasBillingKey)
                    .map(BillingCustomer::billingKeyProvenance)
                    .map(key -> paymentGatewayRouter.forRecorded(key, PgAccess.CHARGE))
                    .filter(PgRoute::isUsable)
                    .map(route -> !missing.provenance().equals(route.provenance())))
        .orElse(false);
  }

  private BillingChargeAttempt sameOrderAgain(
      BillingChargeAttempt missing, PgProvenance provenance, BillingCustomer customer) {
    if (!missing.provenance().equals(provenance)) {
      log.error(
          "주문 없음으로 닫힌 결제의 출처가 지금 자격증명과 달라 보내지 않습니다. invoiceId={} reason=order_on_hold",
          missing.getInvoiceId());
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    queryRepository.recordClosedRound(missing.getId());
    Instant registeredAt = customer.getBillingKeyRegisteredAt();
    if (registeredAt != null && registeredAt.isAfter(missing.getAttemptedAt())) {
      missing.resendWithNewKey(tokenGenerator.uuid(), clock.instant());
    } else {
      missing.resend(clock.instant());
    }
    return missing;
  }

  private BillingChargeAttempt newOrder(
      Long invoiceId, Optional<BillingChargeAttempt> last, PgProvenance provenance) {
    int attemptNo = last.map(attempt -> attempt.getAttemptNo() + 1).orElse(1);
    return BillingChargeAttempt.begin(
        invoiceId,
        attemptNo,
        "SAIRO-" + invoiceId + "-" + attemptNo + "-" + tokenGenerator.randomToken(16),
        tokenGenerator.uuid(),
        clock.instant(),
        provenance);
  }

  /**
   * 등록된 빌링키의 출처를 알 수 없거나 지금 자격증명과 맞지 않아 그 키로는 청구할 수 없고 카드를 다시 등록해야 하는지 본다. 키가 없거나 결제 시스템 설정 문제로 막힌
   * 경우는 해당하지 않는다.
   */
  public boolean requiresNewPaymentMethod(Long officeId) {
    return customerRepository
        .findByOfficeId(officeId)
        .filter(BillingCustomer::hasBillingKey)
        .map(
            customer ->
                paymentGatewayRouter
                    .forRecorded(customer.billingKeyProvenance(), PgAccess.CHARGE)
                    .needsNewPaymentMethod())
        .orElse(false);
  }

  private PgRoute chargeRoute(PgProvenance billingKeyProvenance, Long invoiceId) {
    PgRoute route = paymentGatewayRouter.forRecorded(billingKeyProvenance, PgAccess.CHARGE);
    if (route.isUsable()) {
      return route;
    }
    log.warn("빌링키 출처와 맞는 자격증명이 없어 청구하지 않습니다. invoiceId={} reason={}", invoiceId, route.decision());
    throw new BusinessException(
        route.needsNewPaymentMethod()
            ? ErrorCode.PAYMENT_METHOD_REQUIRED
            : ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
  }

  static void requireSupportedPgAmount(long amount) {
    if (amount < MIN_PG_CHARGE_AMOUNT) {
      throw new BusinessException(ErrorCode.BILLING_AMOUNT_UNSUPPORTED);
    }
  }

  private ChargeOutcome apply(
      Long invoiceId, Long attemptId, Instant sentAt, PaymentResult result) {
    Long subscriptionId = lockSubscriptionOf(invoiceId);
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
    BillingChargeAttempt attempt = attemptRepository.findById(attemptId).orElseThrow();
    boolean approvedLate = result.status() == PaymentStatus.SUCCEEDED && attempt.isOrderNotFound();
    if (approvedLate && !invoice.isUnpaid()) {
      log.error(
          "주문 없음으로 닫힌 결제가 늦게 승인됐지만 청구서에 반영할 수 없습니다. invoiceId={} reason=late_approval", invoiceId);
    }
    if (!attempt.isInFlight() && !(approvedLate && invoice.isUnpaid())) {
      // 같은 시도를 다른 작업자가 이미 확정했다. 다시 반영하면 안내와 구독 기간이 중복된다.
      return new ChargeOutcome(invoice.getStatus(), null, invoiceId);
    }
    if (result.status() != PaymentStatus.SUCCEEDED && !attempt.getAttemptedAt().equals(sentAt)) {
      log.warn("다시 보낸 주문의 이전 요청 결과라 반영하지 않습니다. invoiceId={}", invoiceId);
      return new ChargeOutcome(invoice.getStatus(), null, invoiceId);
    }
    Subscription subscription = subscriptionRepository.findById(subscriptionId).orElseThrow();
    Instant now = clock.instant();
    FailureCategory category = null;
    switch (result.status()) {
      case SUCCEEDED -> {
        attempt.markSuccess(result.paymentKey(), result.receiptUrl(), now);
        invoice.markPaid(now);
        // 사무소 종료도 같은 구독 잠금을 사용하므로 여기서 확정된 종료 여부를 읽는다.
        if (queryRepository.isOfficeClosed(invoice.getOfficeId())) {
          // 종료한 사무소는 되살리지 않고, 승인된 결제는 같은 트랜잭션에서 전액 환불 접수로 이어 붙인다.
          // 접수에 실패하면 승인 반영도 함께 되돌아가 시도가 확인 중으로 남고, 기존 결제 결과 확인이 다시 반영한다.
          lateApprovalRefunds.requestIfMissing(invoice, attempt.getId(), now);
        } else {
          transitions.onPaid(subscription, invoice);
          // 출시 유료 프로모션 첫 할인 결제면 같은 트랜잭션에서 혜택 일정을 기록하고 무료 기간 끝까지 이용 기간을 늘린다.
          launchPaidPromotionBenefits.recordOnPaid(subscription, invoice, now);
          if ("SUBSCRIPTION".equals(invoice.getInvoiceKind())) {
            notifyPaid(subscription, invoice);
          }
        }
      }
      case FAILED -> {
        category = FailureCategories.from(result.failureCode());
        attempt.markFailed(category, result.failureCode(), now);
        invoice.markFailed(null);
        boolean wasTrial = subscription.getStatus() == SubscriptionStatus.TRIAL;
        transitions.onFailed(subscription, invoice, now);
        if (wasTrial && subscription.getStatus() == SubscriptionStatus.ENDED) {
          noticeDispatcher.trialEndedPaymentFailed(
              invoice.getOfficeId(),
              BillingPeriods.returnPeriodEnd(subscription.getEndedAt()),
              FailureCategories.label(category));
        }
        if (transitions.isPastDue(subscription)) {
          invoice.markFailed(
              FailureCategories.nextRetryAt(invoice.getDueAt(), attempt.getAttemptNo(), category));
          if (attempt.getAttemptNo() == 1) {
            noticeDispatcher.paymentFailed(
                invoice.getOfficeId(), invoice.getAmount(), FailureCategories.label(category));
          }
        }
      }
      case VERIFYING -> {
        boolean newlyVerifying = invoice.getStatus() != InvoiceStatus.VERIFYING;
        attempt.markVerifying(result.paymentKey());
        invoice.markVerifying();
        if (newlyVerifying && "SUBSCRIPTION".equals(invoice.getInvoiceKind())) {
          notifyPending(invoice);
        }
      }
    }
    subscription.markEventRecorded(now);
    return new ChargeOutcome(invoice.getStatus(), category, invoiceId);
  }

  private void notifyPaid(Subscription subscription, BillingInvoice invoice) {
    try {
      noticeDispatcher.paymentSucceeded(
          invoice.getOfficeId(),
          subscription.getId(),
          invoice.getId(),
          invoice.getAmount(),
          invoice.getBillingPeriodStart(),
          invoice.getBillingPeriodEnd());
    } catch (IllegalArgumentException | IllegalStateException e) {
      log.error(
          "결제 성공 안내를 만들지 못했습니다. invoiceId={} reason={}",
          invoice.getId(),
          e.getClass().getSimpleName());
    }
  }

  private void notifyPending(BillingInvoice invoice) {
    try {
      noticeDispatcher.paymentResultPending(invoice.getOfficeId(), invoice.getAmount());
    } catch (IllegalArgumentException | IllegalStateException e) {
      log.error(
          "결제 확인 중 안내를 만들지 못했습니다. invoiceId={} reason={}",
          invoice.getId(),
          e.getClass().getSimpleName());
    }
  }

  private record Prepared(Long attemptId, PgRoute route, ChargeCommand command) {}

  private record InFlight(
      Long attemptId,
      String orderId,
      Instant attemptedAt,
      PgProvenance provenance,
      Long expectedAmount) {}

  public record ChargeOutcome(
      InvoiceStatus invoiceStatus, FailureCategory category, Long invoiceId) {

    public boolean isPaid() {
      return invoiceStatus == InvoiceStatus.PAID;
    }

    public boolean isVerifying() {
      return invoiceStatus == InvoiceStatus.VERIFYING;
    }
  }
}
