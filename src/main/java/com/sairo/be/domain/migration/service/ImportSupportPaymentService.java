package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.billing.service.InternalTestOffices;
import com.sairo.be.domain.billing.service.LiveBillingOpenings;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.migration.dto.request.ImportSupportPaymentConfirmRequest;
import com.sairo.be.domain.migration.dto.response.ImportSupportPaymentConfirmResponse;
import com.sairo.be.domain.migration.entity.ImportSupportRequest;
import com.sairo.be.domain.migration.entity.ImportSupportStatus;
import com.sairo.be.domain.migration.mapper.ImportSupportMapper;
import com.sairo.be.domain.migration.repository.ImportSupportPaymentRepository;
import com.sairo.be.domain.migration.repository.ImportSupportPaymentRepository.Attempt;
import com.sairo.be.domain.migration.repository.ImportSupportRequestRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.ConfirmCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.PgRoute;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PaymentSendLock;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Slf4j
@Profile("!migrate")
@Service
public class ImportSupportPaymentService {

  static final Duration ORDER_NOT_FOUND_CONFIRM_AFTER = Duration.ofHours(1);
  static final Duration SEND_WITHIN = Duration.ofSeconds(30);
  private static final Duration SETTLE_BUDGET = Duration.ofMinutes(3);
  private static final int PG_KEY_MAX = 200;
  private static final PaymentResult UNKNOWN =
      new PaymentResult(PaymentStatus.VERIFYING, null, null);

  private final ImportSupportRequestRepository requestRepository;
  private final ImportSupportPaymentRepository payments;
  private final PaymentGatewayRouter paymentGatewayRouter;
  private final LiveChargingGuard liveChargingGuard;
  private final AdvisoryLock advisoryLock;
  private final PaymentSendLock paymentSendLock;
  private final TransactionTemplate transactions;
  private final Clock clock;
  private final boolean paymentEnabled;
  private volatile long settledUpTo;

  public ImportSupportPaymentService(
      ImportSupportRequestRepository requestRepository,
      ImportSupportPaymentRepository payments,
      PaymentGatewayRouter paymentGatewayRouter,
      LiveChargingGuard liveChargingGuard,
      AdvisoryLock advisoryLock,
      PaymentSendLock paymentSendLock,
      TransactionTemplate transactions,
      Clock clock,
      @Value("${sairo.migration.support-payment-enabled:false}") boolean paymentEnabled) {
    this.requestRepository = requestRepository;
    this.payments = payments;
    this.paymentGatewayRouter = paymentGatewayRouter;
    this.liveChargingGuard = liveChargingGuard;
    this.advisoryLock = advisoryLock;
    this.paymentSendLock = paymentSendLock;
    this.transactions = transactions;
    this.clock = clock;
    this.paymentEnabled = paymentEnabled;
  }

  private record Sending(Attempt attempt, PgRoute route) {}

  public ImportSupportPaymentConfirmResponse confirm(
      StaffPrincipal principal, Long requestId, JsonNode body) {
    if (!paymentEnabled) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    Long officeId = principal.officeId();
    liveChargingGuard.requireChargeAllowed(officeId);
    ImportSupportPaymentConfirmRequest command = ImportSupportRequestParser.paymentConfirm(body);
    Optional<Attempt> unsettled =
        transactions.execute(
            status -> {
              lockPayable(requestId, officeId, command);
              return payments.findRunning(requestId);
            });
    if (unsettled.isPresent()) {
      return respond(requestId, settle(unsettled.get()));
    }
    try (PaymentSendLock.Held held =
        paymentSendLock.hold(PaymentSendLock.importSupport(requestId))) {
      Sending sending = transactions.execute(status -> begin(requestId, officeId, command));
      return respond(requestId, send(held, sending, command));
    }
  }

  private Sending begin(Long requestId, Long officeId, ImportSupportPaymentConfirmRequest command) {
    lockPayable(requestId, officeId, command);
    if (payments.findRunning(requestId).isPresent()) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    PgRoute route = paymentGatewayRouter.forNewPayment();
    if (!route.isUsable()) {
      throw new BusinessException(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    }
    advisoryLock.lockSharedForTransaction(LiveBillingOpenings.LOCK_PREFIX + officeId);
    advisoryLock.lockSharedForTransaction(InternalTestOffices.LOCK_PREFIX + officeId);
    liveChargingGuard.requireChargeAllowed(officeId);
    Attempt attempt =
        payments
            .start(officeId, requestId, command.orderId(), route.provenance(), command.paymentKey())
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    return new Sending(attempt, route);
  }

  private PaymentStatus send(
      PaymentSendLock.Held held, Sending sending, ImportSupportPaymentConfirmRequest command) {
    held.requireStillHeld();
    if (!clock.instant().isBefore(sending.attempt().startedAt().plus(SEND_WITHIN))) {
      log.warn("만든 지 오래된 도입 지원 결제라 보내지 않습니다. requestId={}", sending.attempt().requestId());
      return PaymentStatus.VERIFYING;
    }
    PaymentResult result;
    try {
      result =
          sending
              .route()
              .gateway()
              .confirm(
                  new ConfirmCommand(command.paymentKey(), command.orderId(), command.amount()));
    } catch (RuntimeException e) {
      log.warn(
          "도입 지원 결제 승인 응답을 받지 못해 확인 중으로 둡니다. requestId={} reason={}",
          sending.attempt().requestId(),
          e.getClass().getSimpleName());
      return PaymentStatus.VERIFYING;
    }
    return apply(
        sending.attempt(), sending.route().provenance(), result, command.paymentKey(), false);
  }

  public int settleUnfinished() {
    Instant deadline = clock.instant().plus(SETTLE_BUDGET);
    int settled = 0;
    List<Attempt> page = payments.findRunningAfter(settledUpTo);
    while (!page.isEmpty()) {
      for (Attempt attempt : page) {
        if (!clock.instant().isBefore(deadline)) {
          return settled;
        }
        settledUpTo = attempt.id();
        if (settledQuietly(attempt)) {
          settled++;
        }
      }
      page = payments.findRunningAfter(settledUpTo);
    }
    settledUpTo = 0;
    return settled;
  }

  private boolean settledQuietly(Attempt attempt) {
    try {
      return settle(attempt) != PaymentStatus.VERIFYING;
    } catch (RuntimeException e) {
      log.warn("도입 지원 결제 결과 확인에 실패했습니다. requestId={}", attempt.requestId(), e);
      return false;
    }
  }

  private PaymentStatus settle(Attempt attempt) {
    Optional<PgProvenance> sentTo = paymentGatewayRouter.findProvenance(attempt::sentTo);
    if (sentTo.isEmpty()) {
      log.warn("도입 지원 결제를 보낸 상점과 지금 자격증명이 달라 확인 중으로 둡니다. requestId={}", attempt.requestId());
      return PaymentStatus.VERIFYING;
    }
    PaymentResult result = inquire(attempt, sentTo.get());
    return apply(attempt, sentTo.get(), result, result.paymentKey(), true);
  }

  private PaymentResult inquire(Attempt attempt, PgProvenance provenance) {
    try {
      return paymentGatewayRouter.inquire(attempt.orderId(), provenance, attempt.amount());
    } catch (RuntimeException e) {
      log.warn(
          "도입 지원 결제의 주문 조회에 실패했습니다. requestId={} reason={}",
          attempt.requestId(),
          e.getClass().getSimpleName());
      return UNKNOWN;
    }
  }

  private PaymentStatus apply(
      Attempt attempt,
      PgProvenance sentTo,
      PaymentResult result,
      String sentKey,
      boolean inquired) {
    if (inquired
        && clock.instant().isBefore(attempt.startedAt().plus(PaymentSendLock.SEND_ENDS_WITHIN))) {
      return PaymentStatus.VERIFYING;
    }
    if (result.status() == PaymentStatus.FAILED
        && (PaymentGateway.ORDER_NOT_FOUND.equals(result.failureCode())
            || !attempt.sentWith(result.paymentKey()))
        && clock.instant().isBefore(attempt.startedAt().plus(ORDER_NOT_FOUND_CONFIRM_AFTER))) {
      return PaymentStatus.VERIFYING;
    }
    String paymentKey = result.paymentKey() == null ? sentKey : result.paymentKey();
    PgProvenance provenance = sentTo.withReportedMerchant(result.merchantId());
    if (result.status() == PaymentStatus.VERIFYING
        || (result.status() == PaymentStatus.SUCCEEDED
            && (provenance == null || paymentKey == null))) {
      return PaymentStatus.VERIFYING;
    }
    return transactions.execute(
        status -> {
          ImportSupportRequest request =
              requestRepository.findForUpdateById(attempt.requestId()).orElseThrow();
          if (inquired
              && !advisoryLock.tryLockForTransaction(
                  PaymentSendLock.importSupport(attempt.requestId()))) {
            return PaymentStatus.VERIFYING;
          }
          if (result.status() == PaymentStatus.FAILED) {
            return payments.finish(attempt, "FAILED", ErrorCode.PAYMENT_FAILED.name())
                ? PaymentStatus.FAILED
                : recorded(request);
          }
          if (!payments.finish(attempt, "SUCCESS", null)) {
            if (request.getPaidAt() == null) {
              log.error("이미 닫힌 도입 지원 결제에 승인 결과가 왔습니다. requestId={}", attempt.requestId());
            }
            return recorded(request);
          }
          if (request.getStatus() == ImportSupportStatus.ACCEPTED) {
            request.markPaid(
                paymentKey.length() > PG_KEY_MAX ? paymentKey.substring(0, PG_KEY_MAX) : paymentKey,
                clock.instant().truncatedTo(ChronoUnit.MICROS),
                provenance);
            requestRepository.saveAndFlush(request);
          }
          return PaymentStatus.SUCCEEDED;
        });
  }

  private static PaymentStatus recorded(ImportSupportRequest request) {
    return request.getPaidAt() == null ? PaymentStatus.VERIFYING : PaymentStatus.SUCCEEDED;
  }

  private ImportSupportPaymentConfirmResponse respond(Long requestId, PaymentStatus status) {
    return switch (status) {
      case FAILED -> throw new BusinessException(ErrorCode.PAYMENT_FAILED);
      case VERIFYING -> throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
      case SUCCEEDED ->
          ImportSupportMapper.toPaymentConfirm(requestRepository.findById(requestId).orElseThrow());
    };
  }

  private void lockPayable(
      Long requestId, Long officeId, ImportSupportPaymentConfirmRequest command) {
    ImportSupportRequest request =
        requestRepository
            .findForUpdate(requestId, officeId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (request.getStatus() != ImportSupportStatus.ACCEPTED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireSameOrder(request, command);
  }

  private static void requireSameOrder(
      ImportSupportRequest request, ImportSupportPaymentConfirmRequest command) {
    List<FieldErrorItem> errors = new ArrayList<>();
    if (!command.orderId().equals(request.getPaymentOrderId())) {
      errors.add(
          new FieldErrorItem("orderId", FieldErrorCode.INVALID_VALUE, "견적 수락 때 받은 주문 ID와 다릅니다."));
    }
    if (request.getPaymentAmount() == null || command.amount() != request.getPaymentAmount()) {
      errors.add(
          new FieldErrorItem("amount", FieldErrorCode.INVALID_VALUE, "견적 수락 때 정한 결제 금액과 다릅니다."));
    }
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }
  }
}
