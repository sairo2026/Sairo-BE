package com.sairo.be.domain.billing.repository;

import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.support.TimeRules;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Slf4j
@Profile("!migrate")
@RequiredArgsConstructor
@Repository
public class HeldChargeOrders {

  public static final String REFUND_NOT_RECEIVED =
      "같은 청구서에 성공한 결제가 두 건이라 환불을 자동으로 접수하지 않음. 이 청구서의 환불을 실행하면 이 주문이 아니라 성공으로 기록된 다른 주문이 취소됨.";

  private static final String ORDER_COLUMNS =
      """
      SELECT a.id AS attempt_id, i.id AS invoice_id, i.subscription_id, i.office_id, i.amount,
             a.pg_order_id, a.attempted_at, a.pg_environment, a.pg_merchant_id,
             a.pg_credential_ref, open_entry.id AS entry_id, open_entry.business_date,
             COALESCE(open_entry.status = 'PG_ONLY', FALSE) AS approval_recorded,
             """
          + anotherPaymentSucceeded("open_entry")
          + """
             AS another_succeeded
        FROM billing_charge_attempt a
        JOIN billing_invoice i ON i.id = a.invoice_id
        LEFT JOIN LATERAL (
             SELECT e.* FROM billing_reconciliation_entry e
              WHERE e.pg_order_id = a.pg_order_id AND e.refund_request_id IS NULL
                AND e.status IN ('PG_ONLY', 'VERIFYING') AND e.resolved_at IS NULL
              ORDER BY (e.status = 'PG_ONLY') DESC, e.id DESC LIMIT 1) open_entry ON TRUE
      """;

  private static final String HELD =
      """
       WHERE (a.result = 'VERIFYING'
              OR (a.result <> 'SUCCESS' AND open_entry.status = 'PG_ONLY')
              OR (a.result = 'FAILED' AND i.status IN ('FAILED', 'CANCELLED')
                  AND COALESCE(a.failure_reason, '') NOT IN (:closed)))
      """;

  static final String HELD_SUBSCRIPTIONS =
      "SELECT held.subscription_id FROM (" + ORDER_COLUMNS + HELD + ") held";
  private static final String RECONCILIATION_PAGE = " 이동 /ops/billing/reconciliation?businessDate=";
  private static final String INQUIRY_JOB = "billing-charge-inquiry";
  private static final String INQUIRY_KEY = "charge-inquiry:";
  private static final Set<String> SETTLED_AT_PG = Set.of("ABORTED", "EXPIRED");
  private static final Duration INQUIRY_ENDS_WITHIN = Duration.ofMinutes(10);

  private final JdbcClient jdbcClient;

  public record Inquiry(long id, String orderId) {}

  public record OpenApproval(long id, Long amount) {}

  public static final class InquirySuperseded extends RuntimeException {

    private InquirySuperseded(Inquiry inquiry) {
      super("inquiry superseded: " + inquiry.orderId());
    }
  }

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
      LocalDate entryDate,
      boolean approvalRecorded,
      boolean anotherSucceeded) {}

  public static String anotherPaymentSucceeded(String entry) {
    return """
        (%1$s.status = 'PG_ONLY' AND %1$s.resolved_at IS NULL
          AND %1$s.refund_request_id IS NULL AND %1$s.pg_amount IS DISTINCT FROM 0
          AND EXISTS (SELECT 1 FROM billing_charge_attempt paid
                       WHERE paid.invoice_id = %1$s.invoice_id AND paid.result = 'SUCCESS'
                         AND paid.pg_order_id <> %1$s.pg_order_id))
        """
        .formatted(entry);
  }

  public List<Order> all() {
    return held("", 0);
  }

  public Optional<Order> byOrder(String orderId) {
    return jdbcClient
        .sql(ORDER_COLUMNS + HELD + " AND a.pg_order_id = :order")
        .param("closed", FailureCategories.closedUnpaidCodes())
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
        .param("closed", FailureCategories.closedUnpaidCodes())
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

  public boolean automaticChargeMayFollow(long subscriptionId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM subscription WHERE id = :id"
                + " AND status NOT IN ('PRE_PAYMENT', 'ENDED'))")
        .param("id", subscriptionId)
        .query(Boolean.class)
        .single();
  }

  public boolean onOffice(long officeId) {
    return !held(" AND i.office_id = :id", officeId).isEmpty();
  }

  private List<Order> held(String scope, long id) {
    return jdbcClient
        .sql(ORDER_COLUMNS + HELD + scope + " ORDER BY a.id")
        .param("closed", FailureCategories.closedUnpaidCodes())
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

  public List<Order> released() {
    return released("", 0);
  }

  public List<Order> releasedSince(Instant since) {
    return released(" AND a.resolved_at >= :id", Timestamp.from(since));
  }

  private List<Order> released(String scope, Object id) {
    return jdbcClient
        .sql(
            ORDER_COLUMNS
                + " WHERE a.result = 'FAILED' AND a.failure_reason IN (:released)"
                + scope
                + " ORDER BY a.id")
        .param("released", FailureCategories.recheckedAfterClosing())
        .param("id", id)
        .query(HeldChargeOrders::map)
        .list();
  }

  public boolean isReleased(String orderId) {
    return isClosedAs(FailureCategories.recheckedAfterClosing(), orderId);
  }

  public boolean isClosedUnsent(String orderId) {
    return isClosedAs(Set.of(FailureCategories.NOT_SENT), orderId);
  }

  private boolean isClosedAs(Set<String> reasons, String orderId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_charge_attempt WHERE pg_order_id = :order"
                + " AND result = 'FAILED' AND failure_reason IN (:reasons))")
        .param("order", orderId)
        .param("reasons", reasons)
        .query(Boolean.class)
        .single();
  }

  public Inquiry inquiryStarted(String orderId) {
    List<Instant> repeated =
        jdbcClient
            .sql(
                """
                DELETE FROM system_job_run r
                 WHERE r.job_name = :job AND starts_with(r.idempotency_key, :order)
                   AND r.started_at < now() - interval '1 hour'
                   AND EXISTS (SELECT 1 FROM system_job_run first
                                WHERE first.job_name = :job AND first.id < r.id
                                  AND starts_with(first.idempotency_key, :order))
                RETURNING r.started_at
                """)
            .param("job", INQUIRY_JOB)
            .param("order", INQUIRY_KEY + orderId + ":")
            .query((row, n) -> row.getTimestamp("started_at").toInstant())
            .list();
    if (!repeated.isEmpty()) {
      log.warn("결과를 남기지 않은 조회 기록이 거듭 쌓여 가장 처음 것만 남깁니다. orderId={} startedAt={}", orderId, repeated);
    }
    return jdbcClient
        .sql(
            """
            INSERT INTO system_job_run (job_name, idempotency_key, status)
            VALUES (:job, :key, 'RUNNING') RETURNING id
            """)
        .param("job", INQUIRY_JOB)
        .param("key", INQUIRY_KEY + orderId + ":" + UUID.randomUUID())
        .query((row, n) -> new Inquiry(row.getLong("id"), orderId))
        .single();
  }

  public void stillInquiring(Collection<Inquiry> inquiries) {
    if (inquiries.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            """
            UPDATE system_job_run SET started_at = now()
             WHERE id IN (SELECT id FROM system_job_run WHERE id IN (:ids) AND job_name = :job
                             FOR UPDATE SKIP LOCKED)
            """)
        .param("ids", inquiries.stream().map(Inquiry::id).toList())
        .param("job", INQUIRY_JOB)
        .update();
  }

  public boolean isUnfinished(Inquiry inquiry) {
    return jdbcClient
        .sql("SELECT EXISTS (SELECT 1 FROM system_job_run WHERE id = :id AND job_name = :job)")
        .param("id", inquiry.id())
        .param("job", INQUIRY_JOB)
        .query(Boolean.class)
        .single();
  }

  public void requireUnfinished(Inquiry inquiry) {
    if (!isUnfinished(inquiry)) {
      throw new InquirySuperseded(inquiry);
    }
  }

  public void inquiryFinished(Inquiry inquiry) {
    jdbcClient
        .sql("DELETE FROM system_job_run WHERE id = :id AND job_name = :job")
        .param("id", inquiry.id())
        .param("job", INQUIRY_JOB)
        .update();
  }

  public void inquiryFinished(Inquiry inquiry, PaymentResult found) {
    if (found.status() == PaymentStatus.SUCCEEDED
        || (found.status() == PaymentStatus.FAILED
            && found.failureCode() != null
            && SETTLED_AT_PG.contains(found.failureCode()))) {
      inquiryFinishedWithEarlier(inquiry);
      return;
    }
    inquiryFinished(inquiry);
  }

  public void inquiryFinishedWithEarlier(Inquiry inquiry) {
    inquiryFinished(inquiry);
    logForgotten(
        inquiry,
        jdbcClient
            .sql(
                """
                DELETE FROM system_job_run
                 WHERE job_name = :job AND id < :id AND starts_with(idempotency_key, :order)
                RETURNING started_at
                """)
            .param("job", INQUIRY_JOB)
            .param("id", inquiry.id())
            .param("order", INQUIRY_KEY + inquiry.orderId() + ":")
            .query((row, n) -> row.getTimestamp("started_at").toInstant())
            .list());
  }

  public List<Instant> forgetStoppedInquiries(Inquiry later) {
    List<Instant> forgotten =
        jdbcClient
            .sql(
                """
                DELETE FROM system_job_run
                 WHERE job_name = :job AND id < :id AND starts_with(idempotency_key, :order)
                   AND started_at < now() - make_interval(secs => :endsWithin)
                RETURNING started_at
                """)
            .param("endsWithin", INQUIRY_ENDS_WITHIN.toSeconds())
            .param("job", INQUIRY_JOB)
            .param("id", later.id())
            .param("order", INQUIRY_KEY + later.orderId() + ":")
            .query((row, n) -> row.getTimestamp("started_at").toInstant())
            .list();
    logForgotten(later, forgotten);
    return forgotten;
  }

  private static void logForgotten(Inquiry later, List<Instant> startedAt) {
    if (!startedAt.isEmpty()) {
      log.warn(
          "결과를 남기지 않은 조회 기록을 그 뒤의 확정된 조회로 지웁니다. orderId={} startedAt={}",
          later.orderId(),
          startedAt);
    }
  }

  public boolean hasUnfinishedInquiry(String orderId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM system_job_run
                 WHERE job_name = :job AND starts_with(idempotency_key, :order)
                   AND started_at >= now() - make_interval(secs => :endsWithin))
            """)
        .param("endsWithin", INQUIRY_ENDS_WITHIN.toSeconds())
        .param("job", INQUIRY_JOB)
        .param("order", INQUIRY_KEY + orderId + ":")
        .query(Boolean.class)
        .single();
  }

  public boolean anotherInquiryUnfinished(long subscriptionId, String sendingOrderId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_charge_attempt a
                  JOIN billing_invoice i ON i.id = a.invoice_id
                  JOIN system_job_run r
                    ON r.job_name = :job
                   AND starts_with(r.idempotency_key, :prefix || a.pg_order_id || ':')
                 WHERE i.subscription_id = :subscription AND a.pg_order_id <> :sending
                   AND a.result <> 'SUCCESS'
                   AND r.started_at >= now() - make_interval(secs => :endsWithin))
            """)
        .param("job", INQUIRY_JOB)
        .param("prefix", INQUIRY_KEY)
        .param("subscription", subscriptionId)
        .param("sending", sendingOrderId)
        .param("endsWithin", INQUIRY_ENDS_WITHIN.toSeconds())
        .query(Boolean.class)
        .single();
  }

  public boolean hasUnfinishedReconciliation() {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM system_job_run
                 WHERE job_name = 'billing-reconciliation'
                   AND (status = 'RUNNING'
                        OR (status = 'FAILED' AND error_code = 'STALE_RUNNING')))
            """)
        .query(Boolean.class)
        .single();
  }

  public void open(String orderId, long invoiceId, long officeId, long amount, Instant now) {
    insertUnlessOpen(
        "VERIFYING", orderId, invoiceId, officeId, amount, null, TimeRules.displayDate(now));
  }

  public void approvalFound(
      String orderId, long invoiceId, long officeId, Long approvedAmount, LocalDate date) {
    if (isSettledAsPaid(orderId)
        || (approvedAmount != null && filledUnknownAmount(orderId, approvedAmount))) {
      return;
    }
    if (approvedAmount != null && openApprovalShowsAnotherAmount(orderId, approvedAmount)) {
      insert("PG_ONLY", orderId, invoiceId, officeId, null, approvedAmount, date);
      recordIncident(
          invoiceId,
          "승인액에서 취소액을 뺀 금액이 "
              + approvedAmount
              + "원으로 달라짐. 새 결제를 계속 보류함. 주문 "
              + orderId
              + RECONCILIATION_PAGE
              + date);
      return;
    }
    insertUnlessOpen("PG_ONLY", orderId, invoiceId, officeId, null, approvedAmount, date);
  }

  public void approvalListed(
      String orderId, long invoiceId, long officeId, Long listedAmount, LocalDate date) {
    if (!isSettledAsPaid(orderId)) {
      insertUnlessOpen("PG_ONLY", orderId, invoiceId, officeId, null, listedAmount, date);
    }
  }

  private boolean filledUnknownAmount(String orderId, long amount) {
    return jdbcClient
            .sql(
                """
                UPDATE billing_reconciliation_entry SET pg_amount = :amount
                 WHERE pg_amount IS NULL
                   AND id = (SELECT max(id) FROM billing_reconciliation_entry
                              WHERE pg_order_id = :order AND refund_request_id IS NULL
                                AND status = 'PG_ONLY' AND resolved_at IS NULL)
                """)
            .param("amount", amount)
            .param("order", orderId)
            .update()
        == 1;
  }

  private boolean openApprovalShowsAnotherAmount(String orderId, long amount) {
    return latestOpenApproval(orderId)
        .filter(latest -> !Objects.equals(latest.amount(), amount))
        .isPresent();
  }

  public Optional<OpenApproval> latestOpenApproval(String orderId) {
    return jdbcClient
        .sql(
            """
            SELECT id, pg_amount FROM billing_reconciliation_entry
             WHERE pg_order_id = :order AND refund_request_id IS NULL
               AND status = 'PG_ONLY' AND resolved_at IS NULL
             ORDER BY id DESC LIMIT 1
            """)
        .param("order", orderId)
        .query(
            (row, n) -> new OpenApproval(row.getLong("id"), row.getObject("pg_amount", Long.class)))
        .optional();
  }

  public boolean hasOpenApproval(String orderId) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (
                SELECT 1 FROM billing_reconciliation_entry
                 WHERE pg_order_id = :order AND refund_request_id IS NULL
                   AND status = 'PG_ONLY' AND resolved_at IS NULL)
            """)
        .param("order", orderId)
        .query(Boolean.class)
        .single();
  }

  public boolean isSettledAsPaid(String orderId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_charge_attempt WHERE pg_order_id = :order"
                + " AND result = 'SUCCESS')")
        .param("order", orderId)
        .query(Boolean.class)
        .single();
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
    insert(status, orderId, invoiceId, officeId, internalAmount, approvedAmount, date);
    recordIncident(
        invoiceId,
        ("PG_ONLY".equals(status) ? "승인이 확인됐지만 성공으로 처리하지 않은 결제가 있음." : "결과를 모르는 결제가 있음.")
            + (anotherSucceeded(orderId) ? " " + REFUND_NOT_RECEIVED : "")
            + " 새 결제를 보류함. 주문 "
            + orderId
            + RECONCILIATION_PAGE
            + date);
  }

  private void insert(
      String status,
      String orderId,
      long invoiceId,
      long officeId,
      Long internalAmount,
      Long approvedAmount,
      LocalDate date) {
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

  private boolean anotherSucceeded(String orderId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM billing_reconciliation_entry e WHERE e.pg_order_id ="
                + " :order AND "
                + anotherPaymentSucceeded("e")
                + ")")
        .param("order", orderId)
        .query(Boolean.class)
        .single();
  }

  private void recordIncident(long invoiceId, String line) {
    String title = ReconciliationAlertService.holdTitle(invoiceId);
    int updated =
        jdbcClient
            .sql(
                """
                UPDATE incident_log SET summary = concat_ws(' | ', summary, CAST(:line AS text))
                 WHERE id = (SELECT max(id) FROM incident_log
                              WHERE title = :title
                                AND status IN ('DETECTED', 'CONFIRMED', 'RESPONDING'))
                """)
            .param("line", line)
            .param("title", title)
            .update();
    if (updated == 0) {
      jdbcClient
          .sql(
              """
              INSERT INTO incident_log (title, affected_services, status, detected_at, summary)
              VALUES (:title, :services, 'DETECTED', now(), :summary)
              """)
          .param("title", title)
          .param("services", ReconciliationAlertService.AFFECTED_SERVICES)
          .param("summary", ReconciliationAlertService.Severity.CRITICAL + " " + line)
          .update();
    }
  }

  public List<Long> openEntryIds(String orderId) {
    return jdbcClient
        .sql(
            """
            SELECT id FROM billing_reconciliation_entry
             WHERE pg_order_id = :order AND refund_request_id IS NULL
               AND status IN ('PG_ONLY', 'VERIFYING') AND resolved_at IS NULL
             ORDER BY id
            """)
        .param("order", orderId)
        .query(Long.class)
        .list();
  }

  public void closeEntries(List<Long> ids, String reason, String evidence, Instant now) {
    if (ids.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            """
            UPDATE billing_reconciliation_entry
               SET resolved_at = :now, difference_reason = :reason,
                   resolution_evidence = :evidence
             WHERE id IN (:ids) AND resolved_at IS NULL
            """)
        .param("now", Timestamp.from(now))
        .param("reason", reason)
        .param("evidence", evidence)
        .param("ids", ids)
        .update();
  }

  public void closeOpen(String orderId, String reason, String evidence, Instant now) {
    closeEntries(openEntryIds(orderId), reason, evidence, now);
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
        row.getObject("business_date", LocalDate.class),
        row.getBoolean("approval_recorded"),
        row.getBoolean("another_succeeded"));
  }
}
