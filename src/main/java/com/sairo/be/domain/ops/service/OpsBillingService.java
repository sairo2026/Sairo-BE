package com.sairo.be.domain.ops.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.dto.WithdrawalOriginals.HoldReason;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Original;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Schedule;
import com.sairo.be.domain.billing.entity.RefundReasonCode;
import com.sairo.be.domain.billing.entity.RefundRequest;
import com.sairo.be.domain.billing.entity.RefundStatus;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Channel;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Decision;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Determination;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.RefundProcessingService;
import com.sairo.be.domain.billing.service.RefundProcessingService.ManualResolution;
import com.sairo.be.domain.billing.service.RefundProcessingService.PgCheckDecision;
import com.sairo.be.domain.billing.service.RefundProcessingService.PgCheckResult;
import com.sairo.be.domain.billing.service.RefundProcessingService.ReviewCommand;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService.OriginalContent;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService.Registration;
import com.sairo.be.domain.legal.service.RetentionRuleLookup;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.LegalWithdrawalEvidenceRequest;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.ReconciliationResolveRequest;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.RefundManualResolveRequest;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.RefundReopenRequest;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.RefundReviewRequest;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.TaxDocumentAmendRequest;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.TaxDocumentRecordRequest;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.ChargeAttempt;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.InvoiceDetail;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.InvoiceItem;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.InvoiceRefund;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.LegalWithdrawalCaseResponse;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.ReconciliationItem;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.ReconciliationResolveResponse;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.RefundDetail;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.RefundExecuteResponse;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.RefundItem;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.RefundReprocessResponse;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.RefundReviewResponse;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.TaxDocumentItem;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.TaxDocumentResponse;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.repository.OpsBillingRepository;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.InvoiceFilter;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.InvoiceRow;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.NewTaxDocument;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.ReconciliationFilter;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.ReconciliationRow;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.RefundRow;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.TaxDocumentRow;
import com.sairo.be.domain.ops.repository.OpsBillingRepository.TaxFilter;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 결제담당의 청구서 조회, 환불 검토·PG 취소 실행, PG 거래 대사, 세금계산서·현금영수증 발급 기록이다(OPS-06·14). 환불 산정과 PG 호출은 billing의
 * RefundProcessingService가 맡고 이 서비스는 역할·재인증·감사 기록을 붙인다.
 */
@Profile("!migrate")
@Service
public class OpsBillingService {

  static final Set<String> INVOICE_STATUSES =
      Set.of(
          "UNBILLED",
          "PROCESSING",
          "VERIFYING",
          "PAID",
          "FAILED",
          "PARTIALLY_REFUNDED",
          "FULLY_REFUNDED",
          "CANCELLED");
  static final Set<String> REFUND_STATUSES =
      Set.of(
          "RECEIVED",
          "REVIEWING",
          "APPROVED",
          "REJECTED",
          "PROCESSING",
          "VERIFYING",
          "COMPLETED",
          "FAILED");
  static final Set<String> ENTRY_STATUSES =
      Set.of("MATCHED", "AMOUNT_MISMATCH", "PG_ONLY", "INTERNAL_ONLY", "VERIFYING");
  static final Set<String> TAX_STATUSES =
      Set.of("NOT_REQUIRED", "PENDING", "ISSUED", "ISSUE_FAILED", "AMENDED", "CANCELLED");
  static final Set<String> TAX_ELIGIBLE_INVOICE =
      Set.of("PAID", "PARTIALLY_REFUNDED", "FULLY_REFUNDED");
  static final int TAX_RETENTION_DEFAULT_DAYS = 1825;

  private final OpsBillingRepository billing;
  private final RefundProcessingService refunds;
  private final LegalWithdrawalRepository legalWithdrawals;
  private final WithdrawalOriginalService withdrawalOriginals;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final RetentionRuleLookup retentionRules;
  private final OperatorStepUpState stepUp;
  private final OperatorDecisionGuard decisions;
  private final HeldChargeOrders heldOrders;
  private final BillingChargeService charges;
  private final TransactionTemplate transactionTemplate;
  private final Clock clock;
  private final boolean heldOrderReleaseEnabled;
  private final boolean heldAutoChargeReleaseEnabled;

  public OpsBillingService(
      OpsBillingRepository billing,
      RefundProcessingService refunds,
      LegalWithdrawalRepository legalWithdrawals,
      WithdrawalOriginalService withdrawalOriginals,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      RetentionRuleLookup retentionRules,
      OperatorStepUpState stepUp,
      OperatorDecisionGuard decisions,
      HeldChargeOrders heldOrders,
      BillingChargeService charges,
      TransactionTemplate transactionTemplate,
      Clock clock,
      @Value("${sairo.billing.held-order-release-enabled:false}") boolean heldOrderReleaseEnabled,
      @Value("${sairo.billing.held-auto-charge-release-enabled:false}")
          boolean heldAutoChargeReleaseEnabled) {
    this.billing = billing;
    this.refunds = refunds;
    this.legalWithdrawals = legalWithdrawals;
    this.withdrawalOriginals = withdrawalOriginals;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.retentionRules = retentionRules;
    this.stepUp = stepUp;
    this.decisions = decisions;
    this.heldOrders = heldOrders;
    this.charges = charges;
    this.transactionTemplate = transactionTemplate;
    this.clock = clock;
    this.heldOrderReleaseEnabled = heldOrderReleaseEnabled;
    this.heldAutoChargeReleaseEnabled = heldAutoChargeReleaseEnabled;
  }

  // 청구서

  @Transactional(readOnly = true)
  public PageResponse<InvoiceItem> invoices(
      Long officeId, String status, String dueFrom, String dueTo, PageQuery page) {
    InvoiceFilter filter =
        new InvoiceFilter(
            OpsQueryParams.positiveId("officeId", officeId),
            OpsQueryParams.oneOf("status", status, INVOICE_STATUSES),
            date("dueFrom", dueFrom),
            date("dueTo", dueTo));
    requireOrder(filter.dueFrom(), filter.dueTo(), "dueTo");
    List<InvoiceItem> items =
        billing.invoices(filter, page.size(), offset(page)).stream()
            .map(OpsBillingService::toInvoiceItem)
            .toList();
    return PageResponse.of(items, page.page(), page.size(), billing.countInvoices(filter));
  }

  @Transactional(readOnly = true)
  public InvoiceDetail invoice(long invoiceId) {
    InvoiceRow row = billing.invoice(invoiceId).orElseThrow(OpsBillingService::notFound);
    return new InvoiceDetail(
        row.id(),
        row.officeId(),
        row.subscriptionId(),
        toDisplayOffset(row.periodStart()),
        toDisplayOffset(row.periodEnd()),
        row.amount(),
        row.memberCount(),
        row.unitPrice(),
        row.vatIncludedAmount(),
        row.priceVersion(),
        row.consentVersion(),
        row.consentAmountLimit(),
        toDisplayOffset(row.consentedAt()),
        row.purchaseConsentId(),
        row.status(),
        toDisplayOffset(row.dueAt()),
        toDisplayOffset(row.paidAt()),
        toDisplayOffset(row.createdAt()),
        billing.attempts(invoiceId).stream()
            .map(
                attempt ->
                    new ChargeAttempt(
                        attempt.attemptNo(),
                        attempt.pgOrderId(),
                        attempt.result(),
                        toDisplayOffset(attempt.attemptedAt()),
                        toDisplayOffset(attempt.resolvedAt()),
                        "FAILED".equals(attempt.result()) ? attempt.failureReason() : null))
            .toList(),
        billing.invoiceRefunds(invoiceId).stream()
            .map(
                refund ->
                    new InvoiceRefund(
                        refund.id(),
                        refund.reasonCode(),
                        refund.status(),
                        refund.refundAmount(),
                        toDisplayOffset(refund.requestedAt()),
                        toDisplayOffset(refund.resolvedAt())))
            .toList());
  }

  // 환불

  @Transactional(readOnly = true)
  public PageResponse<RefundItem> refundQueue(String status, Long officeId, PageQuery page) {
    String resolvedStatus = OpsQueryParams.oneOf("status", status, REFUND_STATUSES);
    Long resolvedOffice = OpsQueryParams.positiveId("officeId", officeId);
    List<RefundItem> items =
        billing.refunds(resolvedStatus, resolvedOffice, page.size(), offset(page)).stream()
            .map(
                row ->
                    new RefundItem(
                        row.id(),
                        row.officeId(),
                        row.invoiceId(),
                        row.reasonCode(),
                        toDisplayOffset(row.requestedAt()),
                        row.status(),
                        row.refundAmount(),
                        row.entitlementAmount(),
                        row.previousRefundAmount(),
                        row.reservedAmount(),
                        toDisplayOffset(row.reviewedAt()),
                        toDisplayOffset(row.resolvedAt()),
                        row.rejectionReason()))
            .toList();
    return PageResponse.of(
        items, page.page(), page.size(), billing.countRefunds(resolvedStatus, resolvedOffice));
  }

  @Transactional(readOnly = true)
  public RefundDetail refund(long refundId) {
    RefundRow row = billing.refund(refundId).orElseThrow(OpsBillingService::notFound);
    return new RefundDetail(
        row.id(),
        row.officeId(),
        row.invoiceId(),
        row.reasonCode(),
        row.reasonEventType(),
        row.reasonEventId() == null ? null : String.valueOf(row.reasonEventId()),
        toDisplayOffset(row.requestedAt()),
        row.status(),
        row.entitlementAmount(),
        row.previousRefundAmount(),
        row.reservedAmount(),
        row.refundAmount(),
        row.reviewedByOperatorId(),
        row.reviewedByOperatorName(),
        toDisplayOffset(row.reviewedAt()),
        row.rejectionReason(),
        maskReference(row.pgRefundId()),
        toDisplayOffset(row.resolvedAt()),
        "FAILED".equals(row.status()) ? row.failureReason() : null);
  }

  @Transactional
  public LegalWithdrawalCaseResponse assignLegalWithdrawal(
      long operatorId, long refundId, long assignee, HttpSession session) {
    stepUp.require(session);
    RefundRequest refund = refunds.lockLegalWithdrawalForReview(refundId);
    if (!accounts.isActiveWithRole(assignee, OperatorRole.BILLING)) {
      throw new BusinessException(ErrorCode.ASSIGNEE_NOT_ELIGIBLE);
    }
    Instant now = clock.instant();
    if (legalWithdrawals.assign(refundId, assignee, now)) {
      auditLog.insert(
          operatorId,
          "LEGAL_WITHDRAWAL_ASSIGNED",
          "REFUND_REQUEST",
          refundId,
          "assignee=" + assignee,
          now);
    }
    return toLegalWithdrawalCase(refund);
  }

  @Transactional
  public LegalWithdrawalCaseResponse recordLegalWithdrawalEvidence(
      long operatorId, long refundId, LegalWithdrawalEvidenceRequest body, HttpSession session) {
    stepUp.require(session);
    RefundRequest refund = refunds.lockLegalWithdrawalForReview(refundId);
    if (legalWithdrawals.assignee(refundId).filter(id -> id == operatorId).isEmpty()
        || !accounts.isActiveWithRole(operatorId, OperatorRole.BILLING)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    Instant now = clock.instant();
    LocalDate today = TimeRules.displayDate(now);
    InvoiceRow invoice =
        billing.invoice(refund.getInvoiceId()).orElseThrow(OpsBillingService::notFound);
    if (body.effectiveDate().isAfter(today)
        || (body.channel() == Channel.APP
            && !body.effectiveDate().equals(TimeRules.displayDate(refund.getRequestedAt())))) {
      throw OpsQueryParams.invalid(
          "effectiveDate", FieldErrorCode.OUT_OF_RANGE, "청약철회의 실제 효력일을 확인해 주세요.");
    }
    validateLegalWithdrawalDetermination(invoice.amount(), body);
    var determination =
        new Determination(
            body.channel(),
            body.effectiveDate(),
            body.receiptEvidenceId(),
            body.decision(),
            body.decisionEvidenceId(),
            body.refundDueDate(),
            body.calendarEvidenceId(),
            body.providedAmount(),
            body.unprovidedAmount());
    withdrawalOriginals.validate(refundId, determination);
    if (legalWithdrawals
        .latest(refundId)
        .filter(
            entry ->
                entry.operatorId() == operatorId && entry.determination().equals(determination))
        .isEmpty()) {
      legalWithdrawals.record(refundId, operatorId, now, determination);
      auditLog.insert(
          operatorId,
          "LEGAL_WITHDRAWAL_EVIDENCE_RECORDED",
          "REFUND_REQUEST",
          refundId,
          body.decision().name(),
          now);
    }
    return toLegalWithdrawalCase(refund);
  }

  @Transactional
  public Original attachWithdrawalOriginal(
      long operator, long refundId, Registration registration, HttpSession session) {
    requireBillingStepUp(operator, session);
    var refund = refunds.lockLegalWithdrawalForReview(refundId);
    requireAssignedWithdrawalOperator(refundId, operator);
    Original original = withdrawalOriginals.attach(refund, operator, registration);
    auditLog.insert(
        operator,
        "WITHDRAWAL_ORIGINAL_ATTACHED",
        "REFUND_REQUEST",
        refundId,
        withdrawalOriginals.retentionAuditDetail(refundId, original),
        clock.instant());
    return original;
  }

  @Transactional(readOnly = true)
  public PageResponse<Original> withdrawalOriginals(
      long operator, long refundId, PageQuery page, HttpSession session) {
    requireBillingStepUp(operator, session);
    requireLegalWithdrawal(refundId);
    return withdrawalOriginals.list(refundId, page);
  }

  @Transactional(readOnly = true)
  public List<Schedule> withdrawalRetentionSchedules(
      long operator, long refundId, HttpSession session) {
    requireBillingStepUp(operator, session);
    requireLegalWithdrawal(refundId);
    return withdrawalOriginals.schedules(refundId);
  }

  @Transactional
  public OriginalContent withdrawalOriginal(
      long operator, long refundId, UUID originalId, HttpSession session) {
    requireBillingStepUp(operator, session);
    requireLegalWithdrawal(refundId);
    var result = withdrawalOriginals.read(refundId, originalId);
    withdrawalAudit(operator, refundId, "WITHDRAWAL_ORIGINAL_VIEWED", originalId);
    return result;
  }

  @Transactional
  public void reviewWithdrawalOriginals(
      long operator,
      long refundId,
      long determinationId,
      List<String> digests,
      HttpSession session) {
    requireBillingStepUp(operator, session);
    refunds.lockLegalWithdrawalForReview(refundId);
    if (legalWithdrawals.assignee(refundId).filter(id -> id == operator).isPresent()) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    var determination =
        legalWithdrawals
            .latest(refundId)
            .filter(record -> record.id() == determinationId)
            .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TRANSITION));
    var sources = determination.determination();
    Instant since = determination.recordedAt();
    requireOriginalView(operator, refundId, sources.receiptEvidenceId(), since);
    requireOriginalView(operator, refundId, sources.decisionEvidenceId(), since);
    if (sources.calendarEvidenceId() != null) {
      requireOriginalView(operator, refundId, sources.calendarEvidenceId(), since);
    }
    if (withdrawalOriginals.recordReview(refundId, determination, operator, digests)) {
      auditLog.insert(
          operator,
          "WITHDRAWAL_ORIGINALS_REVIEWED",
          "REFUND_REQUEST",
          refundId,
          "determination=" + determinationId,
          clock.instant());
    }
  }

  @Transactional
  public void revokeWithdrawalOriginal(
      long operator, long refundId, UUID originalId, HttpSession session) {
    requireBillingStepUp(operator, session);
    refunds.lockLegalWithdrawalForReview(refundId);
    requireAssignedWithdrawalOperator(refundId, operator);
    withdrawalOriginals.revoke(refundId, originalId);
    withdrawalAudit(operator, refundId, "WITHDRAWAL_ORIGINAL_REVOKED", originalId);
  }

  @Transactional
  public void holdWithdrawalOriginal(
      long operator,
      long refundId,
      UUID originalId,
      HoldReason reason,
      Instant until,
      HttpSession session) {
    requireBillingStepUp(operator, session);
    requireLegalWithdrawal(refundId);
    withdrawalOriginals.hold(refundId, originalId, operator, reason, until);
    auditLog.insert(
        operator,
        "WITHDRAWAL_ORIGINAL_HOLD",
        "REFUND_REQUEST",
        refundId,
        "original=" + originalId + ",reason=" + reason + ",expires=" + until,
        clock.instant());
  }

  @Transactional
  public void releaseWithdrawalOriginalHold(
      long operator, long refundId, UUID originalId, HttpSession session) {
    requireBillingStepUp(operator, session);
    requireLegalWithdrawal(refundId);
    withdrawalOriginals.releaseHold(refundId, originalId, operator);
    withdrawalAudit(operator, refundId, "WITHDRAWAL_ORIGINAL_HOLD_RELEASED", originalId);
  }

  private void requireOriginalView(long operator, long refundId, UUID id, Instant since) {
    if (!auditLog.hasOriginalView(operator, refundId, "original=" + id, since)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private void requireBillingStepUp(long operator, HttpSession session) {
    stepUp.require(session);
    if (!accounts.isActiveWithRole(operator, OperatorRole.BILLING)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void requireAssignedWithdrawalOperator(long refundId, long operator) {
    if (legalWithdrawals.assignee(refundId).filter(id -> id == operator).isEmpty()) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private RefundRequest requireLegalWithdrawal(long refundId) {
    RefundRequest refund = refunds.find(refundId);
    if (refund.getReasonCode() != RefundReasonCode.LEGAL_WITHDRAWAL) {
      throw notFound();
    }
    return refund;
  }

  private void withdrawalAudit(long operator, long refundId, String action, UUID id) {
    auditLog.insert(
        operator, action, "REFUND_REQUEST", refundId, "original=" + id, clock.instant());
  }

  private static void validateLegalWithdrawalDetermination(
      long invoiceAmount, LegalWithdrawalEvidenceRequest body) {
    if (body.decision() == Decision.NOT_APPLICABLE) {
      if (body.refundDueDate() != null
          || body.calendarEvidenceId() != null
          || body.providedAmount() != null
          || body.unprovidedAmount() != null) {
        throw OpsQueryParams.invalid(
            "decision", FieldErrorCode.NOT_ALLOWED, "법정 환급 대상 여부와 산정 근거를 확인해 주세요.");
      }
      return;
    }
    if (body.refundDueDate() == null
        || body.calendarEvidenceId() == null
        || body.refundDueDate().isBefore(body.effectiveDate().plusDays(3))) {
      throw OpsQueryParams.invalid(
          "refundDueDate", FieldErrorCode.OUT_OF_RANGE, "확인한 영업일 기한과 근거를 입력해 주세요.");
    }
    if (body.providedAmount() == null
        || body.unprovidedAmount() == null
        || body.unprovidedAmount() > invoiceAmount
        || body.providedAmount() != invoiceAmount - body.unprovidedAmount()
        || (body.decision() == Decision.FULL) != (body.providedAmount() == 0)) {
      throw OpsQueryParams.invalid(
          "unprovidedAmount", FieldErrorCode.OUT_OF_RANGE, "제공분과 미제공분의 확인 금액은 결제 금액과 일치해야 합니다.");
    }
  }

  @Transactional(readOnly = true)
  public LegalWithdrawalCaseResponse legalWithdrawal(long refundId) {
    return toLegalWithdrawalCase(requireLegalWithdrawal(refundId));
  }

  private LegalWithdrawalCaseResponse toLegalWithdrawalCase(RefundRequest refund) {
    return new LegalWithdrawalCaseResponse(
        refund.getId(),
        legalWithdrawals.assignee(refund.getId()).orElse(null),
        toDisplayOffset(refund.getRequestedAt()),
        legalWithdrawals.latest(refund.getId()).orElse(null),
        toDisplayOffset(refund.getPgRequestedAt()),
        refund.getStatus() == RefundStatus.COMPLETED
            ? toDisplayOffset(refund.getResolvedAt())
            : null,
        refund.getStatus().name());
  }

  @Transactional
  public RefundReviewResponse review(
      long operatorId, long refundId, RefundReviewRequest body, HttpSession session) {
    decisions.begin(operatorId, session, OperatorRole.BILLING);
    boolean approve = body.decision().equals("APPROVE");
    String note = blankToNull(body.note());
    if (!approve && note == null) {
      throw OpsQueryParams.invalid("note", FieldErrorCode.REQUIRED, "거절하려면 사유를 적어야 합니다.");
    }
    Long eventId = body.reasonEventId() == null ? null : Long.valueOf(body.reasonEventId());
    RefundRequest refund =
        refunds.review(
            refundId, operatorId, new ReviewCommand(approve, note, eventId, body.amount()));
    String detail =
        note == null ? refund.getReasonCode().name() : refund.getReasonCode().name() + ": " + note;
    if (refund.getReasonCode() == RefundReasonCode.LEGAL_WITHDRAWAL) {
      detail = detail + " evidenceId=" + legalWithdrawals.latest(refundId).orElseThrow().id();
    }
    auditLog.insert(
        operatorId,
        approve ? "REFUND_APPROVED" : "REFUND_REJECTED",
        "REFUND_REQUEST",
        refundId,
        detail,
        refund.getReviewedAt());
    return new RefundReviewResponse(
        refund.getId(),
        refund.getStatus().name(),
        toDisplayOffset(refund.getReviewedAt()),
        refund.getRejectionReason(),
        refund.getRefundAmount(),
        refund.getEntitlementAmount(),
        refund.getPreviousRefundAmount(),
        refund.getReservedAmount());
  }

  /**
   * 확인 중인 환불은 취소를 다시 보내지 않고 PG 결제 조회로 결과를 확정한다. 이 메서드는 트랜잭션을 열지 않고, 환불 서비스가 처리 중 전환과 PG 취소 전송·반영을
   * 각각의 트랜잭션으로 나눠 처리한다. PG 취소는 청구서 잠금 안에서 보낸다.
   */
  public RefundExecuteResponse execute(long operatorId, long refundId, HttpSession session) {
    refunds.find(refundId);
    stepUp.require(session);
    RefundRequest refund =
        refunds.execute(
            refundId,
            operatorId,
            check ->
                auditLog.insert(
                    operatorId,
                    check.decision() == PgCheckDecision.ALREADY_CANCELED
                        ? "REFUND_EXECUTE_PG_COMPLETED"
                        : "REFUND_EXECUTE_BLOCKED",
                    "REFUND_REQUEST",
                    refundId,
                    pgCheckDetail(true, "재실행 전 PG 조회", check),
                    clock.instant()));
    auditLog.insert(
        operatorId,
        "REFUND_EXECUTED",
        "REFUND_REQUEST",
        refundId,
        refund.getStatus().name() + " " + refund.getRefundAmount(),
        clock.instant());
    return new RefundExecuteResponse(
        refund.getId(),
        refund.getStatus().name(),
        refund.getStatus().name().equals("FAILED") ? refund.getFailureReason() : null);
  }

  /**
   * PG가 확정 거절해 실패로 끝난 환불을 승인 상태로 되돌린다. 운영자가 PG 관리자 화면에서 아직 취소되지 않았음을 확인했다고 밝혀야 하고 사유가 필수다. 상태 변경과
   * 감사 기록은 한 트랜잭션이다. 이후 실행은 새 멱등키로 나간다.
   */
  public RefundReprocessResponse reopenRefund(
      long operatorId, long refundId, RefundReopenRequest body, HttpSession session) {
    refunds.find(refundId);
    stepUp.require(session);
    String reason = blankToNull(body.reason());
    if (reason == null) {
      throw OpsQueryParams.invalid("reason", FieldErrorCode.REQUIRED, "되돌리는 사유를 적어야 합니다.");
    }
    if (!Boolean.TRUE.equals(body.pgStateConfirmed())) {
      throw OpsQueryParams.invalid(
          "pgStateConfirmed", FieldErrorCode.REQUIRED, "PG에서 아직 취소되지 않았음을 확인해야 합니다.");
    }
    PgCheckResult result =
        refunds.reopenAfterPgCheck(
            refundId,
            check ->
                auditLog.insert(
                    operatorId,
                    reopenAction(check.decision()),
                    "REFUND_REQUEST",
                    refundId,
                    pgCheckDetail(false, reason, check),
                    clock.instant()));
    return switch (result.decision()) {
      case SAFE -> new RefundReprocessResponse(refundId, "APPROVED");
      case ALREADY_CANCELED -> new RefundReprocessResponse(refundId, "COMPLETED");
      default -> throw RefundProcessingService.blocked(result);
    };
  }

  private static String reopenAction(PgCheckDecision decision) {
    return switch (decision) {
      case SAFE -> "REFUND_REOPENED";
      case ALREADY_CANCELED -> "REFUND_REOPEN_PG_COMPLETED";
      default -> "REFUND_REOPEN_BLOCKED";
    };
  }

  private static String pgCheckDetail(boolean executing, String reason, PgCheckResult check) {
    String pg =
        "PG 조회 "
            + check.decision().name()
            + " (PG 승인액 "
            + check.pgApproved()
            + ", PG 취소 누계 "
            + check.pgCancelled()
            + ", 내부 완료 환불 누계 "
            + check.internalCompleted()
            + ")";
    return switch (check.decision()) {
      case SAFE ->
          "FAILED -> APPROVED. 사유: "
              + reason
              + ". PG 미취소 확인. "
              + pg
              + ". 이전 멱등키 "
              + check.previousIdempotencyKey()
              + ". 이전 실패 사유: "
              + check.previousFailureReason();
      case ALREADY_CANCELED ->
          executing
              ? "APPROVED -> COMPLETED. PG에 이 환불의 취소가 이미 있어 새 취소를 보내지 않고 완료로 닫음. 사유: "
                  + reason
                  + ". "
                  + pg
              : "FAILED -> COMPLETED. PG에 이 환불의 취소가 이미 있어 다시 열지 않고 완료로 닫음. 사유: "
                  + reason
                  + ". "
                  + pg;
      default -> (executing ? "새 취소를 보내지 않음. 사유: " : "다시 열지 않음. 사유: ") + reason + ". " + pg;
    };
  }

  /** 실패로 끝났거나 PG 조회로 자동 확정하지 못한 확인 중 환불을, PG 관리자 화면의 취소 내역을 근거로 완료로 닫는다. 청구서 환불 상태도 함께 맞춘다. */
  @Transactional
  public RefundReprocessResponse resolveRefundManually(
      long operatorId, long refundId, RefundManualResolveRequest body, HttpSession session) {
    refunds.find(refundId);
    stepUp.require(session);
    String reference = blankToNull(body.reference());
    String reason = blankToNull(body.reason());
    if (reference == null) {
      throw OpsQueryParams.invalid("reference", FieldErrorCode.REQUIRED, "PG 취소 근거를 적어야 합니다.");
    }
    if (reason == null) {
      throw OpsQueryParams.invalid("reason", FieldErrorCode.REQUIRED, "직접 처리한 사유를 적어야 합니다.");
    }
    if (!Boolean.TRUE.equals(body.pgCancelConfirmed())) {
      throw OpsQueryParams.invalid(
          "pgCancelConfirmed", FieldErrorCode.REQUIRED, "PG에서 취소된 금액을 확인해야 합니다.");
    }
    ManualResolution resolution = refunds.resolveManually(refundId, operatorId, reference);
    RefundRequest refund = resolution.refund();
    auditLog.insert(
        operatorId,
        "REFUND_RESOLVED_MANUALLY",
        "REFUND_REQUEST",
        refundId,
        resolution.previousStatus().name()
            + " -> COMPLETED "
            + refund.getRefundAmount()
            + "원. 근거: "
            + reference
            + ". 사유: "
            + reason,
        clock.instant());
    return new RefundReprocessResponse(refundId, "COMPLETED");
  }

  // 대사

  @Transactional(readOnly = true)
  public PageResponse<ReconciliationItem> reconciliation(
      String businessDate,
      String status,
      Long assignedOperatorId,
      Boolean unresolved,
      PageQuery page) {
    LocalDate date = date("businessDate", businessDate);
    ReconciliationFilter filter =
        new ReconciliationFilter(
            date == null ? TimeRules.displayDate(clock.instant()).minusDays(1) : date,
            OpsQueryParams.oneOf("status", status, ENTRY_STATUSES),
            OpsQueryParams.positiveId("assignedOperatorId", assignedOperatorId),
            Boolean.TRUE.equals(unresolved));
    List<ReconciliationItem> items =
        billing.entries(filter, page.size(), offset(page)).stream()
            .map(OpsBillingService::toEntryItem)
            .toList();
    return PageResponse.of(items, page.page(), page.size(), billing.countEntries(filter));
  }

  public ReconciliationResolveResponse resolve(
      long operatorId, long entryId, ReconciliationResolveRequest body) {
    ReconciliationRow entry = billing.entry(entryId).orElseThrow(OpsBillingService::notFound);
    long assignee = requireResolvable(entry, operatorId, body);
    List<Long> openEntries =
        entry.pgOrderId() == null ? List.of() : heldOrders.openEntryIds(entry.pgOrderId());
    Optional<HeldChargeOrders.Order> held = heldOrder(entry);
    if (held.isPresent()) {
      if (!heldOrderReleaseEnabled) {
        throw BusinessException.withDetails(
            ErrorCode.PAYMENT_VERIFYING,
            Map.of("reason", "RELEASE_DISABLED", "reasonText", "보류한 결제의 해소를 아직 열지 않았습니다."));
      }
      transactionTemplate.executeWithoutResult(status -> requireNoAutomaticCharge(held.get()));
      charges.requireReleasable(held.get());
    }
    return transactionTemplate.execute(
        status -> resolveLocked(operatorId, assignee, entryId, body, held, openEntries));
  }

  private void requireNoAutomaticCharge(HeldChargeOrders.Order order) {
    if (!heldAutoChargeReleaseEnabled) {
      charges.requireNoAutomaticCharge(order);
    }
  }

  private ReconciliationResolveResponse resolveLocked(
      long operatorId,
      long assignee,
      long entryId,
      ReconciliationResolveRequest body,
      Optional<HeldChargeOrders.Order> held,
      List<Long> openEntries) {
    held.ifPresent(this::requireNoAutomaticCharge);
    String previousReason = held.map(order -> charges.release(order, openEntries)).orElse(null);
    ReconciliationRow entry = billing.lockEntry(entryId).orElseThrow(OpsBillingService::notFound);
    requireResolvable(entry, operatorId, body);
    if (held.isEmpty() && heldOrder(entry).isPresent()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    String reason = body.differenceReason().strip();
    String evidence = body.resolutionEvidence().strip();
    billing.resolveEntry(
        entryId,
        reason,
        previousReason == null ? evidence : evidence + " (이전 실패 사유 " + previousReason + ")",
        assignee,
        now);
    if (held.isPresent()) {
      heldOrders.closeEntries(openEntries, reason, evidence, now);
    }
    auditLog.insert(
        operatorId, "RECONCILIATION_RESOLVED", "RECONCILIATION_ENTRY", entryId, reason, now);
    return new ReconciliationResolveResponse(
        entryId, entry.status(), reason, evidence, assignee, toDisplayOffset(now));
  }

  private long requireResolvable(
      ReconciliationRow entry, long operatorId, ReconciliationResolveRequest body) {
    if (entry.status().equals("MATCHED") || entry.resolvedAt() != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    long assignee = body.assigneeOperatorId() == null ? operatorId : body.assigneeOperatorId();
    if (!accounts.isActiveWithRole(assignee, OperatorRole.BILLING)) {
      throw new BusinessException(ErrorCode.ASSIGNEE_NOT_ELIGIBLE);
    }
    return assignee;
  }

  private Optional<HeldChargeOrders.Order> heldOrder(ReconciliationRow entry) {
    return entry.pgOrderId() == null || entry.refundRequestId() != null
        ? Optional.empty()
        : heldOrders.byOrder(entry.pgOrderId());
  }

  // 증빙

  @Transactional(readOnly = true)
  public PageResponse<TaxDocumentItem> taxDocuments(
      String status, Long officeId, Long invoiceId, String dueFrom, String dueTo, PageQuery page) {
    TaxFilter filter =
        new TaxFilter(
            OpsQueryParams.oneOf("status", status, TAX_STATUSES),
            OpsQueryParams.positiveId("officeId", officeId),
            OpsQueryParams.positiveId("invoiceId", invoiceId),
            date("dueFrom", dueFrom),
            date("dueTo", dueTo));
    requireOrder(filter.dueFrom(), filter.dueTo(), "dueTo");
    List<TaxDocumentItem> items =
        billing.taxDocuments(filter, page.size(), offset(page)).stream()
            .map(
                row ->
                    new TaxDocumentItem(
                        row.id(),
                        row.invoiceId(),
                        row.officeId(),
                        row.officeName(),
                        row.documentKind(),
                        row.electronic(),
                        row.status(),
                        row.approvalNumber(),
                        row.issuedOn(),
                        row.supplyAmount(),
                        row.vatAmount(),
                        row.dueHint(),
                        row.recipientRegistered(),
                        row.originalDocumentId()))
            .toList();
    return PageResponse.of(items, page.page(), page.size(), billing.countTaxDocuments(filter));
  }

  /**
   * 같은 청구서·종류의 끝나지 않은 기록(대기·발급 실패·발급 대상 아님)이 있으면 그 행을 새 결과로 바꾸고, 없으면 새 행을 만든다. 발급됨이 이미 있으면 409다.
   */
  @Transactional
  public TaxDocumentResponse recordTaxDocument(
      long operatorId, long invoiceId, TaxDocumentRecordRequest body) {
    String status = body.status();
    String note = blankToNull(body.operatorNote());
    String approval = blankToNull(body.approvalNumber());
    boolean issued = status.equals("ISSUED");
    InvoiceRow invoice = billing.lockInvoice(invoiceId).orElseThrow(OpsBillingService::notFound);
    if (issued) {
      requireField("approvalNumber", approval);
      requireField("issuedOn", body.issuedOn());
      requireField("supplyAmount", body.supplyAmount());
      requireField("vatAmount", body.vatAmount());
      long expectedSupply =
          invoice.supplyAmount() != null ? invoice.supplyAmount() : body.supplyAmount();
      if (body.supplyAmount() != expectedSupply) {
        throw OpsQueryParams.invalid(
            "supplyAmount", FieldErrorCode.NOT_ALLOWED, "공급가액이 청구서의 공급가액과 다릅니다.");
      }
      if (body.supplyAmount() + body.vatAmount() != invoice.amount()) {
        throw OpsQueryParams.invalid(
            "vatAmount", FieldErrorCode.NOT_ALLOWED, "공급가액과 세액의 합이 청구서 총액과 다릅니다.");
      }
    } else if (approval != null
        || body.issuedOn() != null
        || body.supplyAmount() != null
        || body.vatAmount() != null) {
      throw OpsQueryParams.invalid(
          approval != null ? "approvalNumber" : "issuedOn",
          FieldErrorCode.NOT_ALLOWED,
          "발급됨이 아닌 기록에는 승인번호·발급일·금액을 넣지 않습니다.");
    }
    if (status.equals("ISSUE_FAILED")) {
      requireField("operatorNote", note);
    }
    if (!TAX_ELIGIBLE_INVOICE.contains(invoice.status())) {
      throw new BusinessException(ErrorCode.TAX_INVOICE_NOT_ELIGIBLE);
    }
    if (billing.hasIssued(invoiceId, body.documentKind())) {
      throw new BusinessException(ErrorCode.TAX_DOCUMENT_ALREADY_ISSUED);
    }
    if (issued && billing.approvalNumberUsed(approval)) {
      throw duplicateApproval();
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    NewTaxDocument document =
        new NewTaxDocument(
            invoiceId,
            billing.activeRecipientId(invoice.officeId()).orElse(null),
            body.documentKind(),
            body.isElectronic(),
            status,
            issued ? approval : null,
            issued ? body.issuedOn() : null,
            issued ? body.supplyAmount() : null,
            issued ? body.vatAmount() : null,
            null,
            note,
            operatorId,
            issued ? retentionUntil(body.issuedOn()) : null,
            now);
    long documentId =
        billing
            .openDocumentId(invoiceId, body.documentKind())
            .map(
                existing -> {
                  billing.updateTaxDocument(existing, document);
                  return existing;
                })
            .orElseGet(() -> billing.insertTaxDocument(document));
    auditLog.insert(
        operatorId,
        "TAX_DOCUMENT_RECORDED",
        "TAX_DOCUMENT",
        documentId,
        body.documentKind() + " " + status + " 청구서 " + invoiceId,
        now);
    return toTaxResponse(billing.taxDocument(documentId).orElseThrow());
  }

  @Transactional
  public TaxDocumentResponse amendTaxDocument(
      long operatorId, long documentId, TaxDocumentAmendRequest body) {
    TaxDocumentRow original =
        billing.lockTaxDocument(documentId).orElseThrow(OpsBillingService::notFound);
    if (!original.status().equals("ISSUED")) {
      throw new BusinessException(ErrorCode.TAX_INVOICE_NOT_ELIGIBLE);
    }
    String amendApproval = body.approvalNumber().strip();
    if (billing.approvalNumberUsed(amendApproval)) {
      throw duplicateApproval();
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    String note = body.operatorNote().strip();
    long amendedId =
        billing.insertTaxDocument(
            new NewTaxDocument(
                original.invoiceId(),
                billing.activeRecipientId(original.officeId()).orElse(null),
                original.documentKind(),
                original.electronic(),
                "AMENDED",
                amendApproval,
                body.issuedOn(),
                body.supplyAmount(),
                body.vatAmount(),
                original.id(),
                note,
                operatorId,
                retentionUntil(body.issuedOn()),
                now));
    auditLog.insert(
        operatorId,
        "TAX_DOCUMENT_AMENDED",
        "TAX_DOCUMENT",
        amendedId,
        "원본 " + original.id() + ": " + note,
        now);
    return toTaxResponse(billing.taxDocument(amendedId).orElseThrow());
  }

  private LocalDate retentionUntil(LocalDate issuedOn) {
    return issuedOn.plusDays(
        retentionRules.retentionDays("TAX_DOCUMENT").orElse(TAX_RETENTION_DEFAULT_DAYS));
  }

  // 공통

  private static InvoiceItem toInvoiceItem(InvoiceRow row) {
    return new InvoiceItem(
        row.id(),
        row.officeId(),
        row.subscriptionId(),
        toDisplayOffset(row.periodStart()),
        toDisplayOffset(row.periodEnd()),
        row.amount(),
        row.memberCount(),
        row.unitPrice(),
        row.vatIncludedAmount(),
        row.priceVersion(),
        row.consentVersion(),
        row.consentAmountLimit(),
        toDisplayOffset(row.consentedAt()),
        row.purchaseConsentId(),
        row.status(),
        toDisplayOffset(row.dueAt()),
        toDisplayOffset(row.paidAt()),
        toDisplayOffset(row.createdAt()));
  }

  private static ReconciliationItem toEntryItem(ReconciliationRow row) {
    return new ReconciliationItem(
        row.id(),
        row.businessDate(),
        row.sourceType(),
        row.pgOrderId(),
        row.invoiceId(),
        row.refundRequestId(),
        row.officeId(),
        row.internalAmount(),
        row.pgAmount(),
        row.status(),
        row.differenceReason(),
        row.resolutionEvidence(),
        row.assignedOperatorId(),
        toDisplayOffset(row.resolvedAt()),
        toDisplayOffset(row.createdAt()));
  }

  private static TaxDocumentResponse toTaxResponse(TaxDocumentRow row) {
    return new TaxDocumentResponse(
        row.id(),
        row.invoiceId(),
        row.documentKind(),
        row.electronic(),
        row.status(),
        row.approvalNumber(),
        row.issuedOn(),
        row.supplyAmount(),
        row.vatAmount(),
        row.originalDocumentId(),
        row.operatorNote(),
        toDisplayOffset(row.recordedAt()),
        toDisplayOffset(row.updatedAt()),
        row.version());
  }

  /** PG 참조 번호는 앞 4자리만 남긴다. */
  static String maskReference(String reference) {
    if (reference == null) {
      return null;
    }
    if (reference.length() <= 4) {
      return "*".repeat(reference.length());
    }
    return reference.substring(0, 4) + "*".repeat(reference.length() - 4);
  }

  private static LocalDate date(String field, String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return LocalDate.parse(raw.strip());
    } catch (DateTimeParseException e) {
      throw OpsQueryParams.invalid(
          field, FieldErrorCode.INVALID_FORMAT, field + "는 YYYY-MM-DD 날짜여야 합니다.");
    }
  }

  private static void requireOrder(LocalDate from, LocalDate to, String field) {
    if (from != null && to != null && to.isBefore(from)) {
      throw OpsQueryParams.invalid(field, FieldErrorCode.OUT_OF_RANGE, "기간의 끝이 시작보다 앞섭니다.");
    }
  }

  private static void requireField(String field, Object value) {
    if (value == null) {
      throw OpsQueryParams.invalid(field, FieldErrorCode.REQUIRED, "발급됨이면 " + field + "가 필요합니다.");
    }
  }

  private static long offset(PageQuery page) {
    return (long) page.page() * page.size();
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  /** 승인번호는 발급 서비스가 부여하는 고유 값이라 이미 기록된 번호는 받지 않는다. */
  private static BusinessException duplicateApproval() {
    return OpsQueryParams.invalid("approvalNumber", FieldErrorCode.NOT_ALLOWED, "이미 기록된 승인번호입니다.");
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }
}
