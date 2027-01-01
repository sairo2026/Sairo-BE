package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;

@RequiredArgsConstructor
public class UnapprovedOfficeCharges {

  public static final String PAYMENT_IN_FLIGHT = ". 진행 중 결제 있음. 취소 뒤 승인됐는지 보고 환불을 판단해야 함";

  private static final String STOPPED =
      """
      SELECT s.id AS subscription_id, s.status, due.at AS due_at,
             r.status = 'APPROVED' AS approved_again
        FROM subscription s
        JOIN office_registration r ON r.resulting_office_id = s.office_id
        LEFT JOIN LATERAL (
             SELECT COALESCE(i.next_retry_at,
                             (SELECT max(a.attempted_at) FROM billing_charge_attempt a
                               WHERE a.invoice_id = i.id)) AS at
               FROM billing_invoice i
              WHERE i.subscription_id = s.id
                AND s.status IN ('PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')
                AND i.status IN ('FAILED', 'PROCESSING', 'VERIFYING')
              ORDER BY i.id DESC LIMIT 1) retry ON TRUE
       CROSS JOIN LATERAL (
             SELECT CASE s.status
                      WHEN 'TRIAL' THEN s.first_billing_scheduled_at
                      WHEN 'ACTIVE' THEN s.current_period_end
                      WHEN 'PRE_PAYMENT' THEN s.pre_payment_since
                      ELSE COALESCE(retry.at, s.past_due_since)
                    END AS at) due
       WHERE s.status IN ('TRIAL', 'ACTIVE', 'PRE_PAYMENT', 'PAST_DUE_GRACE', 'PAST_DUE_RESTRICTED')
         AND NOT billing_internal_test_office(s.office_id)
         AND (r.status <> 'APPROVED'
              OR EXISTS (
                  SELECT 1 FROM office_registration_status_history revoked
                   WHERE revoked.registration_id = r.id AND revoked.to_status = 'REVOKED'
                     AND NOT EXISTS (
                         SELECT 1 FROM office_registration_status_history approved
                          WHERE approved.registration_id = r.id AND approved.to_status = 'APPROVED'
                            AND approved.id > revoked.id AND approved.created_at <= due.at)))
      """;

  private static final String REFUSED =
      """
      SELECT 1
        FROM subscription s
        JOIN office_registration r ON r.resulting_office_id = s.office_id
       WHERE r.status <> 'APPROVED' AND NOT billing_internal_test_office(s.office_id)
         AND s.id = :subscription
      """;

  private static final String REVOKED =
      """
      SELECT s.id AS subscription_id, s.office_id, s.status AS subscription_status, r.revoked_at,
             orders.pending OR EXISTS (
                 SELECT 1 FROM billing_charge_attempt a
                   JOIN billing_invoice i ON i.id = a.invoice_id
                  WHERE i.subscription_id = s.id AND a.resolved_at > r.revoked_at
                    AND a.failure_reason IS DISTINCT FROM CAST(:notSent AS text)) AS sending
        FROM subscription s
        JOIN office_registration r ON r.resulting_office_id = s.office_id
       CROSS JOIN LATERAL (
             SELECT s.id IN (\
      """
          + HeldChargeOrders.HELD_SUBSCRIPTIONS
          + """
                 ) OR EXISTS (
                     SELECT 1 FROM billing_charge_attempt a
                       JOIN billing_invoice i ON i.id = a.invoice_id
                      WHERE i.subscription_id = s.id
                        AND a.result IN ('PROCESSING', 'VERIFYING')) AS pending) orders
           WHERE r.status = 'REVOKED' AND (s.status <> 'ENDED' OR orders.pending)
             AND NOT billing_internal_test_office(s.office_id)
          """;

  private static final Map<String, Object> REVOKED_PARAMS =
      Map.of(
          "closed", FailureCategories.closedUnpaidCodes(), "notSent", FailureCategories.NOT_SENT);

  private static final String CANCELLED =
      """
      COALESCE((SELECT c.effective_at <= :now FROM subscription_cancellation c
                 WHERE c.subscription_id = s.id AND\s\
      """
          + StandingCancellations.STANDING
          + """
                 ORDER BY c.id DESC LIMIT 1), FALSE)
          """;

  private final JdbcClient jdbcClient;

  public record StoppedCharge(
      long subscriptionId, String status, Instant dueAt, boolean approvedAgain) {

    public String detail() {
      return (approvedAgain
              ? "청구 예정 시각이 지난 뒤 사무소 인증이 다시 승인돼 자동 청구를 보내지 않음. 밀린 기간의 처리를 정해야 함"
              : "사무소 인증이 승인 상태가 아니어서 자동 청구를 보내지 않음. 미납 제한과 종료도 멈춤")
          + ". 구독 상태 "
          + status
          + " 청구 기준 시각 "
          + dueAt;
    }
  }

  public record RevokedOffice(
      long officeId, String subscriptionStatus, Instant revokedAt, boolean paymentInFlight) {

    public String detail() {
      return "사무소 인증을 취소해 직접 처리가 필요함. 남은 기간 환불 안내가 대표에게 나감. 환불 접수와 구독 처리를 확인해야 함. 사무소 "
          + officeId
          + " 구독 상태 "
          + subscriptionStatus
          + (paymentInFlight ? PAYMENT_IN_FLIGHT : "");
    }
  }

  public record StoppedSubscriptions(Set<Long> all, Set<Long> withoutCancellation) {}

  public List<RevokedOffice> revokedOffices() {
    return jdbcClient
        .sql(
            REVOKED
                + " AND "
                + IncidentCondition.notClosedByOperator(
                    "CAST(:title AS text) || s.office_id", "r.revoked_at")
                + " ORDER BY s.office_id")
        .params(REVOKED_PARAMS)
        .param("title", ReconciliationAlertService.REVOKED_OFFICE_TITLE)
        .param("recovery", ReconciliationAlertService.AUTO_RECOVERED)
        .query((row, n) -> revokedOffice(row))
        .list();
  }

  public void recordRevocation(long officeId) {
    jdbcClient
        .sql(REVOKED + " AND s.office_id = :office")
        .params(REVOKED_PARAMS)
        .param("office", officeId)
        .query((row, n) -> revokedOffice(row))
        .optional()
        .ifPresent(this::insertIncident);
  }

  /** 인증 취소가 계속된 사무소는 닫지 않는다. 해제한 건만 같은 문장에서 복구 통지를 등록한다. */
  public int recover(long incidentId, Instant now, String job, String key) {
    return jdbcClient
        .sql(
            """
            WITH closed AS (
            UPDATE incident_log SET status = 'RECOVERED', recovered_at = :now,
                   summary = COALESCE(summary, '') || CAST(:recovery AS text)
             WHERE id = :id AND status IN ('DETECTED', 'CONFIRMED', 'RESPONDING')
               AND NOT EXISTS (
                   SELECT 1 FROM (\
            """
                + REVOKED
                + """
                       ) revoked WHERE incident_log.title = CAST(:title AS text) || revoked.office_id)
                RETURNING id)
                INSERT INTO system_job_run (job_name, idempotency_key, status, scheduled_at,
                    started_at, error_code)
                SELECT CAST(:job AS text), CAST(:key AS text), 'FAILED',
                       CAST(:now AS timestamptz), CAST(:now AS timestamptz), 'RECOVERY_MAIL_PENDING'
                  FROM closed
                """)
        .params(REVOKED_PARAMS)
        .param("now", Timestamp.from(now))
        .param("recovery", ReconciliationAlertService.AUTO_RECOVERED)
        .param("id", incidentId)
        .param("title", ReconciliationAlertService.REVOKED_OFFICE_TITLE)
        .param("job", job)
        .param("key", key)
        .update();
  }

  private void insertIncident(RevokedOffice revoked) {
    jdbcClient
        .sql(
            """
            INSERT INTO incident_log (title, affected_services, status, detected_at, summary)
            SELECT CAST(:title AS text), CAST(:services AS text), 'DETECTED',
                   CAST(:revoked AS timestamptz), CAST(:summary AS text)
             WHERE NOT EXISTS (
                   SELECT 1 FROM incident_log
                    WHERE title = :title AND status IN ('DETECTED', 'CONFIRMED', 'RESPONDING'))
            """)
        .param("title", ReconciliationAlertService.REVOKED_OFFICE_TITLE + revoked.officeId())
        .param("services", ReconciliationAlertService.AFFECTED_SERVICES)
        .param("revoked", Timestamp.from(revoked.revokedAt()))
        .param("summary", ReconciliationAlertService.Severity.HIGH + " " + revoked.detail())
        .update();
  }

  public StoppedSubscriptions stopped(Instant now) {
    Set<Long> all = new HashSet<>();
    Set<Long> withoutCancellation = new HashSet<>();
    jdbcClient
        .sql(
            "SELECT s.id, "
                + CANCELLED
                + " AS cancelled FROM (SELECT subscription_id AS id FROM ("
                + STOPPED
                + ") stopped) s")
        .param("now", Timestamp.from(now))
        .query(
            row -> {
              all.add(row.getLong("id"));
              if (!row.getBoolean("cancelled")) {
                withoutCancellation.add(row.getLong("id"));
              }
            });
    return new StoppedSubscriptions(all, withoutCancellation);
  }

  public boolean refuses(long subscriptionId) {
    return jdbcClient
        .sql("SELECT EXISTS (" + REFUSED + ")")
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public boolean stops(long subscriptionId) {
    return jdbcClient
        .sql("SELECT EXISTS (" + STOPPED + " AND s.id = :subscription)")
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public List<StoppedCharge> due(Instant now) {
    return jdbcClient
        .sql(STOPPED + " AND s.status <> 'PRE_PAYMENT' AND due.at <= :now ORDER BY s.id")
        .param("now", Timestamp.from(now))
        .query((row, n) -> stoppedCharge(row))
        .list();
  }

  private RevokedOffice revokedOffice(ResultSet row) throws SQLException {
    return new RevokedOffice(
        row.getLong("office_id"),
        row.getString("subscription_status"),
        row.getTimestamp("revoked_at").toInstant(),
        row.getBoolean("sending"));
  }

  private static StoppedCharge stoppedCharge(ResultSet row) throws SQLException {
    return new StoppedCharge(
        row.getLong("subscription_id"),
        row.getString("status"),
        row.getTimestamp("due_at").toInstant(),
        row.getBoolean("approved_again"));
  }
}
