package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.support.TimeRules;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@RequiredArgsConstructor
@Repository
public class HeldChargeOrders {

  private static final String ORDER_COLUMNS =
      """
      SELECT a.id AS attempt_id, i.id AS invoice_id, i.subscription_id, i.office_id, i.amount,
             a.pg_order_id, a.attempted_at, a.pg_environment, a.pg_merchant_id,
             a.pg_credential_ref, open_entry.id AS entry_id, open_entry.business_date
        FROM billing_charge_attempt a
        JOIN billing_invoice i ON i.id = a.invoice_id
        LEFT JOIN LATERAL (
             SELECT e.id, e.business_date, e.status FROM billing_reconciliation_entry e
              WHERE e.pg_order_id = a.pg_order_id AND e.refund_request_id IS NULL
                AND e.status IN ('PG_ONLY', 'VERIFYING') AND e.resolved_at IS NULL
              ORDER BY (e.status = 'PG_ONLY') DESC, e.id DESC LIMIT 1) open_entry ON TRUE
      """;

  private static final String HELD =
      """
       WHERE (a.result = 'VERIFYING'
              OR (a.result = 'FAILED' AND open_entry.status = 'PG_ONLY')
              OR (a.result = 'FAILED' AND i.status IN ('FAILED', 'CANCELLED')
                  AND COALESCE(a.failure_reason, '') NOT IN (:closed)))
      """;

  private final JdbcClient jdbcClient;

  public record Order(
      long attemptId,
      long invoiceId,
      long subscriptionId,
      long officeId,
      long amount,
      String orderId,
      Instant attemptedAt,
      PgProvenance provenance,
      Long entryId,
      LocalDate entryDate) {}

  public List<Order> all() {
    return held("", 0);
  }

  public Optional<Order> byOrder(String orderId) {
    return jdbcClient
        .sql(ORDER_COLUMNS + HELD + " AND a.pg_order_id = :order")
        .param("closed", FailureCategories.confirmedDeclineCodes())
        .param("order", orderId)
        .query(HeldChargeOrders::map)
        .optional();
  }

  public boolean onInvoice(long invoiceId) {
    return !held(" AND i.id = :id", invoiceId).isEmpty();
  }

  public boolean onSubscription(long subscriptionId) {
    return !held(" AND i.subscription_id = :id", subscriptionId).isEmpty();
  }

  public List<Order> onInvoices(Collection<Long> invoiceIds) {
    if (invoiceIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(ORDER_COLUMNS + HELD + " AND i.id IN (:ids) ORDER BY a.id")
        .param("closed", FailureCategories.confirmedDeclineCodes())
        .param("ids", invoiceIds)
        .query(HeldChargeOrders::map)
        .list();
  }

  public List<Long> invoicesBlockingPayment(long subscriptionId, boolean wholeSubscription) {
    String scope =
        wholeSubscription
            ? " AND i.subscription_id = :id"
            : " AND i.subscription_id = :id"
                + " AND i.status IN ('UNBILLED', 'PROCESSING', 'VERIFYING', 'FAILED')";
    return held(scope, subscriptionId).stream().map(Order::invoiceId).distinct().toList();
  }

  public boolean onOffice(long officeId) {
    return !held(" AND i.office_id = :id", officeId).isEmpty();
  }

  private List<Order> held(String scope, long id) {
    return jdbcClient
        .sql(ORDER_COLUMNS + HELD + scope + " ORDER BY a.id")
        .param("closed", FailureCategories.confirmedDeclineCodes())
        .param("id", id)
        .query(HeldChargeOrders::map)
        .list();
  }

  public List<Order> releasedOnInvoice(long invoiceId) {
    return released(" AND i.id = :id", invoiceId);
  }

  public List<Order> releasedOnSubscription(long subscriptionId) {
    return released(" AND i.subscription_id = :id", subscriptionId);
  }

  private List<Order> released(String scope, long id) {
    return jdbcClient
        .sql(
            ORDER_COLUMNS
                + " WHERE a.result = 'FAILED' AND a.failure_reason = :released"
                + scope
                + " ORDER BY a.id")
        .param("released", FailureCategories.RELEASED_BY_OPERATOR)
        .param("id", id)
        .query(HeldChargeOrders::map)
        .list();
  }

  public boolean isReleased(String orderId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_charge_attempt WHERE pg_order_id = :order"
                + " AND result = 'FAILED' AND failure_reason = :released)")
        .param("order", orderId)
        .param("released", FailureCategories.RELEASED_BY_OPERATOR)
        .query(Boolean.class)
        .single();
  }

  public void open(String orderId, long invoiceId, long officeId, long amount, Instant now) {
    insertUnlessOpen(
        "VERIFYING", orderId, invoiceId, officeId, amount, null, TimeRules.displayDate(now));
  }

  public void approvalFound(
      String orderId, long invoiceId, long officeId, Long approvedAmount, LocalDate date) {
    insertUnlessOpen("PG_ONLY", orderId, invoiceId, officeId, null, approvedAmount, date);
  }

  private void insertUnlessOpen(
      String status,
      String orderId,
      long invoiceId,
      long officeId,
      Long internalAmount,
      Long approvedAmount,
      LocalDate date) {
    boolean open =
        jdbcClient
            .sql(
                """
                SELECT EXISTS (
                    SELECT 1 FROM billing_reconciliation_entry
                     WHERE pg_order_id = :order AND refund_request_id IS NULL
                       AND status IN (:status, 'PG_ONLY') AND resolved_at IS NULL)
                """)
            .param("order", orderId)
            .param("status", status)
            .query(Boolean.class)
            .single();
    if (open) {
      return;
    }
    int inserted =
        jdbcClient
            .sql(
                """
                INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,
                    invoice_id, office_id, internal_amount, pg_amount, status)
                VALUES (:date, 'PG_QUERY', :order, :invoice, :office, :internal, :pg, :status)
                """)
            .param("date", date)
            .param("order", orderId)
            .param("invoice", invoiceId)
            .param("office", officeId)
            .param("internal", internalAmount, Types.BIGINT)
            .param("pg", approvedAmount, Types.BIGINT)
            .param("status", status)
            .update();
    if (inserted != 1) {
      throw new IllegalStateException("charge order hold was not recorded");
    }
  }

  public void closeOpen(String orderId, String reason, String evidence, Instant now) {
    jdbcClient
        .sql(
            """
            UPDATE billing_reconciliation_entry
               SET resolved_at = :now, difference_reason = :reason,
                   resolution_evidence = :evidence
             WHERE pg_order_id = :order AND refund_request_id IS NULL
               AND status IN ('PG_ONLY', 'VERIFYING') AND resolved_at IS NULL
            """)
        .param("now", Timestamp.from(now))
        .param("reason", reason)
        .param("evidence", evidence)
        .param("order", orderId)
        .update();
  }

  private static Order map(ResultSet row, int n) throws SQLException {
    String environment = row.getString("pg_environment");
    return new Order(
        row.getLong("attempt_id"),
        row.getLong("invoice_id"),
        row.getLong("subscription_id"),
        row.getLong("office_id"),
        row.getLong("amount"),
        row.getString("pg_order_id"),
        row.getTimestamp("attempted_at").toInstant(),
        PgProvenance.of(
            environment == null ? null : PgEnvironment.valueOf(environment),
            row.getString("pg_merchant_id"),
            row.getString("pg_credential_ref")),
        row.getObject("entry_id", Long.class),
        row.getObject("business_date", LocalDate.class));
  }
}
