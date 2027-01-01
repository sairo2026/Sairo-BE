package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.BillingCustomer;
import com.sairo.be.domain.billing.repository.LateFirstPayments;
import com.sairo.be.domain.billing.repository.StandingCancellations;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** 결제 안내 메일에 쓰는 계약·혜택·결제수단·해지 예약 값을 DB의 서버 확정 데이터에서 읽는다. */
@Profile("!migrate")
@Component
public class BillingNoticeFacts {

  public record PaymentContext(
      boolean firstPayment,
      String planName,
      Integer memberLimit,
      String cardIssuer,
      String cardLast4,
      Instant freeEndsAt,
      Long normalMonthlyAmount,
      boolean cancellationScheduled,
      boolean renewalStopped) {}

  private final JdbcClient jdbc;

  public BillingNoticeFacts(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<String> planDisplayName(String planCode) {
    return jdbc.sql("SELECT display_name FROM billing_seat_plan WHERE code = :code")
        .param("code", planCode)
        .query(String.class)
        .optional();
  }

  public PaymentContext payment(long officeId, long subscriptionId, long invoiceId) {
    boolean first =
        Boolean.TRUE.equals(
            jdbc.sql(
                    "SELECT NOT EXISTS (SELECT 1 FROM billing_invoice p WHERE p.subscription_id ="
                        + " :subscription AND p.id <> :invoice AND p.paid_at IS NOT NULL)")
                .param("subscription", subscriptionId)
                .param("invoice", invoiceId)
                .query(Boolean.class)
                .single());
    Optional<String[]> plan =
        jdbc.sql(
                "SELECT s.display_name, c.member_limit FROM billing_flat_rate_contract c JOIN"
                    + " billing_seat_plan s ON s.code = c.plan_code WHERE c.office_id = :office"
                    + " ORDER BY c.confirmed_at DESC LIMIT 1")
            .param("office", officeId)
            .query((rs, i) -> new String[] {rs.getString(1), String.valueOf(rs.getInt(2))})
            .optional();
    Optional<String[]> card =
        jdbc.sql(
                "SELECT card_issuer, card_last4, billing_key_registered_at FROM billing_customer"
                    + " WHERE office_id = :office AND billing_key_encrypted IS NOT NULL"
                    + " AND (NOT EXISTS (SELECT 1 FROM billing_charge_attempt a"
                    + " WHERE a.invoice_id = :invoice)"
                    + " OR billing_key_registered_at <= (SELECT max(a.attempted_at)"
                    + " FROM billing_charge_attempt a WHERE a.invoice_id = :invoice))")
            .param("office", officeId)
            .param("invoice", invoiceId)
            .query(
                (rs, i) ->
                    new String[] {
                      rs.getString(1),
                      BillingCustomer.trustedLastFour(
                          rs.getString(2),
                          rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant())
                    })
            .optional();
    Optional<Object[]> benefit =
        jdbc.sql(
                "SELECT normal_monthly_amount_won, free_period_ends_at FROM"
                    + " billing_launch_paid_promotion_benefit WHERE first_invoice_id = :invoice")
            .param("invoice", invoiceId)
            .query((rs, i) -> new Object[] {rs.getLong(1), rs.getTimestamp(2)})
            .optional();
    boolean cancelled =
        Boolean.TRUE.equals(
            jdbc.sql(
                    "SELECT EXISTS (SELECT 1 FROM subscription_cancellation c WHERE"
                        + " c.subscription_id = :subscription AND "
                        + StandingCancellations.STANDING
                        + ")")
                .param("subscription", subscriptionId)
                .query(Boolean.class)
                .single());
    return new PaymentContext(
        first,
        plan.map(value -> value[0]).orElse(null),
        plan.map(value -> Integer.valueOf(value[1])).orElse(null),
        card.map(value -> value[0]).orElse(null),
        card.map(value -> value[1]).orElse(null),
        benefit.map(value -> ((Timestamp) value[1]).toInstant()).orElse(null),
        benefit.map(value -> (Long) value[0]).orElse(null),
        cancelled,
        renewalStopped(subscriptionId));
  }

  public boolean renewalStopped(long subscriptionId) {
    return new LateFirstPayments(jdbc).stopsRenewal(subscriptionId);
  }
}
