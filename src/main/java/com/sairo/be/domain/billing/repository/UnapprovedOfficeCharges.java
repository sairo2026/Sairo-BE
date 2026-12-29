package com.sairo.be.domain.billing.repository;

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

  private static StoppedCharge stoppedCharge(ResultSet row) throws SQLException {
    return new StoppedCharge(
        row.getLong("subscription_id"),
        row.getString("status"),
        row.getTimestamp("due_at").toInstant(),
        row.getBoolean("approved_again"));
  }
}
