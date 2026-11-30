package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.AttemptResult;
import com.sairo.be.domain.billing.entity.BillingChargeAttempt;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.RefundReasonCode;
import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.entity.RefundStatus;
import com.sairo.be.domain.billing.mapper.BillingMapper;
import com.sairo.be.domain.billing.repository.BillingChargeAttemptRepository;
import com.sairo.be.domain.billing.repository.BillingInvoiceRepository;
import com.sairo.be.domain.billing.repository.RefundRequestRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.CancelCommand;
import com.sairo.be.global.port.PaymentGateway.CancelRecord;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TokenGenerator;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 운영자의 환불 검토와 PG 취소 실행이다. 청구서 단위 잠금으로 예약액과 PG 요청을 직렬화한다. PG 호출은 트랜잭션 밖에서 하고, 결과가 불확실하면 확인 중으로 둔다.
 * 확인 중 환불은 취소를 다시 보내지 않고 PG 결제 조회의 취소 내역으로 완료·실패를 확정한다. 같은 멱등키로 다시 보내면 PG가 첫 응답을 그대로 돌려주기 때문이다. 취소
 * 사유에는 환불마다 다른 참조를 넣어 조회한 취소 내역을 환불별로 가린다. 같은 청구서에 결과를 모르는 취소가 있으면 새 취소를 보내지 않는다.
 */
@Slf4j
@Profile("!migrate")
@Service
public class RefundProcessingService {

  static final String CANCEL_REASON = "사이로 구독 이용료 환불";

  /** 취소 사유 끝에 붙이는 환불 참조의 앞부분이다. 참조는 환불 ID와 이번 요청 멱등키 앞 8자로 만든다. */
  static final String REFERENCE_PREFIX = "[환불 R";

  /** 결과를 모르는 PG 취소가 남아 있는 상태다. 같은 청구서에 이 상태의 환불이 있으면 새 취소를 보내지 않는다. */
  static final List<RefundStatus> UNSETTLED =
      List.of(RefundStatus.PROCESSING, RefundStatus.VERIFYING);

  static final String ALREADY_CANCELED_CODE = "ALREADY_CANCELED";
  static final String NOT_CANCELLED_REASON = "결제대행사 조회 결과 취소 내역이 없습니다. 다시 열면 취소를 새로 요청할 수 있습니다.";

  /** 취소 요청 뒤 이 시간이 지나도 PG 조회에 취소가 없을 때만 취소되지 않았다고 확정한다. 늦게 반영되는 취소를 실패로 닫지 않기 위해서다. */
  static final Duration NOT_CANCELLED_CONFIRM_AFTER = Duration.ofMinutes(10);

  /**
   * 처리 중으로 이 시간이 지난 환불은 PG 응답을 받기 전에 서버가 멈춘 것으로 보고 확인 중으로 옮긴다. 같은 멱등키로 보낸 요청이므로 취소를 다시 보내지 않고 PG
   * 조회로 확정한다.
   */
  static final Duration STALE_PROCESSING_AFTER = Duration.ofMinutes(10);

  /**
   * 처리 중으로 바꾼 뒤 이 시간 안에만 PG 취소를 보낸다. 그 뒤에 재개된 요청은 보내지 않는다. 토스 연결·응답 제한(5초·15초)을 더해도 {@link
   * #STALE_PROCESSING_AFTER}보다 한참 앞서 끝나므로, 멈춘 처리 중 환불을 확인 중으로 옮겨 실패로 닫은 뒤 다시 열어 새 키로 보낸 취소와 겹치지
   * 않는다.
   */
  static final Duration SEND_DEADLINE = Duration.ofMinutes(2);

  private final RefundRequestRepository refundRepository;
  private final BillingInvoiceRepository invoiceRepository;
  private final BillingChargeAttemptRepository attemptRepository;
  private final PaymentGateway paymentGateway;
  private final TokenGenerator tokenGenerator;
  private final AdvisoryLock advisoryLock;
  private final TransactionTemplate transactionTemplate;
  private final BillingNoticeDispatcher noticeDispatcher;
  private final Clock clock;

  public RefundProcessingService(
      RefundRequestRepository refundRepository,
      BillingInvoiceRepository invoiceRepository,
      BillingChargeAttemptRepository attemptRepository,
      PaymentGateway paymentGateway,
      TokenGenerator tokenGenerator,
      AdvisoryLock advisoryLock,
      TransactionTemplate transactionTemplate,
      BillingNoticeDispatcher noticeDispatcher,
      Clock clock) {
    this.refundRepository = refundRepository;
    this.invoiceRepository = invoiceRepository;
    this.attemptRepository = attemptRepository;
    this.paymentGateway = paymentGateway;
    this.tokenGenerator = tokenGenerator;
    this.advisoryLock = advisoryLock;
    this.transactionTemplate = transactionTemplate;
    this.noticeDispatcher = noticeDispatcher;
    this.clock = clock;
  }

  /** 승인하면 권리액·예약액·환불 금액을 다시 산정해 고정한다. 환불할 금액이 없으면 409다. */
  @Transactional
  public RefundRequest review(long refundId, long operatorId, ReviewCommand command) {
    RefundRequest refund = lockedRefund(refundId);
    if (!refund.isAwaitingReview()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    if (command.amount() != null && !(command.approve() && acceptsOperatorAmount(refund))) {
      throw invalidAmount(
          FieldErrorCode.NOT_ALLOWED, "금액은 서비스 장애·승인 지연·정책 외 보상 환불을 승인할 때만 입력할 수 있습니다.");
    }
    if (!command.approve()) {
      refund.reject(operatorId, command.note(), now);
      RefundRequest rejected = refundRepository.saveAndFlush(refund);
      noticeDispatcher.refundRejected(rejected.getOfficeId(), command.note());
      return rejected;
    }
    if (refund.getReasonEventId() == null && command.reasonEventId() == null) {
      throw invalidEvent(FieldErrorCode.REQUIRED, "사유 사건 ID가 없는 신청은 승인할 때 사건 ID를 채워야 합니다.");
    }
    if (refund.getReasonEventId() != null
        && command.reasonEventId() != null
        && !refund.getReasonEventId().equals(command.reasonEventId())) {
      throw invalidEvent(FieldErrorCode.NOT_ALLOWED, "이미 정해진 사유 사건 ID는 바꿀 수 없습니다.");
    }
    if (refund.getReasonEventId() == null) {
      if (refundRepository
          .findByInvoiceIdAndReasonEventTypeAndReasonEventId(
              refund.getInvoiceId(), refund.getReasonEventType(), command.reasonEventId())
          .isPresent()) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      refund.fillReasonEvent(command.reasonEventId());
    }
    BillingInvoice invoice = invoiceRepository.findById(refund.getInvoiceId()).orElseThrow();
    long completed = refundRepository.sumCompleted(invoice.getId());
    long reserved = refundRepository.sumReserved(invoice.getId());
    long refundable = BillingMapper.refundableAmount(invoice, completed, reserved);
    long amount;
    if (refund.hasCalculation()) {
      amount = Math.max(0, Math.min(refund.getRefundAmount(), refundable));
      refund.adjustForApproval(reserved, amount);
    } else {
      long previous =
          refundRepository.sumCompletedByEventType(invoice.getId(), refund.getReasonEventType());
      long entitlement = entitlement(refund, invoice, now);
      amount = Math.max(0, Math.min(entitlement - previous, refundable));
      refund.fixCalculation(
          invoice.getAmount(), periodSeconds(invoice), entitlement, previous, reserved, amount);
    }
    if (amount <= 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (command.amount() != null) {
      if (command.amount() < 1 || command.amount() > amount) {
        throw invalidAmount(FieldErrorCode.OUT_OF_RANGE, "금액은 1원 이상이고 환불 가능 잔액 이하여야 합니다.");
      }
      refund.adjustForApproval(reserved, command.amount());
    }
    refund.approve(operatorId, now);
    RefundRequest approved = refundRepository.saveAndFlush(refund);
    noticeDispatcher.refundApproved(
        approved.getOfficeId(), approved.getRefundAmount(), calculationBasis(approved));
    return approved;
  }

  /** 실행 전 상태 검사다. 단계 재인증 검사보다 먼저 404를 가리기 위해 호출 쪽이 먼저 부른다. */
  @Transactional(readOnly = true)
  public RefundRequest find(long refundId) {
    return refundRepository
        .findById(refundId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  /** 승인된 환불의 PG 취소를 요청한다. 확인 중인 환불은 취소를 다시 보내지 않고 PG 조회로 확정한다. 정책 외 보상은 승인한 운영자가 실행할 수 없다. */
  public RefundRequest execute(long refundId, long operatorId) {
    Prepared prepared = transactionTemplate.execute(status -> prepare(refundId, operatorId));
    if (prepared.command() == null) {
      return confirmVerifying(refundId);
    }
    if (clock.instant().isAfter(prepared.requestedAt().plus(SEND_DEADLINE))) {
      log.warn(
          "처리 중으로 바꾼 뒤 보내기 마감이 지나 PG 취소를 보내지 않습니다. refundId={} reason=send_deadline_passed",
          refundId);
      return find(refundId);
    }
    PaymentResult result;
    try {
      result = paymentGateway.cancel(prepared.command());
      if (result.status() == PaymentStatus.VERIFYING) {
        log.warn("환불 취소 결과가 확정되지 않아 확인 중으로 둡니다. refundId={} reason=pg_undetermined", refundId);
      }
    } catch (RuntimeException e) {
      log.warn(
          "환불 취소 응답을 받지 못해 확인 중으로 둡니다. refundId={} reason={}",
          refundId,
          e.getClass().getSimpleName());
      result = new PaymentResult(PaymentStatus.VERIFYING, null, null);
    }
    PaymentResult finalResult = result;
    String sentKey = prepared.command().idempotencyKey();
    return transactionTemplate.execute(status -> apply(refundId, sentKey, finalResult));
  }

  private Prepared prepare(long refundId, long operatorId) {
    RefundRequest refund = lockedRefund(refundId);
    RefundStatus status = refund.getStatus();
    if (status != RefundStatus.APPROVED
        && status != RefundStatus.VERIFYING
        && status != RefundStatus.PROCESSING) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (refund.getReasonCode() == RefundReasonCode.POLICY_COMPENSATION
        && Long.valueOf(operatorId).equals(refund.getReviewedByOperatorId())) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (status == RefundStatus.VERIFYING) {
      return new Prepared(null, null);
    }
    if (status == RefundStatus.APPROVED) {
      if (refundRepository.existsByInvoiceIdAndStatusInAndIdNot(
          refund.getInvoiceId(), UNSETTLED, refund.getId())) {
        throw new BusinessException(ErrorCode.REFUND_VERIFICATION_PENDING);
      }
      BillingInvoice invoice = invoiceRepository.findById(refund.getInvoiceId()).orElseThrow();
      if (!invoice.isRefundableStatus()
          || refundRepository.sumCompleted(invoice.getId())
                  + refundRepository.sumReserved(invoice.getId())
              > invoice.getAmount()) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
    }
    String paymentKey =
        attemptRepository
            .findFirstByInvoiceIdAndResultOrderByAttemptNoDesc(
                refund.getInvoiceId(), AttemptResult.SUCCESS)
            .map(BillingChargeAttempt::getPgTransactionId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    refund.beginProcessing(tokenGenerator.uuid(), clock.instant().truncatedTo(ChronoUnit.MICROS));
    refundRepository.saveAndFlush(refund);
    return new Prepared(
        refund.getPgRequestedAt(),
        new CancelCommand(
            paymentKey,
            cancelReason(refund.getId(), refund.getPgIdempotencyKey()),
            refund.getRefundAmount(),
            refund.getPgIdempotencyKey()));
  }

  private RefundRequest apply(long refundId, String sentKey, PaymentResult result) {
    RefundRequest refund = lockedRefund(refundId);
    if (refund.getStatus() != RefundStatus.PROCESSING
        || !sentKey.equals(refund.getPgIdempotencyKey())) {
      // 응답을 기다리는 사이 멈춘 요청으로 보고 확인 중으로 옮겼거나 이미 닫힌 환불이다. 늦게 온 결과로 덮어쓰지 않고 PG 조회 확정에 맡긴다.
      log.warn("늦게 도착한 환불 취소 결과를 반영하지 않습니다. refundId={} reason=stale_cancel_result", refundId);
      return refund;
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    switch (result.status()) {
      case SUCCEEDED -> {
        refund.markCompleted(result.paymentKey(), now);
        refundRepository.saveAndFlush(refund);
        BillingInvoice invoice = invoiceRepository.findById(refund.getInvoiceId()).orElseThrow();
        invoice.applyRefunded(refundRepository.sumCompleted(invoice.getId()));
        invoiceRepository.saveAndFlush(invoice);
        noticeDispatcher.refundCompleted(refund.getOfficeId(), refund.getRefundAmount());
      }
      case FAILED -> {
        refund.markFailed(failureReason(result.failureCode()), now);
        refundRepository.saveAndFlush(refund);
        noticeDispatcher.refundFailed(refund.getOfficeId());
      }
      case VERIFYING -> {
        refund.markVerifying();
        refundRepository.saveAndFlush(refund);
      }
    }
    return refund;
  }

  /**
   * 확인 중인 환불을 PG 결제 조회의 취소 내역으로 확정한다. 조회 한 번으로 같은 청구서의 확인 중 환불을 함께 본다.
   *
   * <ol>
   *   <li>취소 사유의 환불 참조가 맞는 취소가 있으면 그 금액이 환불 금액과 같을 때 완료한다.
   *   <li>PG 취소 누계에서 완료된 환불을 뺀 미반영 금액이 0원이면, 참조가 맞는 취소가 없는 환불은 요청 뒤 {@link
   *       #NOT_CANCELLED_CONFIRM_AFTER}가 지났을 때 실패로 닫는다. 실패로 닫힌 환불은 운영자가 다시 열어 새 멱등키로 요청할 수 있다.
   *   <li>조회의 취소 내역에 취소 사유가 하나라도 있으면 PG가 사유를 돌려주는 것이다. 이때 참조가 맞는 취소가 없는 환불은 PG에 닿지 않은 것이므로, 참조 없는
   *       다른 취소(관리자 화면에서 직접 한 취소 등)가 있어도 그 금액을 가져가지 않고 요청 뒤 {@link #NOT_CANCELLED_CONFIRM_AFTER}가
   *       지났을 때 실패로 닫는다.
   * </ol>
   *
   * <p>조회에 취소 사유가 전혀 없으면 미반영 금액이 어느 환불의 것인지 가릴 수 없으므로 자동으로 완료하지 않는다.
   *
   * <p>그 밖에는 다른 환불의 취소액을 가져갈 수 있어 확인 중으로 두고 경고를 남긴다. 운영자는 PG 관리자 화면의 취소 내역을 근거로 수동 완료할 수 있다. 조회가
   * 실패했거나 확인 중이 아니면 아무것도 바꾸지 않는다.
   */
  public RefundRequest confirmVerifying(long refundId) {
    Optional<String> orderId =
        transactionTemplate.execute(
            status -> {
              RefundRequest refund = lockedRefund(refundId);
              if (refund.getStatus() != RefundStatus.VERIFYING) {
                return Optional.<String>empty();
              }
              return attemptRepository
                  .findFirstByInvoiceIdAndResultOrderByAttemptNoDesc(
                      refund.getInvoiceId(), AttemptResult.SUCCESS)
                  .map(BillingChargeAttempt::getPgOrderId);
            });
    if (orderId == null || orderId.isEmpty()) {
      return find(refundId);
    }
    TransactionSnapshot snapshot;
    try {
      snapshot = paymentGateway.lookup(orderId.get());
    } catch (RuntimeException e) {
      log.warn(
          "확인 중 환불의 결제 조회에 실패했습니다. refundId={} reason={}", refundId, e.getClass().getSimpleName());
      return find(refundId);
    }
    return transactionTemplate.execute(status -> applyConfirmation(refundId, snapshot));
  }

  /**
   * 확인 중인 환불을 모두 PG 조회로 확정해 본다. 먼저 {@link #STALE_PROCESSING_AFTER}가 지난 처리 중 환불을 확인 중으로 옮긴다. 한 건이
   * 실패해도 나머지는 계속한다. 확정한 건수를 돌려준다.
   */
  public int confirmAllVerifying() {
    for (Long refundId : refundRepository.findIdsByStatus(RefundStatus.PROCESSING)) {
      try {
        transactionTemplate.executeWithoutResult(status -> moveStaleProcessing(refundId));
      } catch (RuntimeException e) {
        log.warn(
            "처리 중 환불을 확인 중으로 옮기지 못했습니다. refundId={} reason={}",
            refundId,
            e.getClass().getSimpleName());
      }
    }
    int resolved = 0;
    for (Long refundId : refundRepository.findIdsByStatus(RefundStatus.VERIFYING)) {
      try {
        if (confirmVerifying(refundId).getStatus() != RefundStatus.VERIFYING) {
          resolved++;
        }
      } catch (RuntimeException e) {
        log.warn(
            "확인 중 환불을 확정하지 못했습니다. refundId={} reason={}", refundId, e.getClass().getSimpleName());
      }
    }
    return resolved;
  }

  private void moveStaleProcessing(long refundId) {
    RefundRequest refund = lockedRefund(refundId);
    Instant requestedAt = refund.getPgRequestedAt();
    if (refund.getStatus() != RefundStatus.PROCESSING
        || requestedAt == null
        || clock.instant().isBefore(requestedAt.plus(STALE_PROCESSING_AFTER))) {
      return;
    }
    refund.markVerifying();
    refundRepository.saveAndFlush(refund);
    log.warn("응답 없이 멈춘 처리 중 환불을 확인 중으로 옮깁니다. refundId={} reason=stale_processing", refundId);
  }

  private RefundRequest applyConfirmation(long refundId, TransactionSnapshot snapshot) {
    RefundRequest refund = lockedRefund(refundId);
    if (refund.getStatus() != RefundStatus.VERIFYING) {
      return refund;
    }
    if (snapshot.status() != PaymentStatus.SUCCEEDED || snapshot.cancelledAmount() == null) {
      log.warn(
          "확인 중 환불의 결제 조회 결과가 확정되지 않았습니다. refundId={} reason=pg_lookup_{}",
          refundId,
          snapshot.status().name().toLowerCase(Locale.ROOT));
      return refund;
    }
    long invoiceId = refund.getInvoiceId();
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    List<RefundRequest> unmatched = new ArrayList<>();
    for (RefundRequest pending :
        refundRepository.findByInvoiceIdAndStatusOrderByIdAsc(invoiceId, RefundStatus.VERIFYING)) {
      List<CancelRecord> own = ownCancels(pending, snapshot);
      if (own.isEmpty()) {
        unmatched.add(pending);
        continue;
      }
      long amount = own.stream().mapToLong(CancelRecord::amount).sum();
      if (amount == pending.getRefundAmount()) {
        complete(pending, own.getLast().transactionKey(), now);
      } else {
        log.warn(
            "확인 중 환불의 PG 취소 금액이 환불 금액과 달라 확정하지 않았습니다. refundId={}"
                + " reason=pg_cancel_amount_mismatch",
            pending.getId());
      }
    }
    long uncovered = snapshot.cancelledAmount() - refundRepository.sumCompleted(invoiceId);
    boolean pgReturnsReasons =
        snapshot.cancels().stream().anyMatch(cancel -> cancel.reason() != null);
    if (uncovered == 0 || pgReturnsReasons) {
      for (RefundRequest pending : unmatched) {
        Instant requestedAt = pending.getPgRequestedAt();
        if (requestedAt != null && now.isBefore(requestedAt.plus(NOT_CANCELLED_CONFIRM_AFTER))) {
          continue;
        }
        pending.markFailed(NOT_CANCELLED_REASON, now);
        refundRepository.saveAndFlush(pending);
        noticeDispatcher.refundFailed(pending.getOfficeId());
      }
      return refundRepository.findById(refundId).orElseThrow();
    }
    for (RefundRequest pending : unmatched) {
      log.warn(
          "확인 중 환불의 PG 취소를 환불별로 가리지 못해 확정하지 않았습니다. refundId={}" + " reason=pg_cancel_unattributed",
          pending.getId());
    }
    return refundRepository.findById(refundId).orElseThrow();
  }

  private void complete(RefundRequest refund, String transactionKey, Instant now) {
    refund.markCompleted(transactionKey, now);
    refundRepository.saveAndFlush(refund);
    BillingInvoice invoice = invoiceRepository.findById(refund.getInvoiceId()).orElseThrow();
    invoice.applyRefunded(refundRepository.sumCompleted(invoice.getId()));
    invoiceRepository.saveAndFlush(invoice);
    noticeDispatcher.refundCompleted(refund.getOfficeId(), refund.getRefundAmount());
  }

  /** 취소 사유에 이 환불의 이번 요청 참조가 들어 있는 완료 취소다. 멱등키가 없으면 보낸 취소가 없으므로 비어 있다. */
  private static List<CancelRecord> ownCancels(RefundRequest refund, TransactionSnapshot snapshot) {
    if (refund.getPgIdempotencyKey() == null) {
      return List.of();
    }
    String reference = reference(refund.getId(), refund.getPgIdempotencyKey());
    return snapshot.cancels().stream()
        .filter(cancel -> cancel.reason() != null && cancel.reason().contains(reference))
        .toList();
  }

  /** PG에 보내는 취소 사유다. 결제 조회의 취소 내역에서 이 환불의 이번 요청을 가리도록 환불 참조를 붙인다. */
  public static String cancelReason(long refundId, String idempotencyKey) {
    return CANCEL_REASON + " " + reference(refundId, idempotencyKey);
  }

  private static String reference(long refundId, String idempotencyKey) {
    String token = idempotencyKey.length() > 8 ? idempotencyKey.substring(0, 8) : idempotencyKey;
    return REFERENCE_PREFIX + refundId + "-" + token + "]";
  }

  /**
   * PG가 확정 거절해 실패로 끝난 환불을 운영자가 다시 실행할 수 있게 승인 상태로 되돌린다. 이미 취소된 결제라는 거절과 환불 가능 잔액이 모자란 경우는 되돌리지 않는다.
   * 이전 멱등키와 실패 사유는 감사 기록에 남기도록 돌려준다.
   */
  @Transactional
  public Reopened reopenFailed(long refundId) {
    RefundRequest refund = lockedRefund(refundId);
    if (refund.getStatus() != RefundStatus.FAILED || refund.getRefundAmount() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    String failure = refund.getFailureReason();
    if (failure != null && failure.contains(ALREADY_CANCELED_CODE)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    BillingInvoice invoice = invoiceRepository.findById(refund.getInvoiceId()).orElseThrow();
    long refundable =
        BillingMapper.refundableAmount(
            invoice,
            refundRepository.sumCompleted(invoice.getId()),
            refundRepository.sumReserved(invoice.getId()));
    if (refundable < refund.getRefundAmount()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Reopened reopened = new Reopened(refund.getPgIdempotencyKey(), failure);
    refund.reopenFromFailure();
    refundRepository.saveAndFlush(refund);
    return reopened;
  }

  /**
   * 실패로 끝났거나 PG 조회로 자동 확정하지 못한 확인 중 환불을, 운영자가 PG 관리자 화면에서 취소 내역을 확인했을 때 완료로 닫고 청구서 환불 상태를 맞춘다. 정책 외
   * 보상은 승인한 운영자가 닫을 수 없다. 청구서 환불 합계가 결제액을 넘으면 거절한다. 닫기 전 상태를 함께 돌려준다.
   */
  @Transactional
  public ManualResolution resolveManually(long refundId, long operatorId, String reference) {
    RefundRequest refund = lockedRefund(refundId);
    RefundStatus previous = refund.getStatus();
    if ((previous != RefundStatus.FAILED && previous != RefundStatus.VERIFYING)
        || refund.getRefundAmount() == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (refund.getReasonCode() == RefundReasonCode.POLICY_COMPENSATION
        && Long.valueOf(operatorId).equals(refund.getReviewedByOperatorId())) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    BillingInvoice invoice = invoiceRepository.findById(refund.getInvoiceId()).orElseThrow();
    long completed = refundRepository.sumCompleted(invoice.getId());
    if (!invoice.isRefundableStatus()
        || completed + refund.getRefundAmount() > invoice.getAmount()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    refund.markResolvedManually(reference, clock.instant().truncatedTo(ChronoUnit.MICROS));
    refundRepository.saveAndFlush(refund);
    invoice.applyRefunded(refundRepository.sumCompleted(invoice.getId()));
    invoiceRepository.saveAndFlush(invoice);
    noticeDispatcher.refundCompleted(refund.getOfficeId(), refund.getRefundAmount());
    return new ManualResolution(refund, previous);
  }

  private static String calculationBasis(RefundRequest refund) {
    return String.format(
        "결제 금액 %,d원, 환불 권리액 %,d원, 앞서 환불한 금액 %,d원",
        refund.getOriginalApprovedAmount(),
        refund.getEntitlementAmount(),
        refund.getPreviousRefundAmount());
  }

  private RefundRequest lockedRefund(long refundId) {
    Long invoiceId =
        refundRepository
            .findInvoiceIdById(refundId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    advisoryLock.lockForTransaction("billing:invoice:" + invoiceId);
    return refundRepository.findById(refundId).orElseThrow();
  }

  /** 해지·인증 중단은 남은 이용 기간 초 비율, 그 밖의 사유는 원승인액을 사건별 총권리액으로 둔다. */
  static long entitlement(RefundRequest refund, BillingInvoice invoice, Instant now) {
    RefundReasonCode reason = refund.getReasonCode();
    if (reason != RefundReasonCode.CANCELLATION && reason != RefundReasonCode.AUTH_SUSPENSION) {
      return invoice.getAmount();
    }
    Long total = periodSeconds(invoice);
    if (total == null) {
      return invoice.getAmount();
    }
    Instant end = refund.getEffectiveEndAt() != null ? refund.getEffectiveEndAt() : now;
    long remaining = Math.max(0, Duration.between(end, invoice.getBillingPeriodEnd()).toSeconds());
    return BigInteger.valueOf(invoice.getAmount())
        .multiply(BigInteger.valueOf(Math.min(remaining, total)))
        .divide(BigInteger.valueOf(total))
        .longValueExact();
  }

  private static Long periodSeconds(BillingInvoice invoice) {
    if (invoice.getBillingPeriodStart() == null) {
      return null;
    }
    long seconds =
        Duration.between(invoice.getBillingPeriodStart(), invoice.getBillingPeriodEnd())
            .toSeconds();
    return seconds > 0 ? seconds : null;
  }

  private static boolean acceptsOperatorAmount(RefundRequest refund) {
    RefundReasonCode reason = refund.getReasonCode();
    return reason == RefundReasonCode.SERVICE_FAILURE
        || reason == RefundReasonCode.LATE_APPROVAL
        || reason == RefundReasonCode.POLICY_COMPENSATION;
  }

  private static BusinessException invalidAmount(FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem("amount", code, message)));
  }

  private static BusinessException invalidEvent(FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem("reasonEventId", code, message)));
  }

  static String failureReason(String code) {
    return code == null ? "결제대행사가 취소를 처리하지 못했습니다." : "결제대행사가 취소를 거절했습니다. 코드 " + code;
  }

  public record ReviewCommand(boolean approve, String note, Long reasonEventId, Long amount) {}

  /** 되돌리기 전 값이다. 감사 기록에만 쓴다. */
  public record Reopened(String previousIdempotencyKey, String previousFailureReason) {}

  /** 수동 완료한 환불과 닫기 전 상태다. 닫기 전 상태는 감사 기록에 쓴다. */
  public record ManualResolution(RefundRequest refund, RefundStatus previousStatus) {}

  private record Prepared(Instant requestedAt, CancelCommand command) {}
}
