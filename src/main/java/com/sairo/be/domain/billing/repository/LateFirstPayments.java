package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;

@RequiredArgsConstructor
public class LateFirstPayments {

  public static final Duration LATE_AFTER = Duration.ofDays(1);

  private static final String LATE =
      """
      SELECT s.id AS subscription_id, i.id AS invoice_id,
             COALESCE(b.paid_period_starts_at,
                      CASE WHEN i.service_period_end IS NOT NULL THEN i.paid_at END,
                      i.billing_period_start) AS billing_period_start,
             late.confirmed_at, s.current_period_end
        FROM subscription s
        JOIN billing_invoice i ON i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
        LEFT JOIN billing_launch_paid_promotion_benefit b ON b.first_invoice_id = i.id
        LEFT JOIN LATERAL (
             SELECT max(c.confirmed_at) AS started_at FROM billing_flat_rate_contract c
              WHERE c.office_id = s.office_id AND c.contract_round > 1) again ON TRUE
        JOIN LATERAL (
             SELECT max(GREATEST(i.paid_at, a.resolved_at)) AS confirmed_at
               FROM billing_charge_attempt a
              WHERE a.invoice_id = i.id AND a.result = 'SUCCESS'
                AND a.attempted_at <= GREATEST(i.paid_at, a.resolved_at) - make_interval(secs => :late)
        ) late ON late.confirmed_at IS NOT NULL
       WHERE s.status = 'ACTIVE' AND i.paid_at IS NOT NULL
         AND (again.started_at IS NULL OR i.billing_period_start >= again.started_at)
         AND s.current_period_end <= COALESCE(b.free_period_ends_at, i.service_period_end, i.billing_period_end)
         AND NOT EXISTS (
             SELECT 1 FROM billing_invoice earlier
              WHERE earlier.subscription_id = s.id AND earlier.invoice_kind = 'SUBSCRIPTION'
                AND earlier.id <> i.id AND earlier.paid_at < i.paid_at
                AND (again.started_at IS NULL
                     OR earlier.billing_period_start >= again.started_at))
      """;

  private final JdbcClient jdbcClient;

  public record LatePayment(
      long subscriptionId,
      long invoiceId,
      Instant periodStart,
      Instant confirmedAt,
      Instant currentPeriodEnd) {

    public String detail() {
      return "첫 결제 승인이 늦게 확인돼 자동 갱신을 멈춤. 청구서 "
          + invoiceId
          + " 이용 시작 "
          + periodStart
          + " 승인 확인 "
          + confirmedAt
          + " 이용 종료 "
          + currentPeriodEnd
          + ". 쓰지 못한 기간만큼 이용 기간을 옮겨야 함";
    }
  }

  public List<LatePayment> all() {
    return jdbcClient
        .sql(LATE + " ORDER BY s.id")
        .param("late", LATE_AFTER.toSeconds())
        .query((row, n) -> latePayment(row))
        .list();
  }

  public boolean stopsRenewal(long subscriptionId) {
    return find(subscriptionId).isPresent();
  }

  public void recordIncident(long subscriptionId, Instant now) {
    find(subscriptionId)
        .ifPresent(
            late ->
                jdbcClient
                    .sql(
                        """
                        INSERT INTO incident_log
                               (title, affected_services, status, detected_at, summary)
                        SELECT CAST(:title AS text), CAST(:services AS text), 'DETECTED',
                               CAST(:now AS timestamptz),
                               CAST(:summary AS text)
                         WHERE NOT EXISTS (
                               SELECT 1 FROM incident_log
                                WHERE title = :title
                                  AND status IN ('DETECTED', 'CONFIRMED', 'RESPONDING'))
                        """)
                    .param("title", ReconciliationAlertService.stoppedRenewalTitle(subscriptionId))
                    .param("services", ReconciliationAlertService.AFFECTED_SERVICES)
                    .param("now", Timestamp.from(now))
                    .param(
                        "summary", ReconciliationAlertService.Severity.HIGH + " " + late.detail())
                    .update());
  }

  private Optional<LatePayment> find(long subscriptionId) {
    return jdbcClient
        .sql(LATE + " AND s.id = :subscription ORDER BY i.id LIMIT 1")
        .param("late", LATE_AFTER.toSeconds())
        .param("subscription", subscriptionId)
        .query((row, n) -> latePayment(row))
        .optional();
  }

  private static LatePayment latePayment(ResultSet row) throws SQLException {
    return new LatePayment(
        row.getLong("subscription_id"),
        row.getLong("invoice_id"),
        instant(row.getTimestamp("billing_period_start")),
        instant(row.getTimestamp("confirmed_at")),
        instant(row.getTimestamp("current_period_end")));
  }

  private static Instant instant(Timestamp timestamp) {
    return timestamp.toInstant();
  }
}
