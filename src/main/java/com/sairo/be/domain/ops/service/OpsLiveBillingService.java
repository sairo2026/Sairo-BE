package com.sairo.be.domain.ops.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.billing.service.LiveBillingOpenings;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.ops.dto.request.OpsLiveBillingRequests.LiveBillingCloseRequest;
import com.sairo.be.domain.ops.dto.request.OpsLiveBillingRequests.LiveBillingOpenRequest;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.servlet.http.HttpSession;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 사무소 단위 실결제 개방이다. 환경 허용 목록에 더해 운영자가 사유와 함께 사무소를 열고 닫으며, 이력 행만 덧붙이고 감사 로그를 같은 트랜잭션에 남긴다. 개방한 사무소는
 * 수동 결제만 가능하고 자동 청구 배치는 전체 개방 스위치만 따른다.
 */
@Profile("!migrate")
@Service
public class OpsLiveBillingService {

  private static final String OPEN = "OPEN";
  private static final String CLOSE = "CLOSE";
  private static final String LOCK_PREFIX = LiveBillingOpenings.LOCK_PREFIX;

  private final JdbcClient jdbcClient;
  private final LiveChargingGuard guard;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public OpsLiveBillingService(
      JdbcClient jdbcClient,
      LiveChargingGuard guard,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorStepUpState stepUp,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.jdbcClient = jdbcClient;
    this.guard = guard;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  public record LiveBillingOffice(
      long officeId,
      String officeName,
      boolean open,
      boolean allowedByEnvironment,
      boolean firstPaymentCompleted,
      String lastAction,
      OffsetDateTime recordedAt,
      String reason) {}

  private static final String SELECT_OFFICE =
      """
      SELECT o.id AS office_id, o.name AS office_name, e.action, e.recorded_at, e.reason,
             (EXISTS (SELECT 1 FROM billing_invoice i
                       WHERE i.office_id = o.id AND i.invoice_kind = 'SUBSCRIPTION'
                         AND i.paid_at IS NOT NULL)
              OR EXISTS (SELECT 1 FROM subscription s
                          WHERE s.office_id = o.id
                            AND s.status IN ('ACTIVE', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')))
               AS first_payment_completed
        FROM office o
        LEFT JOIN LATERAL (
            SELECT x.action, x.recorded_at, x.reason
              FROM billing_live_office_opening_event x
             WHERE x.office_id = o.id
             ORDER BY x.id DESC LIMIT 1) e ON true
      """;

  @Transactional(readOnly = true)
  public List<LiveBillingOffice> list() {
    return jdbcClient
        .sql(
            SELECT_OFFICE
                + """
                 WHERE o.id IN (SELECT DISTINCT office_id FROM billing_live_office_opening_event)
                   AND e.action = 'OPEN'
                 ORDER BY o.id
                """)
        .query((rs, row) -> map(rs))
        .list();
  }

  @Transactional(readOnly = true)
  public LiveBillingOffice get(long officeId) {
    return read(officeId);
  }

  @Transactional
  public LiveBillingOffice open(
      long operatorId, long officeId, LiveBillingOpenRequest body, HttpSession session) {
    requireBilling(operatorId);
    stepUp.require(session);
    requireOpenableOffice(officeId);
    guard.requireEligibleInternalTestOpening(officeId);
    advisoryLock.lockForTransaction(LOCK_PREFIX + officeId);
    if (read(officeId).open()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    record(operatorId, officeId, OPEN, body.reason());
    return read(officeId);
  }

  @Transactional
  public LiveBillingOffice close(
      long operatorId, long officeId, LiveBillingCloseRequest body, HttpSession session) {
    requireBilling(operatorId);
    stepUp.require(session);
    advisoryLock.lockForTransaction(LOCK_PREFIX + officeId);
    LiveBillingOffice current = read(officeId);
    if (!current.open()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (current.firstPaymentCompleted()
        && !Boolean.TRUE.equals(body.confirmOpenPaidSubscription())) {
      throw new BusinessException(ErrorCode.LIVE_BILLING_CLOSE_CONFIRMATION_REQUIRED);
    }
    record(operatorId, officeId, CLOSE, body.reason());
    return read(officeId);
  }

  private void record(long operatorId, long officeId, String action, String reason) {
    String normalized = reason.strip();
    jdbcClient
        .sql(
            """
            INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)
            VALUES (:office, :action, :operator, :reason)
            """)
        .param("office", officeId)
        .param("action", action)
        .param("operator", operatorId)
        .param("reason", normalized)
        .update();
    auditLog.insert(
        operatorId,
        "LIVE_BILLING_OFFICE_" + action,
        "OFFICE",
        officeId,
        normalized,
        clock.instant());
  }

  private LiveBillingOffice read(long officeId) {
    return jdbcClient
        .sql(SELECT_OFFICE + " WHERE o.id = :office")
        .param("office", officeId)
        .query((rs, row) -> map(rs))
        .optional()
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private LiveBillingOffice map(ResultSet rs) throws SQLException {
    long officeId = rs.getLong("office_id");
    String action = rs.getString("action");
    Timestamp recordedAt = rs.getTimestamp("recorded_at");
    return new LiveBillingOffice(
        officeId,
        rs.getString("office_name"),
        OPEN.equals(action),
        guard.allowedByEnvironment(officeId),
        rs.getBoolean("first_payment_completed"),
        action,
        recordedAt == null ? null : toDisplayOffset(recordedAt.toInstant()),
        rs.getString("reason"));
  }

  private void requireOpenableOffice(long officeId) {
    // 인증 회수와 같은 신청 행에서 직렬화한다. 전용 내부 시험 사무소는 별도 승인 경로를 쓴다.
    boolean revoked =
        jdbcClient
            .sql(
                "SELECT status <> 'APPROVED' FROM office_registration WHERE resulting_office_id"
                    + " = :id FOR UPDATE")
            .param("id", officeId)
            .query(Boolean.class)
            .optional()
            .orElse(false);
    if (revoked) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Boolean closed =
        jdbcClient
            .sql("SELECT closed_at IS NOT NULL FROM office WHERE id = :id FOR SHARE")
            .param("id", officeId)
            .query(Boolean.class)
            .optional()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (closed) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
  }

  private void requireBilling(long operatorId) {
    if (!accounts.isActiveWithRole(operatorId, OperatorRole.BILLING)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }
}
