package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.TimeRules;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * KST 영업일 하루의 승인·취소 거래를 PG 조회와 대사해 billing_reconciliation_entry에 남긴다. 같은 영업일은 system_job_run 키로 한
 * 번만 만든다. 대사만으로 승인액을 만들거나 다시 청구하지 않는다. 승인 항목은 결제액과 함께 취소액도 비교하고, 그 영업일 전 {@link #RECHECK_WINDOW} 안에
 * 확정된 승인도 다시 조회해 PG에서 내부 기록 없이 취소된 결제를 차이로 남긴다. 같은 청구서에 PG 취소 결과를 확인 중인 환불이 있고 취소 누계 차이가 그 금액 안이면
 * 차이 대신 확인 중으로 둔다. 그 환불이 확정되면 환불 대사가 그 영업일에 다시 비교한다.
 */
@Slf4j
@Profile("!migrate")
@Service
public class BillingReconciliationService {

  static final String JOB_NAME = "billing-reconciliation";

  /** 영업일 전 이 기간 안에 확정된 승인은 PG 밖 취소가 생겼는지 다시 조회한다. */
  static final Duration RECHECK_WINDOW = Duration.ofDays(31);

  static final int RETRY_FAILED_DAYS_MAX = 5;

  private static final String INQUIRY_SUPERSEDED = "INQUIRY_SUPERSEDED";

  private static final Duration INQUIRIES_REFRESHED_EVERY = Duration.ofMinutes(1);

  /** 조회 실패로 확인 중이 된 지난 대사 항목을 한 번에 다시 조회하는 상한이다. */
  static final int RECHECK_VERIFYING_MAX = 50;

  private final JdbcClient jdbcClient;
  private final PaymentGatewayRouter paymentGatewayRouter;
  private final SystemJobRunService jobRunService;
  private final TransactionTemplate transactionTemplate;
  private final AdvisoryLock advisoryLock;
  private final HeldChargeOrders heldOrders;
  private final Clock clock;

  public BillingReconciliationService(
      JdbcClient jdbcClient,
      PaymentGatewayRouter paymentGatewayRouter,
      SystemJobRunService jobRunService,
      TransactionTemplate transactionTemplate,
      AdvisoryLock advisoryLock,
      HeldChargeOrders heldOrders,
      Clock clock) {
    this.jdbcClient = jdbcClient;
    this.paymentGatewayRouter = paymentGatewayRouter;
    this.jobRunService = jobRunService;
    this.transactionTemplate = transactionTemplate;
    this.advisoryLock = advisoryLock;
    this.heldOrders = heldOrders;
    this.clock = clock;
  }

  /** 지금 시각 기준 KST 전일을 대사한다. 이미 끝난 영업일이면 아무것도 하지 않는다. */
  public boolean runForPreviousDay(Instant now) {
    LocalDate businessDate = TimeRules.displayDate(now).minusDays(1);
    jobRunService.reclaimStale(
        List.of(JOB_NAME),
        now.minus(ReconciliationAlertService.RECONCILIATION_RUNNING_STUCK_AFTER));
    boolean completed = run(businessDate);
    retryFailedDays(businessDate);
    LocalDate recent = businessDate.minusDays(RECHECK_WINDOW.toDays() - 1);
    for (LocalDate missing :
        missingDays(jdbcClient, recent, businessDate).stream()
            .limit(RETRY_FAILED_DAYS_MAX)
            .toList()) {
      run(missing);
    }
    return completed;
  }

  static List<LocalDate> missingDays(JdbcClient jdbcClient, LocalDate from, LocalDate through) {
    return jdbcClient
        .sql(
            """
            WITH history AS (
              SELECT MIN(CAST(SUBSTRING(idempotency_key FROM CHAR_LENGTH(:prefix) + 1) AS date))
                AS first_day
              FROM system_job_run WHERE job_name = :job AND idempotency_key LIKE :pattern
                AND pg_input_is_valid(SUBSTRING(idempotency_key FROM CHAR_LENGTH(:prefix) + 1), 'date')
            )
            SELECT CAST(day AS date) FROM history
            CROSS JOIN LATERAL generate_series(
              GREATEST(first_day, CAST(:from AS date)), CAST(:through AS date), INTERVAL '1 day'
            ) AS day
            WHERE first_day IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM system_job_run WHERE idempotency_key =
                :prefix || CAST(CAST(day AS date) AS text))
            ORDER BY day
            """)
        .param("job", JOB_NAME)
        .param("prefix", JOB_NAME + ":")
        .param("pattern", JOB_NAME + ":____-__-__")
        .param("from", from, java.sql.Types.DATE)
        .param("through", through)
        .query(LocalDate.class)
        .list();
  }

  /** 실패로 남은 지난 영업일 대사를 가장 오래된 것부터 다시 시도한다. 한 번에 {@link #RETRY_FAILED_DAYS_MAX}일까지만 한다. */
  private void retryFailedDays(LocalDate previousDay) {
    List<String> keys =
        jdbcClient
            .sql(
                "SELECT idempotency_key FROM system_job_run WHERE job_name = :job AND status ="
                    + " 'FAILED' ORDER BY id LIMIT :limit")
            .param("job", JOB_NAME)
            .param("limit", RETRY_FAILED_DAYS_MAX)
            .query(String.class)
            .list();
    for (String key : keys) {
      try {
        LocalDate date = LocalDate.parse(key.substring(JOB_NAME.length() + 1));
        if (date.isBefore(previousDay)) {
          run(date);
        }
      } catch (RuntimeException e) {
        log.warn("지난 영업일 대사 재시도에 실패했습니다. key={}", key);
      }
    }
  }

  public boolean run(LocalDate businessDate) {
    return jobRunService.runOnceWithAtomicResult(
        JOB_NAME,
        JOB_NAME + ":" + businessDate,
        TimeRules.endOfDisplayDayExclusive(businessDate),
        transactionTemplate,
        () -> {
          Seen seen =
              new Seen(
                  new java.util.ArrayList<>(),
                  new java.util.ArrayList<>(),
                  new java.util.HashSet<>(),
                  new java.util.HashSet<>(),
                  new AtomicReference<>(clock.instant()));
          List<Entry> entries = collectEntries(businessDate, seen);
          return () -> recordEntries(businessDate, entries, seen) ? null : INQUIRY_SUPERSEDED;
        });
  }

  private record Seen(
      List<HeldChargeOrders.Inquiry> inquiries,
      List<HeldChargeOrders.Inquiry> latest,
      Set<String> fullyCancelled,
      Set<Entry> listedOnly,
      AtomicReference<Instant> refreshedAt) {}

  private boolean recordEntries(LocalDate businessDate, List<Entry> entries, Seen seen) {
    lockSubscriptions(
        entries.stream()
            .filter(entry -> isApprovalOfFailedCharge(entry) || isFailedChargeUnapproved(entry))
            .map(Entry::invoiceId)
            .distinct()
            .toList());
    Set<String> inquiryGone =
        entries.stream()
            .filter(BillingReconciliationService::isApprovalOfFailedCharge)
            .map(Entry::orderId)
            .filter(orderId -> !isCancelledInFull(orderId, seen) && isInquiryGone(orderId, seen))
            .collect(Collectors.toSet());
    Set<String> superseded =
        inquiryGone.stream()
            .filter(orderId -> !isSettledOrHeld(orderId))
            .collect(Collectors.toSet());
    for (Entry entry : entries) {
      if (isApprovalOfFailedCharge(entry)) {
        if (inquiryGone.contains(entry.orderId()) || isCancelledInFull(entry.orderId(), seen)) {
          continue;
        }
        if (seen.listedOnly().contains(entry)) {
          heldOrders.approvalListed(
              entry.orderId(), entry.invoiceId(), entry.officeId(), entry.pgAmount(), businessDate);
        } else {
          heldOrders.approvalFound(
              entry.orderId(), entry.invoiceId(), entry.officeId(), entry.pgAmount(), businessDate);
        }
      } else if (superseded.isEmpty()
          && (!isFailedChargeUnapproved(entry) || !heldOrders.hasOpenApproval(entry.orderId()))) {
        insert(businessDate, entry);
      }
    }
    seen.inquiries().stream()
        .filter(inquiry -> !superseded.contains(inquiry.orderId()))
        .forEach(heldOrders::inquiryFinished);
    if (!superseded.isEmpty()) {
      log.warn("대사하는 사이 조회 기록이 지워진 주문이 있어 찾은 승인만 남기고 대사를 다시 합니다. orderIds={}", superseded);
    }
    return superseded.isEmpty();
  }

  private boolean isCancelledInFull(String orderId, Seen seen) {
    return seen.fullyCancelled().contains(orderId) && heldOrders.isReleased(orderId);
  }

  private boolean isInquiryGone(String orderId, Seen seen) {
    return seen.latest().stream()
        .filter(inquiry -> inquiry.orderId().equals(orderId))
        .anyMatch(inquiry -> !heldOrders.isUnfinished(inquiry));
  }

  private boolean isSettledOrHeld(String orderId) {
    return heldOrders.isSettledAsPaid(orderId) || heldOrders.hasOpenApproval(orderId);
  }

  private List<Entry> askedAgainWhereInquiryGone(List<Entry> entries, Seen seen) {
    List<Entry> confirmed = new java.util.ArrayList<>(entries);
    entries.stream()
        .filter(BillingReconciliationService::isApprovalOfFailedCharge)
        .map(Entry::orderId)
        .distinct()
        .filter(orderId -> isInquiryGone(orderId, seen) && !isSettledOrHeld(orderId))
        .forEach(orderId -> askAgain(orderId, confirmed, seen));
    return confirmed;
  }

  private void askAgain(String orderId, List<Entry> entries, Seen seen) {
    ChargeRow charge = chargeByOrder(orderId);
    if (charge == null || "SUCCESS".equals(charge.result())) {
      return;
    }
    log.warn("대사하는 사이 조회 기록이 지워져 전액 취소됐는지 다시 확인합니다. orderId={}", orderId);
    seen.latest().removeIf(inquiry -> inquiry.orderId().equals(orderId));
    TransactionSnapshot snapshot = lookup(charge, seen, true);
    if (snapshot.status() != PaymentStatus.SUCCEEDED || pgBalance(snapshot) == null) {
      return;
    }
    entries.removeIf(entry -> isApprovalOfFailedCharge(entry) && entry.orderId().equals(orderId));
    if (!cancelledInFull(charge, snapshot)) {
      entries.add(chargeEntry(charge, snapshot));
    }
  }

  private void lockSubscriptions(List<Long> invoiceIds) {
    if (invoiceIds.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            "SELECT DISTINCT subscription_id FROM billing_invoice WHERE id IN (:ids)"
                + " AND subscription_id IS NOT NULL ORDER BY subscription_id")
        .param("ids", invoiceIds)
        .query(Long.class)
        .list()
        .forEach(id -> advisoryLock.lockForTransaction("billing:subscription:" + id));
  }

  private static boolean isApprovalOfFailedCharge(Entry entry) {
    return "PG_ONLY".equals(entry.status())
        && entry.invoiceId() != null
        && entry.refundId() == null;
  }

  private static boolean closesFailedCharge(Entry entry) {
    return "MATCHED".equals(entry.status()) && isFailedChargeUnapproved(entry);
  }

  private static boolean isFailedChargeUnapproved(Entry entry) {
    return !"PG_ONLY".equals(entry.status())
        && entry.invoiceId() != null
        && entry.refundId() == null
        && entry.internalAmount() == null;
  }

  private static List<Entry> withoutClosingApproved(List<Entry> entries) {
    Set<String> approved =
        entries.stream()
            .filter(BillingReconciliationService::isApprovalOfFailedCharge)
            .map(Entry::orderId)
            .collect(Collectors.toSet());
    return entries.stream()
        .filter(entry -> !closesFailedCharge(entry) || !approved.contains(entry.orderId()))
        .toList();
  }

  private boolean cancelledAndReleased(
      Entry entry, ChargeRow charge, TransactionSnapshot snapshot) {
    return isApprovalOfFailedCharge(entry)
        && cancelledInFull(charge, snapshot)
        && heldOrders.isReleased(entry.orderId());
  }

  private static boolean cancelledInFull(ChargeRow charge, TransactionSnapshot snapshot) {
    return Long.valueOf(charge.amount()).equals(snapshot.approvedAmount())
        && Long.valueOf(charge.amount()).equals(snapshot.cancelledAmount());
  }

  private boolean unknownButUnsent(Entry entry) {
    return "VERIFYING".equals(entry.status()) && heldOrders.isClosedUnsent(entry.orderId());
  }

  private List<Entry> collectEntries(LocalDate businessDate, Seen seen) {
    Instant from = TimeRules.startOfDisplayDay(businessDate);
    Instant to = TimeRules.endOfDisplayDayExclusive(businessDate);
    List<Entry> entries = new java.util.ArrayList<>(unknownPgTransactions(from, to, seen));
    for (ChargeRow charge : charges(from, to)) {
      TransactionSnapshot snapshot = lookup(charge, seen, false);
      Entry entry = chargeEntry(charge, snapshot);
      if (entry != null
          && !cancelledAndReleased(entry, charge, snapshot)
          && !unknownButUnsent(entry)) {
        entries.add(entry);
      }
    }
    for (ChargeRow charge : charges(from.minus(RECHECK_WINDOW), from)) {
      // 전액 환불된 결제는 PG에서 더 취소될 금액이 없어 다시 조회하지 않는다.
      if (!"SUCCESS".equals(charge.result()) || charge.refundedTotal() >= charge.amount()) {
        continue;
      }
      Entry entry =
          externalCancelEntry(charge, lookup(charge.orderId(), charge.provenance(), seen));
      if (entry != null && !alreadyReported(entry)) {
        entries.add(entry);
      }
    }
    entries.addAll(recheckReleasedOrders(seen));
    entries.addAll(recheckVerifyingEntries(businessDate, seen));
    entries.addAll(recheckVerifyingRefundEntries(businessDate, seen));
    for (RefundRow refund : refunds(from, to)) {
      TransactionSnapshot snapshot =
          refund.orderId() == null
              ? new TransactionSnapshot(PaymentStatus.FAILED, null, null)
              : lookup(refund.orderId(), refund.provenance(), seen);
      entries.add(refundEntry(refund, snapshot));
    }
    return askedAgainWhereInquiryGone(withoutClosingApproved(distinct(entries)), seen);
  }

  /** 한 대사 안에서 같은 주문·환불·상태·금액의 항목은 한 번만 남긴다. 31일 재조회와 확인 중 재조회가 같은 차이를 함께 찾을 수 있다. */
  static List<Entry> distinct(List<Entry> entries) {
    java.util.Map<List<Object>, Entry> unique = new java.util.LinkedHashMap<>();
    for (Entry entry : entries) {
      unique.putIfAbsent(
          java.util.Arrays.asList(
              entry.orderId(),
              entry.invoiceId(),
              entry.refundId(),
              entry.status(),
              entry.internalAmount(),
              entry.pgAmount()),
          entry);
    }
    return new java.util.ArrayList<>(unique.values());
  }

  /**
   * 그 영업일의 PG 거래 목록에서 내부 결제 시도에 없는 주문을 PG에만 있는 거래로 남긴다. 목록 조회를 지원하지 않으면 건너뛰고, 조회가 실패하면 대사 전체를 실패로
   * 두어 다음 주기에 다시 시도하고 경보로 드러나게 한다. 이미 남긴 주문은 다시 남기지 않는다.
   */
  private List<Entry> unknownPgTransactions(Instant from, Instant to, Seen seen) {
    List<PaymentGateway.ListedTransaction> listed = paymentGatewayRouter.listTransactions(from, to);
    if (listed == null) {
      return List.of();
    }
    java.util.Map<String, Long> approvedByOrder = new java.util.LinkedHashMap<>();
    for (PaymentGateway.ListedTransaction transaction : listed) {
      if (!"DONE".equals(transaction.status())
          && !"CANCELED".equals(transaction.status())
          && !"PARTIAL_CANCELED".equals(transaction.status())) {
        continue;
      }
      approvedByOrder.merge(
          listedOrderId(transaction.orderId()),
          "DONE".equals(transaction.status()) ? transaction.amount() : 0L,
          Math::max);
    }
    if (approvedByOrder.isEmpty()) {
      return List.of();
    }
    List<Entry> unknown = new java.util.ArrayList<>(approvalsNotSucceeded(approvedByOrder, seen));
    List<String> known =
        jdbcClient
            .sql(
                "SELECT pg_order_id FROM billing_charge_attempt WHERE pg_order_id IN (:ids) UNION"
                    + " SELECT payment_order_id FROM import_support_request WHERE payment_order_id"
                    + " IN (:ids) AND paid_at IS NOT NULL")
            .param("ids", List.copyOf(approvedByOrder.keySet()))
            .query(String.class)
            .list();
    for (java.util.Map.Entry<String, Long> order : approvedByOrder.entrySet()) {
      if (known.contains(order.getKey()) || alreadyReportedOnly(order.getKey())) {
        continue;
      }
      unknown.add(new Entry(order.getKey(), null, null, null, null, order.getValue(), "PG_ONLY"));
    }
    return unknown;
  }

  private List<Entry> approvalsNotSucceeded(
      java.util.Map<String, Long> approvedByOrder, Seen seen) {
    List<ChargeRow> charges =
        jdbcClient
            .sql(CHARGE_SELECT + " WHERE a.result <> 'SUCCESS' AND a.pg_order_id IN (:ids)")
            .param("ids", List.copyOf(approvedByOrder.keySet()))
            .query(BillingReconciliationService::mapCharge)
            .list();
    List<Entry> entries = new java.util.ArrayList<>();
    for (ChargeRow charge : charges) {
      TransactionSnapshot snapshot = lookup(charge, seen, true);
      Entry entry =
          snapshot.status() == PaymentStatus.SUCCEEDED
              ? chargeEntry(charge, snapshot)
              : new Entry(
                  charge.orderId(),
                  charge.invoiceId(),
                  null,
                  charge.officeId(),
                  null,
                  approvedByOrder.get(charge.orderId()),
                  "PG_ONLY");
      if (snapshot.status() != PaymentStatus.SUCCEEDED) {
        seen.listedOnly().add(entry);
        entries.add(entry);
      } else if (!cancelledAndReleased(entry, charge, snapshot)) {
        entries.add(entry);
      }
    }
    return entries;
  }

  private List<Entry> recheckReleasedOrders(Seen seen) {
    List<Entry> entries = new java.util.ArrayList<>();
    for (HeldChargeOrders.Order order : heldOrders.released()) {
      ChargeRow charge = chargeByOrder(order.orderId());
      if (charge == null) {
        continue;
      }
      TransactionSnapshot snapshot = lookup(charge, seen, false);
      Entry entry = chargeEntry(charge, snapshot);
      if (entry == null
          || cancelledAndReleased(entry, charge, snapshot)
          || ("VERIFYING".equals(entry.status()) && order.entryId() != null)) {
        continue;
      }
      entries.add(entry);
    }
    return entries;
  }

  private static final java.util.regex.Pattern LISTED_ORDER_PREFIX =
      java.util.regex.Pattern.compile("^[0-9A-Za-z]{3,12}_((?:SAIRO|IMPORT)-.+)$");

  /**
   * 토스 거래 목록은 자동결제 주문번호 앞에 접두사와 밑줄을 붙여 돌려준다. 결제 조회와 내부 기록의 주문번호는 접두사가 없으므로, 사이로가 만드는
   * 주문번호(SAIRO·IMPORT)에 한해 떼어 비교한다.
   */
  static String listedOrderId(String orderId) {
    java.util.regex.Matcher matcher = LISTED_ORDER_PREFIX.matcher(orderId);
    return matcher.matches() ? matcher.group(1) : orderId;
  }

  /**
   * 주문 조회 실패로 확인 중이 된 지난 결제 항목을 다시 조회해 확정된 것은 새 항목으로 남긴다. 그러지 않으면 한 번 조회에 실패한 항목이 영구히 확인 중으로 남는다.
   * 여전히 확정하지 못한 항목은 건드리지 않고 경보가 나이로 알린다.
   */
  private List<Entry> recheckVerifyingEntries(LocalDate businessDate, Seen seen) {
    List<String> orders =
        jdbcClient
            .sql(
                "SELECT e.pg_order_id FROM billing_reconciliation_entry e WHERE e.status ="
                    + " 'VERIFYING' AND e.refund_request_id IS NULL AND e.pg_order_id IS NOT NULL"
                    + " AND e.resolved_at IS NULL AND e.business_date < :date AND e.id = (SELECT"
                    + " max(l.id) FROM billing_reconciliation_entry l WHERE l.pg_order_id ="
                    + " e.pg_order_id AND l.refund_request_id IS NULL) ORDER BY e.id LIMIT :limit")
            .param("date", businessDate)
            .param("limit", RECHECK_VERIFYING_MAX)
            .query(String.class)
            .list();
    List<Entry> confirmed = new java.util.ArrayList<>();
    for (String orderId : orders) {
      ChargeRow charge = chargeByOrder(orderId);
      if (charge == null) {
        continue;
      }
      TransactionSnapshot snapshot = lookup(charge, seen, false);
      Entry entry = chargeEntry(charge, snapshot);
      boolean nothingLeft = entry == null || cancelledAndReleased(entry, charge, snapshot);
      if (nothingLeft && heldOrders.byOrder(orderId).isPresent()) {
        continue;
      }
      if (nothingLeft) {
        entry =
            new Entry(
                charge.orderId(),
                charge.invoiceId(),
                null,
                charge.officeId(),
                null,
                null,
                "MATCHED");
      }
      boolean repeatedMismatch = "AMOUNT_MISMATCH".equals(entry.status()) && alreadyReported(entry);
      if (!"VERIFYING".equals(entry.status()) && !repeatedMismatch) {
        confirmed.add(entry);
      }
    }
    return confirmed;
  }

  /** 조회 실패로 확인 중이 된 지난 환불 항목을 다시 조회해 확정된 것은 새 항목으로 남긴다. */
  private List<Entry> recheckVerifyingRefundEntries(LocalDate businessDate, Seen seen) {
    List<Long> refundIds =
        jdbcClient
            .sql(
                "SELECT e.refund_request_id FROM billing_reconciliation_entry e WHERE e.status ="
                    + " 'VERIFYING' AND e.refund_request_id IS NOT NULL AND e.resolved_at IS NULL"
                    + " AND e.business_date < :date AND e.id = (SELECT max(l.id) FROM"
                    + " billing_reconciliation_entry l WHERE l.refund_request_id ="
                    + " e.refund_request_id) ORDER BY e.id LIMIT :limit")
            .param("date", businessDate)
            .param("limit", RECHECK_VERIFYING_MAX)
            .query(Long.class)
            .list();
    List<Entry> confirmed = new java.util.ArrayList<>();
    for (Long refundId : refundIds) {
      RefundRow refund = refundById(refundId);
      if (refund == null) {
        continue;
      }
      TransactionSnapshot snapshot =
          refund.orderId() == null
              ? new TransactionSnapshot(PaymentStatus.FAILED, null, null)
              : lookup(refund.orderId(), refund.provenance(), seen);
      Entry entry = refundEntry(refund, snapshot);
      if (!"VERIFYING".equals(entry.status())) {
        confirmed.add(entry);
      }
    }
    return confirmed;
  }

  private ChargeRow chargeByOrder(String orderId) {
    return jdbcClient
        .sql(CHARGE_SELECT + " WHERE a.result IN ('SUCCESS','FAILED') AND a.pg_order_id = :orderId")
        .param("orderId", orderId)
        .query(BillingReconciliationService::mapCharge)
        .optional()
        .orElse(null);
  }

  private boolean alreadyReportedOnly(String orderId) {
    Long found =
        jdbcClient
            .sql(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE pg_order_id = :orderId"
                    + " AND invoice_id IS NULL AND refund_request_id IS NULL AND status ="
                    + " 'PG_ONLY'")
            .param("orderId", orderId)
            .query(Long.class)
            .single();
    return found != null && found > 0;
  }

  /**
   * 내부 성공은 PG 승인액과 취소 누계를 내부 결제액·완료 환불 누계와 비교하고, 내부 실패인데 PG에 승인이 있으면 PG에만 있는 거래다. 둘 다 승인이 없으면 남기지
   * 않는다. 금액은 취소·환불을 뺀 잔액으로 남긴다. 토스에서 직접 취소된 결제는 결제액이 같아도 잔액이 달라 차이로 남는다.
   */
  static Entry chargeEntry(ChargeRow charge, TransactionSnapshot snapshot) {
    boolean internalSuccess = "SUCCESS".equals(charge.result());
    Long pgBalance = pgBalance(snapshot);
    String status;
    if (snapshot.status() == PaymentStatus.VERIFYING) {
      status = "VERIFYING";
    } else if (snapshot.status() == PaymentStatus.SUCCEEDED) {
      if (!internalSuccess) {
        status = "PG_ONLY";
      } else if (pgBalance == null) {
        status = "VERIFYING";
      } else if (snapshot.approvedAmount() != charge.amount()) {
        status = "AMOUNT_MISMATCH";
      } else if (snapshot.cancelledAmount() == charge.refundedTotal()) {
        status = "MATCHED";
      } else {
        status =
            withinUnsettled(
                    snapshot.cancelledAmount(), charge.refundedTotal(), charge.unsettledTotal())
                ? "VERIFYING"
                : "AMOUNT_MISMATCH";
      }
    } else if (internalSuccess) {
      status = "INTERNAL_ONLY";
    } else {
      return null;
    }
    return new Entry(
        charge.orderId(),
        charge.invoiceId(),
        null,
        charge.officeId(),
        internalSuccess ? charge.amount() - charge.refundedTotal() : null,
        pgBalance,
        status);
  }

  /**
   * 이전 영업일에 확정된 승인을 다시 조회한 결과다. PG 취소 누계가 내부 완료 환불 누계에 확인 중 환불 금액까지 더한 것보다 크면 SAIRO 밖에서 취소된 것이므로
   * 차이로 남긴다. 그 밖에는 남기지 않는다. 내부 환불이 더 큰 경우는 환불 대사가 그 환불의 영업일에 잡는다.
   */
  static Entry externalCancelEntry(ChargeRow charge, TransactionSnapshot snapshot) {
    if (snapshot.status() != PaymentStatus.SUCCEEDED
        || snapshot.cancelledAmount() == null
        || snapshot.cancelledAmount() <= charge.refundedTotal() + charge.unsettledTotal()) {
      return null;
    }
    return new Entry(
        charge.orderId(),
        charge.invoiceId(),
        null,
        charge.officeId(),
        charge.amount() - charge.refundedTotal(),
        pgBalance(snapshot),
        "AMOUNT_MISMATCH");
  }

  /** PG 취소 누계가 완료 환불 누계보다 크고 그 차이가 확인 중 환불 금액 안이다. 확인 중 환불의 취소가 PG에 먼저 반영된 상태다. */
  private static boolean withinUnsettled(long pgCancelled, long completed, long unsettled) {
    return pgCancelled > completed && pgCancelled <= completed + unsettled;
  }

  private static Long pgBalance(TransactionSnapshot snapshot) {
    if (snapshot.approvedAmount() == null || snapshot.cancelledAmount() == null) {
      return snapshot.status() == PaymentStatus.SUCCEEDED ? null : snapshot.approvedAmount();
    }
    return snapshot.approvedAmount() - snapshot.cancelledAmount();
  }

  /** 같은 주문의 같은 잔액 차이를 이미 남겼으면 다시 남기지 않는다. 운영자가 해결한 항목도 포함한다. */
  private boolean alreadyReported(Entry entry) {
    Long found =
        jdbcClient
            .sql(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE pg_order_id = :orderId"
                    + " AND refund_request_id IS NULL AND status = 'AMOUNT_MISMATCH'"
                    + " AND pg_amount = :pg")
            .param("orderId", entry.orderId())
            .param("pg", entry.pgAmount())
            .query(Long.class)
            .single();
    return found != null && found > 0;
  }

  /** 환불은 청구서의 완료 환불 누계와 PG 취소 누계를 비교한다. 차이가 같은 청구서의 확인 중 환불 금액 안이면 확인 중으로 둔다. */
  static Entry refundEntry(RefundRow refund, TransactionSnapshot snapshot) {
    Long pgCancelled = snapshot.cancelledAmount();
    String status;
    if (snapshot.status() == PaymentStatus.VERIFYING) {
      status = "VERIFYING";
    } else if (snapshot.status() != PaymentStatus.SUCCEEDED) {
      status = "INTERNAL_ONLY";
    } else if (pgCancelled == null) {
      status = "VERIFYING";
    } else {
      status =
          pgCancelled == refund.completedTotal()
              ? "MATCHED"
              : withinUnsettled(pgCancelled, refund.completedTotal(), refund.unsettledTotal())
                  ? "VERIFYING"
                  : "AMOUNT_MISMATCH";
    }
    return new Entry(
        refund.orderId(),
        refund.invoiceId(),
        refund.refundId(),
        refund.officeId(),
        refund.completedTotal(),
        pgCancelled,
        status);
  }

  private TransactionSnapshot lookup(ChargeRow charge, Seen seen, boolean approvalListed) {
    if ("SUCCESS".equals(charge.result())) {
      return lookup(charge.orderId(), charge.provenance(), seen);
    }
    HeldChargeOrders.Inquiry inquiry =
        transactionTemplate.execute(
            status -> {
              lockSubscriptions(List.of(charge.invoiceId()));
              return heldOrders.inquiryStarted(charge.orderId());
            });
    TransactionSnapshot snapshot = lookup(charge.orderId(), charge.provenance(), seen);
    boolean approved = snapshot.status() == PaymentStatus.SUCCEEDED;
    if (approved || approvalListed) {
      seen.inquiries().add(inquiry);
      seen.latest().add(inquiry);
    } else {
      heldOrders.inquiryFinished(inquiry);
    }
    if (approved && cancelledInFull(charge, snapshot)) {
      seen.fullyCancelled().add(charge.orderId());
    }
    return snapshot;
  }

  private TransactionSnapshot lookup(String orderId, PgProvenance provenance, Seen seen) {
    Instant now = clock.instant();
    if (!now.isBefore(seen.refreshedAt().get().plus(INQUIRIES_REFRESHED_EVERY))) {
      heldOrders.stillInquiring(seen.inquiries());
      seen.refreshedAt().set(now);
    }
    try {
      return paymentGatewayRouter.lookup(orderId, provenance);
    } catch (RuntimeException e) {
      log.warn("대사 거래 조회에 실패했습니다. orderId={}", orderId, e);
      return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
    }
  }

  private static final String CHARGE_SELECT =
      "SELECT a.pg_order_id, a.result, i.id AS invoice_id, i.office_id, i.amount,"
          + " a.pg_environment, a.pg_merchant_id, a.pg_credential_ref,"
          + " (SELECT coalesce(sum(r.refund_amount), 0) FROM refund_request r WHERE"
          + " r.invoice_id = i.id AND r.status = 'COMPLETED') AS refunded_total,"
          + " (SELECT coalesce(sum(r.refund_amount), 0) FROM refund_request r WHERE"
          + " r.invoice_id = i.id AND r.status IN ('PROCESSING','VERIFYING'))"
          + " AS unsettled_total"
          + " FROM billing_charge_attempt a JOIN billing_invoice i ON i.id = a.invoice_id";

  private static ChargeRow mapCharge(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
    return new ChargeRow(
        rs.getString("pg_order_id"),
        rs.getString("result"),
        rs.getLong("invoice_id"),
        rs.getLong("office_id"),
        rs.getLong("amount"),
        rs.getLong("refunded_total"),
        rs.getLong("unsettled_total"),
        provenance(rs));
  }

  private static PgProvenance provenance(java.sql.ResultSet rs) throws java.sql.SQLException {
    String environment = rs.getString("pg_environment");
    return PgProvenance.of(
        environment == null ? null : PgEnvironment.valueOf(environment),
        rs.getString("pg_merchant_id"),
        rs.getString("pg_credential_ref"));
  }

  private List<ChargeRow> charges(Instant from, Instant to) {
    return jdbcClient
        .sql(
            CHARGE_SELECT
                + " WHERE a.result IN ('SUCCESS','FAILED') AND a.resolved_at >= :from"
                + " AND a.resolved_at < :to ORDER BY a.id")
        .param("from", Timestamp.from(from))
        .param("to", Timestamp.from(to))
        .query(BillingReconciliationService::mapCharge)
        .list();
  }

  private static final String REFUND_SELECT =
      "SELECT r.id, r.invoice_id, r.office_id, paid.pg_order_id AS order_id,"
          + " paid.pg_environment, paid.pg_merchant_id, paid.pg_credential_ref,"
          + " (SELECT coalesce(sum(c.refund_amount), 0) FROM refund_request c WHERE"
          + " c.invoice_id = r.invoice_id AND c.status = 'COMPLETED') AS completed_total,"
          + " (SELECT coalesce(sum(u.refund_amount), 0) FROM refund_request u WHERE"
          + " u.invoice_id = r.invoice_id AND u.status IN ('PROCESSING','VERIFYING'))"
          + " AS unsettled_total"
          + " FROM refund_request r LEFT JOIN LATERAL (SELECT a.pg_order_id, a.pg_environment,"
          + " a.pg_merchant_id, a.pg_credential_ref FROM billing_charge_attempt a WHERE"
          + " a.invoice_id = r.invoice_id AND a.result = 'SUCCESS' ORDER BY a.attempt_no DESC"
          + " LIMIT 1) paid ON true WHERE r.status = 'COMPLETED'";

  private static RefundRow mapRefund(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
    return new RefundRow(
        rs.getLong("id"),
        rs.getLong("invoice_id"),
        rs.getLong("office_id"),
        rs.getString("order_id"),
        rs.getLong("completed_total"),
        rs.getLong("unsettled_total"),
        provenance(rs));
  }

  private List<RefundRow> refunds(Instant from, Instant to) {
    return jdbcClient
        .sql(REFUND_SELECT + " AND r.resolved_at >= :from AND r.resolved_at < :to ORDER BY r.id")
        .param("from", Timestamp.from(from))
        .param("to", Timestamp.from(to))
        .query(BillingReconciliationService::mapRefund)
        .list();
  }

  private RefundRow refundById(long refundId) {
    return jdbcClient
        .sql(REFUND_SELECT + " AND r.id = :id")
        .param("id", refundId)
        .query(BillingReconciliationService::mapRefund)
        .optional()
        .orElse(null);
  }

  private void insert(LocalDate businessDate, Entry entry) {
    jdbcClient
        .sql(
            """
            INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,
              invoice_id, refund_request_id, office_id, internal_amount, pg_amount, status)
            SELECT :date, 'PG_QUERY', :orderId, :invoiceId, :refundId, :officeId, :internal, :pg, :status
            WHERE NOT EXISTS (
              SELECT 1 FROM billing_reconciliation_entry
              WHERE business_date = :date AND source_type = 'PG_QUERY' AND status = :status
                AND pg_order_id IS NOT DISTINCT FROM :orderId
                AND invoice_id IS NOT DISTINCT FROM :invoiceId
                AND refund_request_id IS NOT DISTINCT FROM :refundId
                AND office_id IS NOT DISTINCT FROM :officeId
                AND internal_amount IS NOT DISTINCT FROM :internal
                AND pg_amount IS NOT DISTINCT FROM :pg
            )
            """)
        .param("date", businessDate)
        .param("orderId", entry.orderId())
        .param("invoiceId", entry.invoiceId())
        .param("refundId", entry.refundId())
        .param("officeId", entry.officeId())
        .param("internal", entry.internalAmount())
        .param("pg", entry.pgAmount())
        .param("status", entry.status())
        .update();
  }

  record ChargeRow(
      String orderId,
      String result,
      long invoiceId,
      long officeId,
      long amount,
      long refundedTotal,
      long unsettledTotal,
      PgProvenance provenance) {}

  record RefundRow(
      long refundId,
      long invoiceId,
      long officeId,
      String orderId,
      long completedTotal,
      long unsettledTotal,
      PgProvenance provenance) {}

  record Entry(
      String orderId,
      Long invoiceId,
      Long refundId,
      Long officeId,
      Long internalAmount,
      Long pgAmount,
      String status) {}
}
