package com.sairo.be.domain.billing.repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;

@RequiredArgsConstructor
public class LateFirstPayments {

  public static final Duration LATE_AFTER = Duration.ofDays(1);

  private static final String LATE =
      """
      SELECT s.id AS subscription_id, i.id AS invoice_id, i.billing_period_start, i.paid_at,
             s.current_period_end
        FROM subscription s
        JOIN billing_invoice i ON i.subscription_id = s.id AND i.invoice_kind = 'SUBSCRIPTION'
        JOIN billing_flat_rate_paid_consent pc ON pc.purchase_consent_id = i.purchase_consent_id
        JOIN billing_flat_rate_contract c ON c.id = pc.contract_id
         AND c.kind IN ('GENERAL_FIRST_PAID', 'LAUNCH_PAID_PROMOTION')
        LEFT JOIN billing_launch_paid_promotion_benefit b ON b.first_invoice_id = i.id
       WHERE s.status = 'ACTIVE' AND i.paid_at IS NOT NULL
         AND s.current_period_end <= COALESCE(b.free_period_ends_at, i.billing_period_end)
         AND EXISTS (
             SELECT 1 FROM billing_charge_attempt a
              WHERE a.invoice_id = i.id AND a.result = 'SUCCESS'
                AND a.attempted_at <= i.paid_at - make_interval(secs => :late))
         AND NOT EXISTS (
             SELECT 1 FROM billing_invoice earlier
              WHERE earlier.subscription_id = s.id AND earlier.invoice_kind = 'SUBSCRIPTION'
                AND earlier.id <> i.id AND earlier.paid_at < i.paid_at)
      """;

  private final JdbcClient jdbcClient;

  public record LatePayment(
      long subscriptionId,
      long invoiceId,
      Instant periodStart,
      Instant paidAt,
      Instant currentPeriodEnd) {}

  public List<LatePayment> all() {
    return jdbcClient
        .sql(LATE + " ORDER BY s.id")
        .param("late", LATE_AFTER.toSeconds())
        .query(
            (row, n) ->
                new LatePayment(
                    row.getLong("subscription_id"),
                    row.getLong("invoice_id"),
                    instant(row.getTimestamp("billing_period_start")),
                    instant(row.getTimestamp("paid_at")),
                    instant(row.getTimestamp("current_period_end"))))
        .list();
  }

  public boolean stopsRenewal(long subscriptionId) {
    return jdbcClient
        .sql("SELECT EXISTS (" + LATE + " AND s.id = :subscription)")
        .param("late", LATE_AFTER.toSeconds())
        .param("subscription", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  private static Instant instant(Timestamp timestamp) {
    return timestamp.toInstant();
  }
}
