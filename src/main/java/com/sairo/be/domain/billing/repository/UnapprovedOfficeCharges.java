package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;

@RequiredArgsConstructor
public class UnapprovedOfficeCharges {

  private static final String STOPPED =
      """
      SELECT s.id AS subscription_id, s.status, due.at AS due_at,
             r.status = 'APPROVED' AS approved_again
        FROM subscription s
        JOIN office_registration r ON r.resulting_office_id = s.office_id
       CROSS JOIN LATERAL (
             SELECT CASE s.status
                      WHEN 'TRIAL' THEN s.first_billing_scheduled_at
                      WHEN 'ACTIVE' THEN s.current_period_end
                      WHEN 'PRE_PAYMENT' THEN s.pre_payment_since
                      ELSE s.past_due_since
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

  private static final String REVOKED =
      """
      SELECT s.office_id, s.status AS subscription_status, r.revoked_at
        FROM subscription s
        JOIN office_registration r ON r.resulting_office_id = s.office_id
       WHERE r.status = 'REVOKED' AND s.status <> 'ENDED'
         AND NOT billing_internal_test_office(s.office_id)
         AND NOT EXISTS (
             SELECT 1 FROM incident_log handled
              WHERE handled.title = CAST(:title AS text) || s.office_id
                AND handled.status IN ('RECOVERED', 'CLOSED')
                AND handled.detected_at >= r.revoked_at)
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

  public record RevokedOffice(long officeId, String subscriptionStatus, Instant revokedAt) {

    public String detail() {
      return "사무소 인증을 취소해 직접 처리가 필요함. 남은 기간 환불 안내가 대표에게 나감. 환불 접수와 구독 처리를 확인해야 함. 사무소 "
          + officeId
          + " 구독 상태 "
          + subscriptionStatus;
    }
  }

  public List<RevokedOffice> revokedOffices() {
    return jdbcClient
        .sql(REVOKED + " ORDER BY s.office_id")
        .param("title", ReconciliationAlertService.REVOKED_OFFICE_TITLE)
        .query((row, n) -> revokedOffice(row))
        .list();
  }

  public void recordRevocation(long officeId) {
    jdbcClient
        .sql(REVOKED + " AND s.office_id = :office")
        .param("title", ReconciliationAlertService.REVOKED_OFFICE_TITLE)
        .param("office", officeId)
        .query((row, n) -> revokedOffice(row))
        .optional()
        .ifPresent(this::insertIncident);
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

  public Set<Long> subscriptionIds() {
    return new HashSet<>(
        jdbcClient
            .sql("SELECT subscription_id FROM (" + STOPPED + ") stopped")
            .query(Long.class)
            .list());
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

  private static RevokedOffice revokedOffice(ResultSet row) throws SQLException {
    return new RevokedOffice(
        row.getLong("office_id"),
        row.getString("subscription_status"),
        row.getTimestamp("revoked_at").toInstant());
  }

  private static StoppedCharge stoppedCharge(ResultSet row) throws SQLException {
    return new StoppedCharge(
        row.getLong("subscription_id"),
        row.getString("status"),
        row.getTimestamp("due_at").toInstant(),
        row.getBoolean("approved_again"));
  }
}
