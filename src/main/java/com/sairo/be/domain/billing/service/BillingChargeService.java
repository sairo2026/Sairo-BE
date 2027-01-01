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
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.ChargeCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgAccess;
import com.sairo.be.global.port.PgEnvironment;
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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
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

  /** 토스 승인 요청 제한 시간(65초)을 넘겨도 결과를 반영하지 못한 시도는 프로세스가 중단된 것으로 본다. */
  static final Duration STALE_PROCESSING_AFTER = Duration.ofMinutes(15);

  private static final List<InvoiceStatus> IN_FLIGHT_INVOICE =
      List.of(InvoiceStatus.PROCESSING, InvoiceStatus.VERIFYING);

  static final Duration ORDER_RELEASE_AFTER = Duration.ofHours(1);

  static final Duration RELEASED_ORDER_RECHECK = Duration.ofHours(24);

  static final Duration ORDER_NOT_FOUND_CONFIRM_AFTER = Duration.ofHours(1);

  private static final Set<String> FAILED_ORDER_STATUSES = Set.of("ABORTED", "EXPIRED", "CANCELED");

  static final Duration SEND_WITHIN = Duration.ofSeconds(30);

  private static final Duration CLOSE_UNSENT_WITHIN = Duration.ofSeconds(10);

  private static final List<Duration> CLOSE_UNSENT_AGAIN_AFTER =
      List.of(
          Duration.ofMillis(200),
          Duration.ofMillis(500),
          Duration.ofSeconds(1),
          Duration.ofSeconds(2),
          Duration.ofSeconds(4));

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
  private final HeldChargeOrders heldOrders;
  private final Clock clock;
  private final RepeatedFailures recoveryFailures = new RepeatedFailures();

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
      HeldChargeOrders heldOrders,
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
    this.heldOrders = heldOrders;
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
      requireReleasedOrdersStillUnpaid(invoiceId, firstPayment || mode == ScheduledMode.FIRST);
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
    transactionTemplate.executeWithoutResult(status -> validateLockedSubscription.run());
    try (PaymentSendLock.Held held =
        paymentSendLock.hold(PaymentSendLock.billingInvoice(invoiceId))) {
      requireReleasedOrdersStillUnpaid(invoiceId, false);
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
    try {
      held.requireStillHeld();
    } catch (BusinessException e) {
      throw unsent(invoiceId, prepared, ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
    FinalCheck check = checkedBeforeSending(invoiceId, prepared);
    if (check.refusal() != null) {
      throw unsent(invoiceId, prepared, check.refusal());
    }
    Optional<ErrorCode> tooLate = tooLateToSend(invoiceId, check.limits());
    if (tooLate.isPresent()) {
      throw unsent(invoiceId, prepared, tooLate.get());
    }
    PaymentResult result;
    try {
      result =
          prepared
              .route()
              .gateway()
              .charge(
                  prepared.command(),
                  () ->
                      tooLateToSend(invoiceId, check.limits())
                          .ifPresent(
                              reason -> {
                                throw new NotSentInTime(reason);
                              }));
      if (prepared.route().provenance().conflictsWithReportedMerchant(result.merchantId())) {
        log.error(
            "결제 승인 응답의 상점이 청구 출처와 달라 확인 중으로 둡니다. invoiceId={} reason=merchant_mismatch", invoiceId);
        SecurityEventLog.of(SecurityEventLog.Type.PG_MERCHANT_MISMATCH).invoiceId(invoiceId).log();
        result = new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null);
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
    } catch (NotSentInTime e) {
      throw unsent(invoiceId, prepared, e.reason);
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
                status -> apply(invoiceId, prepared.attemptId(), finalResult)));
  }

  private FinalCheck checkedBeforeSending(Long invoiceId, Prepared prepared) {
    try {
      return transactionTemplate.execute(status -> finalCheck(invoiceId, prepared));
    } catch (BusinessException e) {
      log.warn("최종 확인에서 거절돼 승인 요청을 보내지 않습니다. invoiceId={} reason={}", invoiceId, e.getErrorCode());
      throw unsent(invoiceId, prepared, e);
    } catch (RuntimeException e) {
      log.error("최종 확인이 오류로 끝나 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId, e);
      throw unsent(invoiceId, prepared, ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
  }

  private static final class NotSentInTime extends RuntimeException {

    private final ErrorCode reason;

    private NotSentInTime(ErrorCode reason) {
      super(reason.name());
      this.reason = reason;
    }
  }

  private record FinalCheck(SendLimits limits, ErrorCode refusal) {

    static FinalCheck refused(ErrorCode refusal) {
      return new FinalCheck(null, refusal);
    }
  }

  private record SendLimits(
      Instant attemptedAt,
      Instant reconsentRequiredAt,
      Instant invoiceDayEndsAt,
      Instant firstPaymentDeadlineAt,
      Instant restartDayEndsAt) {}

  private Optional<ErrorCode> tooLateToSend(Long invoiceId, SendLimits limits) {
    Instant now = clock.instant();
    if (reached(limits.firstPaymentDeadlineAt(), now)) {
      log.warn("첫 할인 결제 기한이 지나 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId);
      return Optional.of(ErrorCode.FEATURE_NOT_OPEN);
    }
    if (reached(limits.invoiceDayEndsAt(), now)) {
      log.warn("첫 결제 청구서를 만든 날이 지나 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId);
      return Optional.of(ErrorCode.QUOTE_SUPERSEDED);
    }
    if (reached(limits.restartDayEndsAt(), now)) {
      log.warn("다시 시작하는 청구서를 만든 날이 지나 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId);
      return Optional.of(ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    if (reached(limits.attemptedAt().plus(SEND_WITHIN), now)) {
      log.warn("만든 지 오래된 결제 시도라 승인 요청을 보내지 않습니다. invoiceId={} reason=stale_attempt", invoiceId);
      return Optional.of(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
    if (reached(limits.reconsentRequiredAt(), now)) {
      log.warn("재동의가 필요한 약관이 시행돼 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId);
      return Optional.of(ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    return Optional.empty();
  }

  private static boolean reached(Instant limit, Instant now) {
    return limit != null && !now.isBefore(limit);
  }

  private SendLimits sendLimits(
      Subscription subscription,
      BillingChargeAttempt attempt,
      BillingInvoice invoice,
      Optional<ConfirmedFirstPayment> firstPayment) {
    return new SendLimits(
        attempt.getAttemptedAt(),
        consentChecker.nextReconsentRequiredAt(invoice).orElse(null),
        firstPayment
            .filter(ConfirmedFirstPayment::reissuable)
            .map(
                terms ->
                    TimeRules.endOfDisplayDayExclusive(
                        TimeRules.displayDate(invoice.getBillingPeriodStart())))
            .orElse(null),
        firstPayment
            .filter(ConfirmedFirstPayment::promotion)
            .flatMap(
                terms ->
                    queryRepository.launchPaidPromotionFirstPaymentDeadline(terms.contractId()))
            .orElse(null),
        consentChecker.restartDayEndsAt(subscription, invoice).orElse(null));
  }

  private FinalCheck finalCheck(Long invoiceId, Prepared prepared) {
    Long subscriptionId = lockSubscriptionOf(invoiceId);
    BillingChargeAttempt attempt = attemptRepository.findById(prepared.attemptId()).orElseThrow();
    if (attempt.getResult() != AttemptResult.PROCESSING) {
      log.warn("이미 회수된 결제 시도라 승인 요청을 보내지 않습니다. invoiceId={} reason=settled_attempt", invoiceId);
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    if (hasHeldOrder(invoiceId, subscriptionId, prepared.wholeSubscription())) {
      log.warn("보류한 결제가 있어 승인 요청을 보내지 않습니다. invoiceId={} reason=held_order", invoiceId);
      return FinalCheck.refused(ErrorCode.PAYMENT_VERIFYING);
    }
    if (heldOrders.anotherInquiryUnfinished(subscriptionId, attempt.getPgOrderId())) {
      log.warn(
          "다른 주문의 조회가 끝나지 않아 승인 요청을 보내지 않습니다. invoiceId={} reason=inquiry_unfinished", invoiceId);
      return FinalCheck.refused(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
    Subscription subscription = subscriptionRepository.findById(subscriptionId).orElseThrow();
    if (subscription.getStatus() == SubscriptionStatus.SUSPENDED
        || !Objects.equals(endedAt(subscription), prepared.before().endedAt())) {
      log.warn(
          "결제 시도를 만든 뒤 구독이 끝나거나 정지돼 승인 요청을 보내지 않습니다. invoiceId={} status={}",
          invoiceId,
          subscription.getStatus());
      return FinalCheck.refused(
          prepared.scheduled() ? ErrorCode.PAYMENT_VERIFYING : ErrorCode.INVALID_TRANSITION);
    }
    if (refusedByUnapprovedOffice(subscriptionId, prepared.scheduled())) {
      log.warn("사무소 인증이 승인 상태가 아니어서 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId);
      return FinalCheck.refused(ErrorCode.FEATURE_NOT_OPEN);
    }
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
    requireOfficeAllowed(invoice.getOfficeId(), prepared.mode());
    advisoryLock.lockForTransaction(BillingKeyService.lockKey(invoice.getOfficeId()));
    Optional<ConfirmedFirstPayment> firstPayment =
        prepared.firstPayment()
            ? requireFirstPaymentAllowed(subscriptionId, invoice, prepared.request(), true)
            : Optional.empty();
    requireConsentAfterLaunchTrial(subscriptionId, invoice);
    SendLimits limits = sendLimits(subscription, attempt, invoice, firstPayment);
    Optional<ErrorCode> refusal = consentChecker.chargeRefusal(subscription, invoice);
    if (refusal.isPresent()) {
      log.warn(
          "결제 시도를 만든 뒤 동의가 유효하지 않게 돼 승인 요청을 보내지 않습니다. invoiceId={} reason={}",
          invoiceId,
          refusal.get());
      return FinalCheck.refused(refusal.get());
    }
    boolean sameCard =
        customerRepository
            .findByOfficeId(invoice.getOfficeId())
            .map(BillingCustomer::getBillingKeyEncrypted)
            .filter(prepared.billingKeyEncrypted()::equals)
            .isPresent();
    if (!sameCard) {
      log.warn("결제 시도를 만든 뒤 카드가 바뀌거나 삭제돼 승인 요청을 보내지 않습니다. invoiceId={}", invoiceId);
      return FinalCheck.refused(
          prepared.scheduled() ? ErrorCode.PAYMENT_VERIFYING : ErrorCode.PAYMENT_METHOD_REQUIRED);
    }
    Optional<ErrorCode> tooLate = tooLateToSend(invoiceId, limits);
    if (tooLate.isPresent()) {
      return FinalCheck.refused(tooLate.get());
    }
    attempt.allowSending();
    return new FinalCheck(limits, null);
  }

  private BusinessException unsent(Long invoiceId, Prepared prepared, ErrorCode reason) {
    return unsent(invoiceId, prepared, new BusinessException(reason));
  }

  private BusinessException unsent(Long invoiceId, Prepared prepared, BusinessException reason) {
    return closeUnsent(invoiceId, prepared)
        ? reason
        : new BusinessException(ErrorCode.PAYMENT_VERIFYING);
  }

  private boolean closeUnsent(Long invoiceId, Prepared prepared) {
    Instant giveUpAt = Instant.now().plus(CLOSE_UNSENT_WITHIN);
    for (int failures = 0; ; failures++) {
      boolean again = failures > 0;
      try {
        return Boolean.TRUE.equals(
            transactionTemplate.execute(status -> markUnsent(invoiceId, prepared, again)));
      } catch (RuntimeException e) {
        if (!waitToCloseAgain(failures, giveUpAt)) {
          log.error("보내지 않은 결제 시도를 끝내지 못해 처리 중으로 둡니다. invoiceId={}", invoiceId, e);
          return false;
        }
        log.warn(
            "보내지 않은 결제 시도를 끝내지 못해 다시 시도합니다. invoiceId={} reason={}",
            invoiceId,
            e.getClass().getSimpleName());
      }
    }
  }

  private static boolean waitToCloseAgain(int failures, Instant giveUpAt) {
    if (failures >= CLOSE_UNSENT_AGAIN_AFTER.size()) {
      return false;
    }
    Duration wait = CLOSE_UNSENT_AGAIN_AFTER.get(failures);
    if (Instant.now().plus(wait).isAfter(giveUpAt)) {
      return false;
    }
    try {
      Thread.sleep(wait);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private boolean markUnsent(Long invoiceId, Prepared prepared, boolean again) {
    Long subscriptionId = lockSubscriptionOf(invoiceId);
    BillingChargeAttempt attempt = attemptRepository.findById(prepared.attemptId()).orElseThrow();
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
    if (again
        && attempt.getResult() == AttemptResult.FAILED
        && FailureCategories.NOT_SENT.equals(attempt.getFailureReason())) {
      return true;
    }
    if (attempt.getResult() != AttemptResult.PROCESSING
        || invoice.getStatus() != InvoiceStatus.PROCESSING) {
      return false;
    }
    return restoreUnsent(subscriptionId, invoice, attempt, prepared.before());
  }

  private boolean closeNeverSent(Long invoiceId, Instant threshold) {
    Optional<Long> subscriptionId = queryRepository.findInvoiceSubscriptionId(invoiceId);
    if (subscriptionId.isEmpty()) {
      return false;
    }
    advisoryLock.lockForTransaction("billing:subscription:" + subscriptionId.get());
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
    BillingChargeAttempt attempt =
        attemptRepository.findFirstByInvoiceIdOrderByAttemptNoDesc(invoiceId).orElse(null);
    if (attempt == null
        || !attempt.isInFlight()
        || !IN_FLIGHT_INVOICE.contains(invoice.getStatus())
        || attempt.getAttemptedAt().isAfter(threshold)) {
      return false;
    }
    Optional<BeforeSend> before = BeforeSend.read(attempt.getFailureReason());
    if (before.isEmpty()
        || !senderFinished(invoiceId)
        || !restoreUnsent(subscriptionId.get(), invoice, attempt, before.get())) {
      return false;
    }
    if (invoice.getStatus() == InvoiceStatus.FAILED
        && missedAgreedRetry(invoice, before.get().retryAt())) {
      invoice.returnUnsent(InvoiceStatus.FAILED, null);
    }
    return true;
  }

  private boolean missedAgreedRetry(BillingInvoice invoice, Instant retryAt) {
    return retryAt != null
        && !retryAt.isAfter(clock.instant())
        && consentChecker
            .findValid(invoice.getSubscriptionId(), invoice.getAmount())
            .filter(consent -> !consent.getRecordedAt().isAfter(retryAt))
            .isEmpty();
  }

  boolean awaitsUnsentRecovery(Long invoiceId) {
    return attemptRepository
        .findFirstByInvoiceIdOrderByAttemptNoDesc(invoiceId)
        .filter(BillingChargeAttempt::isInFlight)
        .map(BillingChargeAttempt::getFailureReason)
        .flatMap(BeforeSend::read)
        .isPresent();
  }

  private boolean restoreUnsent(
      Long subscriptionId,
      BillingInvoice invoice,
      BillingChargeAttempt attempt,
      BeforeSend before) {
    if (hasRecordedApproval(attempt)) {
      return false;
    }
    Instant now = clock.instant();
    heldOrders.closeOpen(attempt.getPgOrderId(), "결과를 모르는 결제로 보류했음", "승인 요청을 보내지 않은 기록 확인", now);
    attempt.markFailed(null, FailureCategories.NOT_SENT, now);
    Instant endedAt = endedAt(subscriptionRepository.findById(subscriptionId).orElseThrow());
    if (endedAt != null && !endedAt.equals(before.endedAt())) {
      invoice.markCancelled();
    } else {
      invoice.returnUnsent(before.invoiceStatus(), before.retryAt());
    }
    return true;
  }

  private static Instant endedAt(Subscription subscription) {
    return subscription.getStatus() == SubscriptionStatus.ENDED ? subscription.getEndedAt() : null;
  }

  private boolean startsNewCycle(Long subscriptionId, Long invoiceId) {
    Subscription subscription = subscriptionRepository.findById(subscriptionId).orElseThrow();
    Instant periodStart =
        invoiceRepository.findById(invoiceId).orElseThrow().getBillingPeriodStart();
    return subscription.getStatus() == SubscriptionStatus.ENDED
        || (periodStart != null && ConsentChecker.startsNewCycle(subscription, periodStart));
  }

  private boolean refusedByUnapprovedOffice(Long subscriptionId, boolean scheduled) {
    return queryRepository.chargeRefusedByUnapprovedOffice(subscriptionId)
        || (scheduled && queryRepository.chargeStoppedByUnapprovedOffice(subscriptionId));
  }

  private boolean hasHeldOrder(Long invoiceId, Long subscriptionId, boolean wholeSubscription) {
    return heldOrders.onInvoice(invoiceId)
        || (wholeSubscription && heldOrders.onSubscription(subscriptionId));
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
    } catch (HeldChargeOrders.InquirySuperseded e) {
      throw e;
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
    for (InvoiceStatus status : IN_FLIGHT_INVOICE) {
      for (BillingInvoice invoice : invoiceRepository.findByStatus(status)) {
        Long invoiceId = invoice.getId();
        try {
          if (Boolean.TRUE.equals(
              transactionTemplate.execute(tx -> closeNeverSent(invoiceId, threshold)))) {
            recovered++;
          }
          recoveryFailures.clear("unsent:" + invoiceId);
        } catch (RuntimeException e) {
          logRecoveryFailure("보내지 않은 결제 시도를 닫지 못했습니다.", "unsent:", invoiceId, e);
        }
      }
    }
    recordMissingHoldEntries();
    for (BillingInvoice invoice : invoiceRepository.findByStatus(InvoiceStatus.PROCESSING)) {
      Long invoiceId = invoice.getId();
      try {
        if (Boolean.TRUE.equals(
            transactionTemplate.execute(status -> markStaleAsVerifying(invoiceId, threshold)))) {
          recovered++;
        }
        recoveryFailures.clear("stale:" + invoiceId);
      } catch (RuntimeException e) {
        logRecoveryFailure("오래된 처리 중 결제를 보류로 넘기지 못했습니다.", "stale:", invoiceId, e);
      }
    }
    return recovered;
  }

  private void recordMissingHoldEntries() {
    for (HeldChargeOrders.Order order : heldOrders.all()) {
      if (order.entryId() == null) {
        try {
          transactionTemplate.executeWithoutResult(status -> recordMissingHoldEntry(order));
          recoveryFailures.clear("entry:" + order.invoiceId());
        } catch (RuntimeException e) {
          logRecoveryFailure("보류한 결제의 대사 기록을 채우지 못했습니다.", "entry:", order.invoiceId(), e);
        }
      }
    }
  }

  private void logRecoveryFailure(String message, String step, long invoiceId, RuntimeException e) {
    if (recoveryFailures.needsTrace(step + invoiceId, e, clock.instant())) {
      log.error("{} invoiceId={}", message, invoiceId, e);
    } else {
      log.error("{} invoiceId={} reason={}", message, invoiceId, RepeatedFailures.cause(e));
    }
  }

  private void recordMissingHoldEntry(HeldChargeOrders.Order order) {
    advisoryLock.lockForTransaction("billing:subscription:" + order.subscriptionId());
    if (heldOrders.byOrder(order.orderId()).isPresent() && !isMarkedNeverSent(order.attemptId())) {
      heldOrders.open(
          order.orderId(), order.invoiceId(), order.officeId(), order.amount(), clock.instant());
    }
  }

  private boolean isMarkedNeverSent(long attemptId) {
    return attemptRepository
        .findById(attemptId)
        .filter(BillingChargeAttempt::isInFlight)
        .map(BillingChargeAttempt::getFailureReason)
        .flatMap(BeforeSend::read)
        .isPresent();
  }

  private void hold(BillingInvoice invoice, BillingChargeAttempt attempt) {
    heldOrders.open(
        attempt.getPgOrderId(),
        invoice.getId(),
        invoice.getOfficeId(),
        invoice.getAmount(),
        clock.instant());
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
        || BeforeSend.read(attempt.getFailureReason()).isPresent()
        || !senderFinished(invoiceId)) {
      return false;
    }
    attempt.markVerifying(null);
    invoice.markVerifying();
    hold(invoice, attempt);
    return true;
  }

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
    return reconcile(invoiceId, inFlight.get());
  }

  public void reconcileHeldOrders() {
    for (HeldChargeOrders.Order order : heldOrders.all()) {
      checkingOne(order, () -> reconcile(order.invoiceId(), inFlight(order)));
    }
    for (HeldChargeOrders.Order order :
        heldOrders.releasedSince(clock.instant().minus(RELEASED_ORDER_RECHECK))) {
      if (!order.approvalRecorded()) {
        checkingOne(order, () -> recordApprovalOfReleased(order, null));
      }
    }
  }

  private static void checkingOne(HeldChargeOrders.Order order, Runnable check) {
    try {
      check.run();
    } catch (RuntimeException e) {
      log.warn("결제 결과 확인에 실패했습니다. invoiceId={}", order.invoiceId(), e);
    }
  }

  private <T> Optional<T> recordingUnlessSuperseded(
      Long invoiceId, InFlight order, Long amountSeen, Supplier<T> recording) {
    try {
      return Optional.ofNullable(recording.get());
    } catch (HeldChargeOrders.InquirySuperseded e) {
      log.warn("조회하는 사이 그 조회의 기록이 지워져 전액 취소됐는지 다시 확인합니다. invoiceId={}", invoiceId);
      holdUnlessCancelledInFull(invoiceId, order, amountSeen);
      return Optional.empty();
    }
  }

  private void holdUnlessCancelledInFull(Long invoiceId, InFlight order, Long amountSeen) {
    HeldChargeOrders.Inquiry inquiry = startInquiry(invoiceId, order.orderId());
    Cancellation cancellation = cancellationOf(order, "CANCELED");
    transactionTemplate.executeWithoutResult(
        status -> {
          lockSubscriptionOf(invoiceId);
          if (cancellation.inFull()) {
            heldOrders.inquiryFinishedWithEarlier(inquiry);
            return;
          }
          heldOrders.inquiryFinished(inquiry);
          keepForApprovalLeft(
              invoiceId,
              order.attemptId(),
              cancellation.amountLeft() > 0 ? Long.valueOf(cancellation.amountLeft()) : amountSeen);
        });
  }

  private Optional<ChargeOutcome> reconcile(Long invoiceId, InFlight order) {
    Instant askedAt = clock.instant();
    boolean sendingDone =
        Boolean.TRUE.equals(transactionTemplate.execute(status -> senderFinished(invoiceId)));
    HeldChargeOrders.Inquiry inquiry = startInquiry(invoiceId, order.orderId());
    PaymentResult result = inquire(order.orderId(), order.provenance(), order.expectedAmount());
    if (result.status() != PaymentStatus.SUCCEEDED) {
      ChargeOutcome closed = null;
      if (PaymentGateway.PARTIAL_CANCELED.equals(result.failureCode())) {
        holdPartlyCancelled(invoiceId, order, inquiry, result);
      } else if (sendingDone && confirmsNoApproval(order, result, askedAt)) {
        String code = result.failureCode();
        boolean cancelled = "CANCELED".equals(code);
        if (!cancelled) {
          heldOrders.inquiryFinished(inquiry, result);
        }
        Cancellation cancellation = cancellationOf(order, code);
        closed =
            recordingUnlessSuperseded(
                    invoiceId,
                    order,
                    cancellation.amountLeft(),
                    () ->
                        transactionTemplate.execute(
                            status -> {
                              if (cancelled) {
                                lockSubscriptionOf(invoiceId);
                                finishCancelled(inquiry, cancellation);
                              }
                              return cancellation.amountLeft() > 0
                                  ? keepForApprovalLeft(
                                      invoiceId, order.attemptId(), cancellation.amountLeft())
                                  : closeByInquiry(
                                      invoiceId,
                                      order.attemptId(),
                                      inquiry,
                                      code,
                                      cancellation.inFull());
                            }))
                .orElse(null);
      } else {
        heldOrders.inquiryFinished(inquiry, result);
      }
      if (closed == null) {
        log.warn(
            "주문 조회로도 결과가 확정되지 않아 보류를 유지합니다. invoiceId={} code={}", invoiceId, result.failureCode());
      }
      return Optional.ofNullable(closed);
    }
    return recordingUnlessSuperseded(
        invoiceId,
        order,
        order.expectedAmount(),
        () ->
            applyNoticingBenefitFailure(
                invoiceId,
                result,
                () ->
                    transactionTemplate.execute(
                        status -> {
                          lockSubscriptionOf(invoiceId);
                          if (!heldOrders.isSettledAsPaid(order.orderId())) {
                            heldOrders.requireUnfinished(inquiry);
                          }
                          ChargeOutcome outcome =
                              applyInquired(invoiceId, order.attemptId(), result);
                          heldOrders.inquiryFinished(inquiry, result);
                          return outcome;
                        })));
  }

  private HeldChargeOrders.Inquiry startInquiry(Long invoiceId, String orderId) {
    return transactionTemplate.execute(
        status -> {
          queryRepository
              .findInvoiceSubscriptionId(invoiceId)
              .ifPresent(id -> advisoryLock.lockForTransaction("billing:subscription:" + id));
          return heldOrders.inquiryStarted(orderId);
        });
  }

  private void finishCancelled(HeldChargeOrders.Inquiry inquiry, Cancellation cancellation) {
    if (cancellation.amountLeft() > 0) {
      heldOrders.requireUnfinished(inquiry);
    }
    if (cancellation.inFull()) {
      heldOrders.inquiryFinishedWithEarlier(inquiry);
    } else {
      heldOrders.inquiryFinished(inquiry);
    }
  }

  private boolean confirmsNoOrder(Instant attemptedAt, PgProvenance provenance, Instant askedAt) {
    return !askedAt.isBefore(attemptedAt.plus(SEND_WITHIN).plus(ORDER_NOT_FOUND_CONFIRM_AFTER))
        && isFromCurrentSource(paymentGatewayRouter, provenance);
  }

  private boolean confirmsNoApproval(InFlight order, PaymentResult result, Instant askedAt) {
    String code = result.failureCode();
    if (result.status() != PaymentStatus.FAILED
        || code == null
        || !isFromCurrentSource(paymentGatewayRouter, order.provenance())) {
      return false;
    }
    if (PaymentGateway.ORDER_NOT_FOUND.equals(code)) {
      return confirmsNoOrder(order.attemptedAt(), order.provenance(), askedAt);
    }
    return FAILED_ORDER_STATUSES.contains(code) || FailureCategories.isConfirmedDecline(code);
  }

  private record Cancellation(boolean inFull, long amountLeft) {

    static final Cancellation UNCONFIRMED = new Cancellation(false, 0);
  }

  private Cancellation cancellationOf(InFlight order, String code) {
    if (!"CANCELED".equals(code) && !PaymentGateway.PARTIAL_CANCELED.equals(code)) {
      return Cancellation.UNCONFIRMED;
    }
    try {
      TransactionSnapshot found = paymentGatewayRouter.lookup(order.orderId(), order.provenance());
      if (found.approvedAmount() == null || found.cancelledAmount() == null) {
        return Cancellation.UNCONFIRMED;
      }
      return new Cancellation(
          found.status() == PaymentStatus.SUCCEEDED
              && found.approvedAmount().equals(order.expectedAmount())
              && found.cancelledAmount().equals(order.expectedAmount()),
          found.approvedAmount() - found.cancelledAmount());
    } catch (RuntimeException e) {
      log.warn("취소된 주문의 금액을 조회하지 못했습니다. reason={}", e.getClass().getSimpleName());
      return Cancellation.UNCONFIRMED;
    }
  }

  private void holdPartlyCancelled(
      Long invoiceId, InFlight order, HeldChargeOrders.Inquiry inquiry, PaymentResult found) {
    Optional<HeldChargeOrders.OpenApproval> kept =
        recordingUnlessSuperseded(
            invoiceId,
            order,
            null,
            () ->
                transactionTemplate.execute(
                    status -> {
                      lockSubscriptionOf(invoiceId);
                      heldOrders.requireUnfinished(inquiry);
                      keepForApprovalLeft(invoiceId, order.attemptId(), null);
                      heldOrders.inquiryFinished(inquiry, found);
                      return heldOrders.latestOpenApproval(order.orderId()).orElse(null);
                    }));
    if (kept.isEmpty()) {
      return;
    }
    long amountLeft = cancellationOf(order, found.failureCode()).amountLeft();
    if (amountLeft > 0) {
      transactionTemplate.executeWithoutResult(
          status -> {
            lockSubscriptionOf(invoiceId);
            if (heldOrders.latestOpenApproval(order.orderId()).equals(kept)) {
              keepForApprovalLeft(invoiceId, order.attemptId(), amountLeft);
            }
          });
    }
  }

  private void holdPartlyCancelled(
      HeldChargeOrders.Order order, HeldChargeOrders.Inquiry inquiry, PaymentResult found) {
    holdPartlyCancelled(order.invoiceId(), inFlight(order), inquiry, found);
  }

  private Cancellation settleCancelled(
      HeldChargeOrders.Order order, HeldChargeOrders.Inquiry inquiry) {
    Cancellation cancellation = cancellationOf(inFlight(order), "CANCELED");
    recordingUnlessSuperseded(
        order.invoiceId(),
        inFlight(order),
        cancellation.amountLeft(),
        () ->
            transactionTemplate.execute(
                status -> {
                  lockSubscriptionOf(order.invoiceId());
                  finishCancelled(inquiry, cancellation);
                  return cancellation.amountLeft() > 0
                      ? keepForApprovalLeft(
                          order.invoiceId(), order.attemptId(), cancellation.amountLeft())
                      : null;
                }));
    return cancellation;
  }

  private static InFlight inFlight(HeldChargeOrders.Order order) {
    return new InFlight(
        order.attemptId(),
        order.orderId(),
        order.attemptedAt(),
        order.provenance(),
        order.amount());
  }

  private ChargeOutcome keepForApprovalLeft(Long invoiceId, Long attemptId, Long amountLeft) {
    lockSubscriptionOf(invoiceId);
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
    BillingChargeAttempt attempt = attemptRepository.findById(attemptId).orElseThrow();
    log.warn("취소된 주문에 승인액이 남아 있어 승인 기록을 남기고 보류합니다. invoiceId={}", invoiceId);
    heldOrders.approvalFound(
        attempt.getPgOrderId(),
        invoiceId,
        invoice.getOfficeId(),
        amountLeft,
        TimeRules.displayDate(clock.instant()));
    return null;
  }

  private ChargeOutcome closeByInquiry(
      Long invoiceId,
      Long attemptId,
      HeldChargeOrders.Inquiry inquiry,
      String code,
      boolean cancelledInFull) {
    lockSubscriptionOf(invoiceId);
    BillingChargeAttempt attempt = attemptRepository.findById(attemptId).orElseThrow();
    Optional<HeldChargeOrders.Order> held = heldOrders.byOrder(attempt.getPgOrderId());
    if ((!attempt.isInFlight() && held.isEmpty())
        || (!cancelledInFull
            && (isMarkedNeverSent(attemptId)
                || held.filter(HeldChargeOrders.Order::approvalRecorded).isPresent()))
        || !sendingTimePassed(attempt)
        || !senderFinished(invoiceId)) {
      return null;
    }
    List<Instant> stopped =
        PaymentGateway.ORDER_NOT_FOUND.equals(code)
            ? heldOrders.forgetStoppedInquiries(inquiry)
            : List.of();
    if (heldOrders.hasUnfinishedInquiry(attempt.getPgOrderId())) {
      return null;
    }
    log.warn(
        "주문 조회로 승인이 없거나 전액 취소됐음을 확인해 결제를 실패로 닫습니다. invoiceId={} code={} cancelledInFull={}",
        invoiceId,
        code,
        cancelledInFull);
    heldOrders.closeOpen(
        attempt.getPgOrderId(),
        cancelledInFull ? "승인된 결제가 전액 취소됨" : "승인 요청 결과를 바로 알 수 없었음",
        "주문 조회 결과 "
            + code
            + (cancelledInFull ? ". 승인액과 취소액이 모두 청구액과 같음. 승인 뒤 남은 금액 0원" : "")
            + (stopped.isEmpty() ? "" : ". 결과를 남기지 않은 조회의 시작 시각 " + stopped),
        clock.instant());
    if (attempt.isInFlight()) {
      return apply(
          invoiceId,
          attemptId,
          new PaymentResult(PaymentStatus.FAILED, null, FailureCategories.CLOSED_BY_INQUIRY),
          FailureCategories.from(code));
    }
    if (!FailureCategories.isConfirmedDecline(attempt.getFailureReason())) {
      attempt.markFailed(
          attempt.getFailureCategory(), FailureCategories.CLOSED_BY_INQUIRY, clock.instant());
    }
    InvoiceStatus status = invoiceRepository.findById(invoiceId).orElseThrow().getStatus();
    return new ChargeOutcome(status, attempt.getFailureCategory(), invoiceId);
  }

  private ChargeOutcome applyInquired(Long invoiceId, Long attemptId, PaymentResult result) {
    lockSubscriptionOf(invoiceId);
    BillingChargeAttempt attempt = attemptRepository.findById(attemptId).orElseThrow();
    if (attempt.isInFlight() && (!sendingTimePassed(attempt) || !senderFinished(invoiceId))) {
      if (result.status() == PaymentStatus.SUCCEEDED) {
        recordApproval(invoiceRepository.findById(invoiceId).orElseThrow(), attempt);
      }
      return null;
    }
    return apply(invoiceId, attemptId, result);
  }

  private void recordApproval(BillingInvoice invoice, BillingChargeAttempt attempt) {
    heldOrders.approvalFound(
        attempt.getPgOrderId(),
        invoice.getId(),
        invoice.getOfficeId(),
        invoice.getAmount(),
        TimeRules.displayDate(clock.instant()));
  }

  private PaymentResult inquire(String orderId, PgProvenance provenance, Long expectedAmount) {
    try {
      return paymentGatewayRouter.inquire(orderId, provenance, expectedAmount);
    } catch (RuntimeException e) {
      log.warn("결제대행사 주문 조회에 실패했습니다. reason={}", e.getClass().getSimpleName());
      return new PaymentResult(PaymentStatus.VERIFYING, null, null);
    }
  }

  private boolean sendingTimePassed(BillingChargeAttempt attempt) {
    return !clock
        .instant()
        .isBefore(attempt.getAttemptedAt().plus(PaymentSendLock.SEND_ENDS_WITHIN));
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

  boolean replacesFirstPaymentInvoice(ConfirmedFirstPayment terms, BillingInvoice invoice) {
    return !(matchesFirstPaymentInvoice(terms, invoice)
        && (!terms.reissuable()
            || (isOfTheCurrentPeriod(invoice) && isOnTheLatestConsent(invoice))));
  }

  private boolean isOfTheCurrentPeriod(BillingInvoice invoice) {
    Instant now = clock.instant();
    Instant start = invoice.getBillingPeriodStart();
    boolean sent =
        attemptRepository.findByInvoiceIdOrderByAttemptNoAsc(invoice.getId()).stream()
            .map(BillingChargeAttempt::getFailureReason)
            .anyMatch(
                reason ->
                    !FailureCategories.NOT_SENT.equals(reason)
                        && BeforeSend.read(reason).isEmpty());
    return TimeRules.displayDate(start).equals(TimeRules.displayDate(now))
        && (sent || start.isAfter(now.minus(UNSENT_INVOICE_REUSE)));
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

  boolean awaitsOrderDecision(BillingInvoice invoice) {
    return heldOrders.onInvoice(invoice.getId());
  }

  private void requireReleasedOrdersStillUnpaid(Long invoiceId, boolean firstPayment) {
    Long subscriptionId =
        queryRepository
            .findInvoiceSubscriptionId(invoiceId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    List<HeldChargeOrders.Order> released =
        firstPayment || startsNewCycle(subscriptionId, invoiceId)
            ? heldOrders.releasedOnSubscription(subscriptionId)
            : heldOrders.releasedOnInvoice(invoiceId);
    boolean approved = false;
    for (HeldChargeOrders.Order order : released) {
      PaymentStatus found = recordApprovalOfReleased(order, invoiceId);
      if (found == PaymentStatus.VERIFYING) {
        log.error("승인 없이 닫은 주문을 다시 확인하지 못해 새 결제를 보내지 않습니다. invoiceId={}", order.invoiceId());
        throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
      }
      if (found == PaymentStatus.SUCCEEDED) {
        approved = true;
      } else if (heldOrders.hasUnfinishedInquiry(order.orderId())) {
        log.error("승인 없이 닫은 주문의 조회가 끝나지 않아 새 결제를 보내지 않습니다. invoiceId={}", order.invoiceId());
        throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
      }
    }
    if (approved) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
  }

  private PaymentStatus recordApprovalOfReleased(
      HeldChargeOrders.Order order, Long heldForSending) {
    Instant askedAt = clock.instant();
    boolean sendingDone =
        Boolean.TRUE.equals(
            transactionTemplate.execute(status -> noOtherSender(order, heldForSending)));
    HeldChargeOrders.Inquiry inquiry = startInquiry(order.invoiceId(), order.orderId());
    PaymentResult found = inquire(order.orderId(), order.provenance(), order.amount());
    if (found.status() == PaymentStatus.SUCCEEDED) {
      log.error("승인 없이 닫은 주문의 승인을 찾아 새 결제를 막습니다. invoiceId={}", order.invoiceId());
      Optional<HeldChargeOrders.OpenApproval> kept = recordApproval(order, inquiry, found);
      try {
        transactionTemplate.executeWithoutResult(
            status -> {
              lockSubscriptionOf(order.invoiceId());
              if (kept.isPresent() && heldOrders.latestOpenApproval(order.orderId()).equals(kept)) {
                apply(order.invoiceId(), order.attemptId(), found);
              }
            });
      } catch (RuntimeException e) {
        log.error("해지 뒤 승인된 주문의 환불을 접수하지 못해 보류로 둡니다. invoiceId={}", order.invoiceId(), e);
      }
    } else if (PaymentGateway.PARTIAL_CANCELED.equals(found.failureCode())) {
      log.error("승인 없이 닫은 주문이 일부만 취소돼 새 결제를 막습니다. invoiceId={}", order.invoiceId());
      holdPartlyCancelled(order, inquiry, found);
    } else if ("CANCELED".equals(found.failureCode())) {
      if (settleCancelled(order, inquiry).amountLeft() > 0) {
        log.error("승인 없이 닫은 주문에 승인액이 남아 있어 새 결제를 막습니다. invoiceId={}", order.invoiceId());
        return PaymentStatus.VERIFYING;
      }
    } else {
      heldOrders.inquiryFinished(inquiry, found);
      if (sendingDone
          && PaymentGateway.ORDER_NOT_FOUND.equals(found.failureCode())
          && confirmsNoOrder(order.attemptedAt(), order.provenance(), askedAt)) {
        transactionTemplate.executeWithoutResult(
            status -> {
              advisoryLock.lockForTransaction("billing:subscription:" + order.subscriptionId());
              if (!heldOrders.hasOpenApproval(order.orderId())
                  && noOtherSender(order, heldForSending)) {
                heldOrders.forgetStoppedInquiries(inquiry);
              }
            });
      }
    }
    return found.status();
  }

  private boolean noOtherSender(HeldChargeOrders.Order order, Long heldForSending) {
    return Objects.equals(order.invoiceId(), heldForSending) || senderFinished(order.invoiceId());
  }

  private boolean refundsAfterCancellation(
      Long subscriptionId, BillingInvoice invoice, BillingChargeAttempt attempt, Instant now) {
    return invoice.getPaidAt() == null
        && (invoice.isUnpaid() || invoice.getStatus() == InvoiceStatus.CANCELLED)
        && queryRepository.cancelledSince(subscriptionId, attempt.getAttemptedAt(), now);
  }

  private void receiveRefundOfClosedAttempt(
      BillingInvoice invoice, BillingChargeAttempt attempt, PaymentResult result, Instant now) {
    heldOrders.closeOpen(attempt.getPgOrderId(), "실패로 닫은 결제의 승인이 해지 뒤 확인됨", "승인 확인. 전액 환불 접수", now);
    attempt.markSuccess(result.paymentKey(), result.receiptUrl(), now);
    invoice.markPaid(now);
    lateApprovalRefunds.requestIfMissing(invoice, attempt.getId(), now);
  }

  private Optional<HeldChargeOrders.OpenApproval> recordApproval(
      HeldChargeOrders.Order order, HeldChargeOrders.Inquiry inquiry, PaymentResult found) {
    return recordingUnlessSuperseded(
        order.invoiceId(),
        inFlight(order),
        order.amount(),
        () ->
            transactionTemplate.execute(
                status -> {
                  advisoryLock.lockForTransaction("billing:subscription:" + order.subscriptionId());
                  heldOrders.requireUnfinished(inquiry);
                  heldOrders.approvalFound(
                      order.orderId(),
                      order.invoiceId(),
                      order.officeId(),
                      order.amount(),
                      TimeRules.displayDate(clock.instant()));
                  heldOrders.inquiryFinished(inquiry, found);
                  return heldOrders.latestOpenApproval(order.orderId()).orElse(null);
                }));
  }

  public void requireNoAutomaticCharge(HeldChargeOrders.Order order) {
    advisoryLock.lockForTransaction("billing:subscription:" + order.subscriptionId());
    if (heldOrders.automaticChargeMayFollow(order.subscriptionId())) {
      throw notReleasable(
          "AUTOMATIC_CHARGE_MAY_FOLLOW", "해소하면 자동 결제로 이어질 수 있는 구독입니다. 결제 전이거나 종료된 구독만 해소할 수 있습니다.");
    }
  }

  public void requireReleasable(HeldChargeOrders.Order order) {
    if (clock.instant().isBefore(order.attemptedAt().plus(SEND_WITHIN).plus(ORDER_RELEASE_AFTER))) {
      throw notReleasable("TOO_SOON", "마지막 전송 뒤 1시간이 지나야 해소할 수 있습니다.");
    }
    if (!isFromCurrentSource(paymentGatewayRouter, order.provenance())) {
      throw notReleasable("SOURCE_CHANGED", "결제를 보낸 상점이나 자격 증명이 지금 설정과 다릅니다. 보낸 상점에서 확인해야 합니다.");
    }
    HeldChargeOrders.Inquiry inquiry = startInquiry(order.invoiceId(), order.orderId());
    PaymentResult found = inquire(order.orderId(), order.provenance(), order.amount());
    if (found.status() == PaymentStatus.SUCCEEDED) {
      recordApproval(order, inquiry, found);
      throw notReleasable("APPROVAL_FOUND", "결제대행사에 승인 기록이 있습니다.");
    }
    if (PaymentGateway.PARTIAL_CANCELED.equals(found.failureCode())) {
      holdPartlyCancelled(order, inquiry, found);
    } else if ("CANCELED".equals(found.failureCode())) {
      if (settleCancelled(order, inquiry).amountLeft() > 0) {
        throw notReleasable("APPROVAL_FOUND", "결제대행사에 승인 기록이 있습니다.");
      }
    } else {
      heldOrders.inquiryFinished(inquiry, found);
    }
    if (found.status() == PaymentStatus.VERIFYING
        || (order.approvalRecorded() && !"CANCELED".equals(found.failureCode()))) {
      throw notReleasable("LOOKUP_UNDETERMINED", "결제대행사 조회 결과를 확인하지 못했습니다.");
    }
  }

  static boolean isFromCurrentSource(PaymentGatewayRouter router, PgProvenance provenance) {
    PgRoute route = router.forRecorded(provenance, PgAccess.READ);
    return route.isUsable() && !route.isLegacyRead() && route.provenance().equals(provenance);
  }

  private static BusinessException notReleasable(String reason, String reasonText) {
    log.warn("보류한 결제의 해소를 거절합니다. reason={}", reason);
    return BusinessException.withDetails(
        ErrorCode.PAYMENT_VERIFYING, Map.of("reason", reason, "reasonText", reasonText));
  }

  public String release(HeldChargeOrders.Order checked, List<Long> checkedEntries) {
    advisoryLock.lockForTransaction("billing:subscription:" + checked.subscriptionId());
    if (heldOrders.byOrder(checked.orderId()).isEmpty()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (!heldOrders.openEntryIds(checked.orderId()).equals(checkedEntries)) {
      throw notReleasable("ENTRIES_CHANGED", "조회하는 사이 대사 항목이 바뀌었습니다. 다시 조회해 주세요.");
    }
    if (heldOrders.hasUnfinishedInquiry(checked.orderId())
        || heldOrders.hasUnfinishedReconciliation()) {
      throw notReleasable(
          "INQUIRY_UNFINISHED", "결과를 남기지 않은 결제대행사 조회가 있습니다. 그 조회가 끝나거나 결제대행사 결과가 확정돼야 해소할 수 있습니다.");
    }
    BillingChargeAttempt attempt = attemptRepository.findById(checked.attemptId()).orElseThrow();
    if (!senderFinished(checked.invoiceId())) {
      throw notReleasable("SENDING", "결제를 보내는 작업이 아직 끝나지 않았습니다.");
    }
    if (!attempt.isInFlight()) {
      String before = attempt.getFailureReason();
      attempt.markFailed(
          attempt.getFailureCategory(), FailureCategories.RELEASED_BY_OPERATOR, clock.instant());
      attemptRepository.saveAndFlush(attempt);
      return before;
    }
    apply(
        checked.invoiceId(),
        checked.attemptId(),
        new PaymentResult(PaymentStatus.FAILED, null, FailureCategories.RELEASED_BY_OPERATOR));
    return null;
  }

  private void requireFirstPaymentStillAllowed(
      Long subscriptionId, BillingInvoice invoice, Optional<ConfirmedFirstPayment> confirmed) {
    if (confirmed.filter(ConfirmedFirstPayment::general).isPresent()
        && !context.generalFirstPaidOpenFor(invoice.getOfficeId())) {
      throw GeneralFirstPaidAccess.notOpen(context, invoice.getOfficeId());
    }
    if (confirmed.filter(ConfirmedFirstPayment::promotion).isPresent()
        && !context.launchPaidPromotionOpenFor(invoice.getOfficeId())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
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

  private void requireOfficeAllowed(Long officeId, ScheduledMode mode) {
    advisoryLock.lockSharedForTransaction(LiveBillingOpenings.LOCK_PREFIX + officeId);
    advisoryLock.lockSharedForTransaction(InternalTestOffices.LOCK_PREFIX + officeId);
    if (mode == ScheduledMode.NONE) {
      liveChargingGuard.requireOfficeAllowed(officeId);
      context.requireOfficeNotRevoked(officeId);
    } else {
      liveChargingGuard.requireScheduledChargeAllowed(officeId, mode == ScheduledMode.FIRST);
      internalTestOffices.requireAutomaticBillingAllowed(officeId);
    }
  }

  private Optional<ConfirmedFirstPayment> requireFirstPaymentAllowed(
      Long subscriptionId, BillingInvoice invoice, FirstPaymentRequest request, boolean payable) {
    if (queryRepository.hasFlatRateContract(invoice.getOfficeId())
        && !queryRepository.flatRateChargeOpen(invoice.getOfficeId())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    var confirmed = confirmFirstPaymentTerms(invoice.getOfficeId(), request);
    requireFirstPaymentStillAllowed(subscriptionId, invoice, confirmed);
    if (confirmed
        .filter(terms -> payable && replacesFirstPaymentInvoice(terms, invoice))
        .isPresent()) {
      throw new BusinessException(ErrorCode.QUOTE_SUPERSEDED);
    }
    return confirmed;
  }

  private void requireConsentAfterLaunchTrial(Long subscriptionId, BillingInvoice invoice) {
    if (queryRepository.hasLaunchTrialEntitlement(subscriptionId)
        && !queryRepository.isFlatRatePaidConsent(invoice.getPurchaseConsentId())) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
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
    requireOfficeAllowed(invoice.getOfficeId(), mode);
    if (refusedByUnapprovedOffice(subscriptionId, mode != ScheduledMode.NONE)) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    Subscription subscription = subscriptionRepository.findById(subscriptionId).orElseThrow();
    if (subscription.getStatus() == SubscriptionStatus.SUSPENDED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    advisoryLock.lockForTransaction(BillingKeyService.lockKey(invoice.getOfficeId()));
    boolean wholeSubscription =
        firstPayment
            || mode == ScheduledMode.FIRST
            || subscription.getStatus() == SubscriptionStatus.ENDED;
    if (hasHeldOrder(invoiceId, subscriptionId, wholeSubscription)) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    if (firstPayment) {
      requireFirstPaymentAllowed(subscriptionId, invoice, request, invoice.isUnpaid());
    }
    requireConsentAfterLaunchTrial(subscriptionId, invoice);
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
    Optional<ErrorCode> refusal = consentChecker.chargeRefusal(subscription, invoice);
    if (refusal.isPresent()) {
      throw new BusinessException(refusal.get());
    }
    requireSupportedPgAmount(invoice.getAmount());
    Optional<BillingChargeAttempt> last =
        attemptRepository.findFirstByInvoiceIdOrderByAttemptNoDesc(invoiceId);
    BillingCustomer customer =
        customerRepository
            .findByOfficeId(invoice.getOfficeId())
            .filter(context::cardUsable)
            .orElseThrow(() -> new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED));
    PgRoute route = chargeRoute(customer.billingKeyProvenance(), invoiceId);
    BeforeSend before =
        new BeforeSend(invoice.getStatus(), invoice.getNextRetryAt(), endedAt(subscription));
    BillingChargeAttempt order = newOrder(invoiceId, last, route.provenance());
    order.markNotSentYet(before.mark());
    BillingChargeAttempt attempt = attemptRepository.saveAndFlush(order);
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
            attempt.getIdempotencyKey()),
        wholeSubscription,
        mode,
        firstPayment,
        request,
        before,
        customer.getBillingKeyEncrypted());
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

  boolean canChargeRegisteredCard(Subscription subscription) {
    Long officeId = subscription.getOfficeId();
    try {
      liveChargingGuard.requireChargeAllowed(officeId);
      context.requireOfficeNotRevoked(officeId);
      context.requirePaidRouteAvailable(subscription);
    } catch (BusinessException e) {
      return false;
    }
    if (refusedByUnapprovedOffice(subscription.getId(), false)) {
      return false;
    }
    return customerRepository
        .findByOfficeId(officeId)
        .filter(context::cardUsable)
        .map(
            customer ->
                paymentGatewayRouter
                    .forRecorded(customer.billingKeyProvenance(), PgAccess.CHARGE)
                    .isUsable())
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

  static boolean isSupportedPgAmount(long amount) {
    return amount >= MIN_PG_CHARGE_AMOUNT;
  }

  static void requireSupportedPgAmount(long amount) {
    if (!isSupportedPgAmount(amount)) {
      throw new BusinessException(ErrorCode.BILLING_AMOUNT_UNSUPPORTED);
    }
  }

  static boolean usableApprovalTime(
      PgEnvironment environment, Instant attemptedAt, Instant approval, Instant resolvedAt) {
    // 격리 모의 결제기는 PG 시각이 없다. 실거래는 초 단위 응답의 정밀도만 허용한다.
    if (approval == null) {
      return environment == PgEnvironment.TEST;
    }
    return !approval.isBefore(attemptedAt.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
        && !approval.isAfter(resolvedAt);
  }

  private ChargeOutcome apply(Long invoiceId, Long attemptId, PaymentResult result) {
    return apply(invoiceId, attemptId, result, FailureCategories.from(result.failureCode()));
  }

  private ChargeOutcome apply(
      Long invoiceId, Long attemptId, PaymentResult result, FailureCategory failedAs) {
    Long subscriptionId = lockSubscriptionOf(invoiceId);
    BillingInvoice invoice = invoiceRepository.findById(invoiceId).orElseThrow();
    BillingChargeAttempt attempt = attemptRepository.findById(attemptId).orElseThrow();
    if (!attempt.isInFlight()) {
      if (result.status() == PaymentStatus.SUCCEEDED
          && attempt.getResult() == AttemptResult.FAILED) {
        Instant foundAt = clock.instant();
        if (refundsAfterCancellation(subscriptionId, invoice, attempt, foundAt)) {
          receiveRefundOfClosedAttempt(invoice, attempt, result, foundAt);
        } else {
          log.error("실패로 닫은 결제의 승인이 늦게 확인돼 보류합니다. invoiceId={}", invoiceId);
          recordApproval(invoice, attempt);
        }
      }
      // 같은 시도를 다른 작업자가 이미 확정했다. 다시 반영하면 안내와 구독 기간이 중복된다.
      return new ChargeOutcome(invoice.getStatus(), null, invoiceId);
    }
    if (result.status() == PaymentStatus.FAILED
        && !closesWithoutApproval(result)
        && (attempt.getResult() == AttemptResult.VERIFYING || hasRecordedApproval(attempt))) {
      log.error(
          "보류했거나 승인이 확인된 결제에 거절 응답이 와 보류를 유지합니다. invoiceId={} code={}",
          invoiceId,
          result.failureCode());
      return apply(
          invoiceId,
          attemptId,
          new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null));
    }
    Subscription subscription = subscriptionRepository.findById(subscriptionId).orElseThrow();
    Instant now = clock.instant();
    boolean firstPromotion =
        result.status() == PaymentStatus.SUCCEEDED
            && launchPaidPromotionBenefits.awaitsFirstPayment(invoice);
    boolean firstGeneral =
        result.status() == PaymentStatus.SUCCEEDED
            && !firstPromotion
            && "SUBSCRIPTION".equals(invoice.getInvoiceKind())
            && subscription.getStatus() == SubscriptionStatus.PRE_PAYMENT
            && queryRepository.firstGeneralPayment(invoiceId);
    if ((firstPromotion || firstGeneral)
        && !usableApprovalTime(
            attempt.getPgEnvironment(), attempt.getAttemptedAt(), result.approvedAt(), now)) {
      // 거래는 승인됐으므로 새 결제를 만들지 않는다. 동일 주문 조회에서 시각을 검증해야 한다.
      recordApproval(invoice, attempt);
      return apply(
          invoiceId,
          attemptId,
          new PaymentResult(PaymentStatus.VERIFYING, result.paymentKey(), null));
    }
    FailureCategory category = null;
    boolean cancelled =
        result.status() != PaymentStatus.VERIFYING
            && queryRepository.cancelledSince(subscriptionId, attempt.getAttemptedAt(), now);
    if (result.status() != PaymentStatus.VERIFYING && !closesWithoutApproval(result)) {
      heldOrders.closeOpen(
          attempt.getPgOrderId(),
          "승인 요청 결과를 바로 알 수 없었음",
          result.status() == PaymentStatus.SUCCEEDED ? "승인 확인" : "확정 거절 " + result.failureCode(),
          now);
    }
    switch (result.status()) {
      case SUCCEEDED -> {
        attempt.markSuccess(result.paymentKey(), result.receiptUrl(), now);
        Instant firstApproval =
            (firstPromotion || firstGeneral) && result.approvedAt() != null
                ? result.approvedAt().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                : null;
        if (firstApproval == null) {
          invoice.markPaid(now);
        } else {
          invoice.markFirstPaid(firstApproval, BillingPeriods.boundary(firstApproval, 1));
        }
        // 사무소 종료도 같은 구독 잠금을 사용하므로 여기서 확정된 종료 여부를 읽는다.
        if (cancelled || queryRepository.isOfficeClosed(invoice.getOfficeId())) {
          // 종료한 사무소는 되살리지 않고, 승인된 결제는 같은 트랜잭션에서 전액 환불 접수로 이어 붙인다.
          // 접수에 실패하면 승인 반영도 함께 되돌아가 시도가 확인 중으로 남고, 기존 결제 결과 확인이 다시 반영한다.
          lateApprovalRefunds.requestIfMissing(invoice, attempt.getId(), now);
        } else {
          transitions.onPaid(subscription, invoice);
          // 출시 유료 프로모션 첫 할인 결제면 같은 트랜잭션에서 혜택 일정을 기록하고 무료 기간 끝까지 이용 기간을 늘린다.
          if (firstPromotion) {
            launchPaidPromotionBenefits.recordOnPaid(subscription, invoice, now, firstApproval);
          }
          if ("SUBSCRIPTION".equals(invoice.getInvoiceKind())) {
            attemptRepository.flush();
            queryRepository.recordStoppedRenewalIncident(subscriptionId, now);
            notifyPaid(subscription, invoice);
          }
        }
      }
      case FAILED -> {
        boolean stopped = queryRepository.chargeStoppedByUnapprovedOffice(subscriptionId);
        category = failedAs;
        attempt.markFailed(category, result.failureCode(), now);
        invoice.markFailed(null);
        boolean wasTrial = subscription.getStatus() == SubscriptionStatus.TRIAL;
        if (!stopped && !cancelled) {
          transitions.onFailed(subscription, invoice, now);
        }
        if (wasTrial && subscription.getStatus() == SubscriptionStatus.ENDED) {
          noticeDispatcher.trialEndedPaymentFailed(
              invoice.getOfficeId(),
              BillingPeriods.returnPeriodEnd(subscription.getEndedAt()),
              FailureCategories.label(category));
        }
        if (cancelled) {
          invoice.markCancelled();
        } else if (transitions.isPastDue(subscription)) {
          int sentNo =
              attempt.getAttemptNo()
                  - attemptRepository.countByInvoiceIdAndFailureReason(
                      invoiceId, FailureCategories.NOT_SENT);
          invoice.markFailed(FailureCategories.nextRetryAt(invoice.getDueAt(), sentNo, category));
          if (sentNo == 1 && !stopped) {
            noticeDispatcher.paymentFailed(
                invoice.getOfficeId(), invoice.getAmount(), FailureCategories.label(category));
          }
        }
      }
      case VERIFYING -> {
        boolean newlyVerifying = invoice.getStatus() != InvoiceStatus.VERIFYING;
        attempt.markVerifying(result.paymentKey());
        invoice.markVerifying();
        hold(invoice, attempt);
        if (newlyVerifying && "SUBSCRIPTION".equals(invoice.getInvoiceKind())) {
          notifyPending(invoice);
        }
      }
    }
    subscription.markEventRecorded(now);
    return new ChargeOutcome(invoice.getStatus(), category, invoiceId);
  }

  private static boolean closesWithoutApproval(PaymentResult result) {
    return result.failureCode() != null
        && FailureCategories.recheckedAfterClosing().contains(result.failureCode());
  }

  private boolean hasRecordedApproval(BillingChargeAttempt attempt) {
    return heldOrders
        .byOrder(attempt.getPgOrderId())
        .filter(HeldChargeOrders.Order::approvalRecorded)
        .isPresent();
  }

  private void notifyPaid(Subscription subscription, BillingInvoice invoice) {
    try {
      noticeDispatcher.paymentSucceeded(
          invoice.getOfficeId(),
          subscription.getId(),
          invoice.getId(),
          invoice.getAmount(),
          invoice.paidPeriodStart(),
          invoice.paidPeriodEnd());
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

  private record Prepared(
      Long attemptId,
      PgRoute route,
      ChargeCommand command,
      boolean wholeSubscription,
      ScheduledMode mode,
      boolean firstPayment,
      FirstPaymentRequest request,
      BeforeSend before,
      String billingKeyEncrypted) {

    boolean scheduled() {
      return mode != ScheduledMode.NONE;
    }
  }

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
