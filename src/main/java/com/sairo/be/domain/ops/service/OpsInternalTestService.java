package com.sairo.be.domain.ops.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.domain.billing.service.InternalTestOffices;
import com.sairo.be.domain.migration.repository.ImportSupportPaymentRepository;
import com.sairo.be.domain.ops.dto.request.OpsInternalTestRequests.InternalTestAnnotationRequest;
import com.sairo.be.domain.ops.dto.request.OpsInternalTestRequests.InternalTestOfficeRequest;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PaymentSendLock;
import jakarta.servlet.http.HttpSession;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 내부 시험 사무소 분류와 거래 주석이다. 분류는 실청구 허용 목록과 별개이며 지표 분리와 자동 청구·안내 대상 제외에만 쓰인다. 원장과 환불 행은 바꾸지 않고 이력 행만
 * 덧붙인다.
 */
@Profile("!migrate")
@Service
public class OpsInternalTestService {

  private final JdbcClient jdbcClient;
  private final InternalTestOffices internalTestOffices;
  private final ImportSupportPaymentRepository importSupportPayments;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;
  private final Set<Long> classifiableOfficeIds;

  public OpsInternalTestService(
      JdbcClient jdbcClient,
      InternalTestOffices internalTestOffices,
      ImportSupportPaymentRepository importSupportPayments,
      OpsAuditLogRepository auditLog,
      OperatorStepUpState stepUp,
      AdvisoryLock advisoryLock,
      Clock clock,
      @Value("${sairo.billing.internal-test-office-classifiable-ids:}")
          List<Long> classifiableOfficeIds) {
    this.jdbcClient = jdbcClient;
    this.internalTestOffices = internalTestOffices;
    this.importSupportPayments = importSupportPayments;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
    this.classifiableOfficeIds =
        classifiableOfficeIds == null ? Set.of() : Set.copyOf(classifiableOfficeIds);
  }

  public record OfficeClassification(
      long officeId, boolean internalTest, OffsetDateTime recordedAt, String reason) {}

  public record Annotation(
      long id, long officeId, String targetType, long targetId, String note, OffsetDateTime at) {}

  @Transactional(readOnly = true)
  public List<OfficeClassification> list() {
    return jdbcClient
        .sql(
            """
            SELECT e.office_id, e.recorded_at, e.reason
              FROM billing_internal_test_office_event e
             WHERE e.action = 'CLASSIFY'
               AND e.id = (SELECT max(x.id) FROM billing_internal_test_office_event x
                            WHERE x.office_id = e.office_id)
             ORDER BY e.office_id
            """)
        .query(
            (rs, row) ->
                new OfficeClassification(
                    rs.getLong("office_id"),
                    true,
                    toDisplayOffset(rs.getTimestamp("recorded_at").toInstant()),
                    rs.getString("reason")))
        .list();
  }

  @Transactional
  public OfficeClassification classify(
      long operatorId, long officeId, InternalTestOfficeRequest body, HttpSession session) {
    return record(operatorId, officeId, "CLASSIFY", body.reason(), session);
  }

  @Transactional
  public OfficeClassification release(
      long operatorId, long officeId, InternalTestOfficeRequest body, HttpSession session) {
    return record(operatorId, officeId, "RELEASE", body.reason(), session);
  }

  private OfficeClassification record(
      long operatorId, long officeId, String action, String reason, HttpSession session) {
    requireOffice(officeId);
    stepUp.require(session);
    if ("CLASSIFY".equals(action) && !classifiableOfficeIds.contains(officeId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    lockSubscription(officeId);
    requireSettledPayments(officeId);
    requireInvoicesIdle(officeId);
    requireSendersFinished(officeId);
    advisoryLock.lockForTransaction(InternalTestOffices.LOCK_PREFIX + officeId);
    boolean classified = internalTestOffices.isInternalTest(officeId);
    if (classified == "CLASSIFY".equals(action)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireSettledPayments(officeId);
    jdbcClient
        .sql(
            """
            INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)
            VALUES (:office, :action, :operator, :reason)
            """)
        .param("office", officeId)
        .param("action", action)
        .param("operator", operatorId)
        .param("reason", reason.strip())
        .update();
    auditLog.insert(
        operatorId,
        "INTERNAL_TEST_OFFICE_" + action,
        "OFFICE",
        officeId,
        reason.strip(),
        clock.instant());
    return new OfficeClassification(
        officeId, "CLASSIFY".equals(action), toDisplayOffset(clock.instant()), reason.strip());
  }

  @Transactional
  public Annotation annotate(
      long operatorId, InternalTestAnnotationRequest body, HttpSession session) {
    String table = "INVOICE".equals(body.targetType()) ? "billing_invoice" : "refund_request";
    Optional<Long> officeId =
        jdbcClient
            .sql("SELECT office_id FROM " + table + " WHERE id = :id")
            .param("id", body.targetId())
            .query(Long.class)
            .optional();
    if (officeId.isEmpty()) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    stepUp.require(session);
    if (!internalTestOffices.isInternalTest(officeId.get())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    long id =
        jdbcClient
            .sql(
                """
                INSERT INTO billing_internal_test_annotation
                    (office_id, target_type, target_id, note, operator_id)
                VALUES (:office, :type, :target, :note, :operator) RETURNING id
                """)
            .param("office", officeId.get())
            .param("type", body.targetType())
            .param("target", body.targetId())
            .param("note", body.note().strip())
            .param("operator", operatorId)
            .query(Long.class)
            .single();
    auditLog.insert(
        operatorId,
        "INTERNAL_TEST_ANNOTATED",
        body.targetType().equals("INVOICE") ? "BILLING_INVOICE" : "REFUND_REQUEST",
        body.targetId(),
        body.note().strip(),
        clock.instant());
    return new Annotation(
        id,
        officeId.get(),
        body.targetType(),
        body.targetId(),
        body.note().strip(),
        toDisplayOffset(clock.instant()));
  }

  private void lockSubscription(long officeId) {
    jdbcClient
        .sql("SELECT id FROM subscription WHERE office_id = :office")
        .param("office", officeId)
        .query(Long.class)
        .optional()
        .ifPresent(id -> advisoryLock.lockForTransaction("billing:subscription:" + id));
  }

  private void requireInvoicesIdle(long officeId) {
    for (Long invoiceId : ids("billing_invoice", officeId)) {
      if (!advisoryLock.tryLockForTransaction("billing:invoice:" + invoiceId)) {
        throw new BusinessException(ErrorCode.REFUND_VERIFICATION_PENDING);
      }
    }
  }

  private void requireSendersFinished(long officeId) {
    Instant since = clock.instant().minus(PaymentSendLock.SEND_ENDS_WITHIN);
    boolean recentlySent =
        Boolean.TRUE.equals(
            jdbcClient
                .sql(
                    """
                    SELECT EXISTS (
                        SELECT FROM billing_charge_attempt a
                          JOIN billing_invoice i ON i.id = a.invoice_id
                         WHERE i.office_id = :office AND a.attempted_at > :since)
                    """)
                .param("office", officeId)
                .param("since", Timestamp.from(since))
                .query(Boolean.class)
                .single());
    if (recentlySent || importSupportPayments.hasSentSince(officeId, since)) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    for (Long invoiceId : ids("billing_invoice", officeId)) {
      requireNoSender(PaymentSendLock.billingInvoice(invoiceId));
    }
    for (Long requestId : ids("import_support_request", officeId)) {
      requireNoSender(PaymentSendLock.importSupport(requestId));
    }
  }

  private void requireNoSender(String sendLockKey) {
    if (!advisoryLock.tryLockForTransaction(sendLockKey)) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
  }

  private List<Long> ids(String table, long officeId) {
    return jdbcClient
        .sql("SELECT id FROM " + table + " WHERE office_id = :office ORDER BY id")
        .param("office", officeId)
        .query(Long.class)
        .list();
  }

  private void requireSettledPayments(long officeId) {
    boolean charging =
        exists(
            """
            SELECT EXISTS (
                SELECT FROM billing_invoice i
                 WHERE i.office_id = :office
                   AND (i.status IN ('PROCESSING', 'VERIFYING')
                        OR EXISTS (SELECT FROM billing_charge_attempt a
                                    WHERE a.invoice_id = i.id
                                      AND a.result IN ('PROCESSING', 'VERIFYING'))))
            """,
            officeId);
    if (charging || hasOrderOnHold(officeId) || importSupportPayments.hasUnsettled(officeId)) {
      throw new BusinessException(ErrorCode.PAYMENT_VERIFYING);
    }
    boolean refunding =
        exists(
            """
            SELECT EXISTS (
                SELECT FROM refund_request
                 WHERE office_id = :office AND status IN ('PROCESSING', 'VERIFYING'))
            """,
            officeId);
    if (refunding) {
      throw new BusinessException(ErrorCode.REFUND_VERIFICATION_PENDING);
    }
  }

  private boolean hasOrderOnHold(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT a.failure_reason,
                   (SELECT bool_and(e.resolved_at IS NOT NULL)
                      FROM billing_reconciliation_entry e
                     WHERE e.pg_order_id = a.pg_order_id AND e.status = 'PG_ONLY'
                       AND e.refund_request_id IS NULL) AS resolved
              FROM billing_charge_attempt a
              JOIN billing_invoice i ON i.id = a.invoice_id
             WHERE i.office_id = :office AND a.result = 'FAILED'
            """)
        .param("office", officeId)
        .query(
            (rs, row) -> {
              Boolean resolved = rs.getObject("resolved", Boolean.class);
              return resolved == null
                  ? !FailureCategories.isConfirmedDecline(rs.getString("failure_reason"))
                  : !resolved;
            })
        .list()
        .contains(true);
  }

  private boolean exists(String sql, long officeId) {
    return Boolean.TRUE.equals(
        jdbcClient.sql(sql).param("office", officeId).query(Boolean.class).single());
  }

  private void requireOffice(long officeId) {
    boolean exists =
        Boolean.TRUE.equals(
            jdbcClient
                .sql("SELECT EXISTS (SELECT FROM office WHERE id = :id)")
                .param("id", officeId)
                .query(Boolean.class)
                .single());
    if (!exists) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
