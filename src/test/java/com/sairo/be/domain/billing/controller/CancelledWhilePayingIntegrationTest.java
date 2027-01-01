package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.CancellationService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.ReconciliationResolveRequest;
import com.sairo.be.domain.ops.dto.response.OpsBillingResponses.ReconciliationItem;
import com.sairo.be.domain.ops.service.OpsBillingService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.support.IntegrationTest;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class CancelledWhilePayingIntegrationTest extends PaymentTestBase {

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

  private static final PaymentResult PARTLY_CANCELLED =
      new PaymentResult(PaymentStatus.VERIFYING, null, PaymentGateway.PARTIAL_CANCELED);
  private static final TransactionSnapshot TEN_THOUSAND_CANCELLED =
      new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L);

  @Autowired private OpsBillingService opsBilling;
  @Autowired private BillingQueryRepository queries;
  @Autowired private DirectPaymentService payments;
  @Autowired private CancellationService cancellations;
  @Autowired private StepUpState stepUp;
  @Autowired private BillingJobService jobs;
  @Autowired private BillingChargeService charges;
  @Autowired private HeldChargeOrders heldOrders;
  @Autowired private ReconciliationAlertService alerts;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private LiveChargingGuard guard;
  @MockitoSpyBean private AdvisoryLock locks;
  @MockitoSpyBean private StubPaymentGateway gateway;

  @Test
  void 결과를_모르는_첫_결제를_두고_해지하면_승인돼도_되살리지_않고_전액_환불을_접수만_한다() {
    Ready ready = prePayment();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.firstPayment(ready.owner().principal(), null);
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ENDED");

    approveLate(ready);
    jobs.runReconciliation();
    jobs.runLateApprovalRefundSweep();

    assertEndedWithFullRefundReceived(ready);
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isEqualTo(1);
    jdbcTemplate.update(
        "UPDATE refund_request SET status = 'REJECTED' WHERE office_id = ?", officeId(ready));
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isZero();
  }

  @Test
  void 결제사_응답을_기다리는_동안_해지하면_승인돼도_되살리지_않고_전액_환불을_접수만_한다() {
    Ready ready = pastDue();
    paymentGateway.delayCharges(4_000);
    CompletableFuture<Void> paying =
        CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()));
    await(paying);

    cancel(ready);

    assertThat(paying).isNotDone();
    assertThat(status(ready)).isEqualTo("ENDED");
    paying.join();
    assertEndedWithFullRefundReceived(ready);
  }

  @Test
  void 결제_시도를_만든_뒤_보내기_직전에_해지하면_보내지_않는다() {
    Ready ready = pastDue();
    AtomicBoolean cancelled = new AtomicBoolean();
    doAnswer(
            call -> {
              if (count("billing_charge_attempt") == 1 && cancelled.compareAndSet(false, true)) {
                CompletableFuture.runAsync(() -> cancel(ready)).join();
              }
              return call.callRealMethod();
            })
        .when(locks)
        .lockForTransaction("billing:subscription:" + ready.subscriptionId());

    assertThatThrownBy(() -> payments.retryPayment(ready.owner().principal()))
        .isInstanceOf(BusinessException.class);

    assertThat(cancelled).isTrue();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(count("refund_request")).isZero();
  }

  @Test
  void 갱신_결제의_결과를_모르는_채_해지해도_승인되면_되살리지_않는다() {
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runRenewals(Instant.now());
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ENDED");

    approveLate(ready);

    assertEndedWithFullRefundReceived(ready);
  }

  @Test
  void 해지_뒤_다시_시작한_구독은_옛_결제가_승인돼도_새_이용_기간을_바꾸지_않는다() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    cancel(ready);
    Instant start = Instant.now().minusSeconds(1);
    Instant end = daysFromNow(30);
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ACTIVE', ended_at = NULL, current_period_start = ?,"
            + " current_period_end = ? WHERE id = ?",
        Timestamp.from(start),
        Timestamp.from(end),
        ready.subscriptionId());

    approveLate(ready);

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(
            jdbcTemplate
                .queryForObject(
                    "SELECT current_period_end FROM subscription WHERE id = ?",
                    Timestamp.class,
                    ready.subscriptionId())
                .toInstant())
        .isEqualTo(end);
    assertFullRefundReceived(ready);
  }

  @Test
  void 해지한_뒤_옛_결제를_실패로_해소하면_청구서를_취소하고_미납으로_남기지_않는다() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    cancel(ready);
    paymentGateway.forgetOrder(paymentGateway.charges().getLast().orderId());
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '2 hours'");
    HeldChargeOrders.Order order = heldOrders.all().getFirst();
    long notices = paymentNotices(ready);

    charges.requireReleasable(order);
    transactionTemplate.executeWithoutResult(
        tx -> charges.release(order, heldOrders.openEntryIds(order.orderId())));

    assertThat(invoice(ready)).containsEntry("status", "CANCELLED");
    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(count("refund_request")).isZero();
    assertThat(paymentNotices(ready)).isEqualTo(notices);
  }

  @Test
  void 대표_소속_행을_먼저_잡은_동의와_겹친_해지는_구독을_잠그기_전에_기다려_교착하지_않는다() {
    Ready ready = pastDue();
    CompletableFuture<Void> cancelling =
        transactionTemplate.execute(
            tx -> {
              jdbcTemplate.queryForObject(
                  "SELECT id FROM office_membership WHERE id = ? FOR UPDATE",
                  Long.class,
                  ready.owner().membership().getId());
              CompletableFuture<Void> waiting = CompletableFuture.runAsync(() -> cancel(ready));
              awaitRowLockWaiter(waiting);
              assertThat(
                      locks.tryLockForTransaction("billing:subscription:" + ready.subscriptionId()))
                  .isTrue();
              return waiting;
            });

    cancelling.join();

    assertThat(status(ready)).isEqualTo("ENDED");
  }

  private void awaitRowLockWaiter(CompletableFuture<?> waiting) {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_locks WHERE locktype IN ('transactionid', 'tuple')"
                + " AND NOT granted",
            Long.class)
        == 0) {
      assertThat(waiting).isNotDone();
      assertThat(System.nanoTime()).isLessThan(deadline);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  @Test
  void 해지한_뒤_반환_기간에_다시_결제하면_그대로_구독을_시작한다() {
    Ready ready = pastDue();
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ENDED");
    consentAgain(ready);

    payments.retryPayment(ready.owner().principal());

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(count("refund_request")).isZero();
    alerts.scan(Instant.now());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM incident_log WHERE title LIKE"
                    + " '%PAYMENT_APPROVED_AFTER_CANCELLATION%'",
                Long.class))
        .isZero();
  }

  @Test
  void 실패로_해소한_주문이_해지_뒤에_승인되면_원래_시도의_전액_환불을_한_번만_접수한다() {
    Ready ready = releasedAfterCancellation();
    paymentGateway.resolve(firstOrder(), PaymentStatus.SUCCEEDED);

    CompletableFuture<Void> other = CompletableFuture.runAsync(() -> jobs.runReconciliation());
    jobs.runReconciliation();
    other.join();
    jobs.runReconciliation();

    assertEndedWithFullRefundReceived(ready);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM refund_request r JOIN billing_charge_attempt a"
                    + " ON a.id = r.reason_event_id AND a.invoice_id = r.invoice_id"
                    + " WHERE a.result = 'SUCCESS'",
                Long.class))
        .isEqualTo(1);
    assertThat(heldOrders.all()).isEmpty();
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"DONE", "PARTIAL_CANCELED", "CANCELED"})
  void 해지_뒤_닫은_주문에서_찾은_승인은_보류로만_남기고_환불은_다음_주기의_조회_결과를_따른다(String nextFound) {
    Ready ready = releasedAfterCancellation();
    String order = firstOrder();
    paymentGateway.recordApproval(order, "late-payment-key", 39_900);

    jobs.runReconciliation();

    assertOnlyHeld(ready, 39_900);

    switch (nextFound) {
      case "PARTIAL_CANCELED" -> {
        doReturn(PARTLY_CANCELLED).when(gateway).inquire(any(), anyLong());
        doReturn(TEN_THOUSAND_CANCELLED).when(gateway).lookup(any());
      }
      case "CANCELED" -> paymentGateway.recordCanceledApproval(order, 39_900);
      default -> assertThat(nextFound).isEqualTo("DONE");
    }
    jobs.runReconciliation();
    jobs.runReconciliation();

    switch (nextFound) {
      case "PARTIAL_CANCELED" -> assertOnlyHeld(ready, 29_900);
      case "CANCELED" -> assertClosedWithoutRefund(ready);
      default -> {
        assertEndedWithFullRefundReceived(ready);
        assertThat(heldOrders.all()).isEmpty();
      }
    }
  }

  @Test
  void 승인_응답이_늦게_오는_사이_다른_작업이_일부_취소를_확인했으면_환불을_접수하지_않는다() {
    Ready ready = releasedAfterCancellation();
    paymentGateway.recordApproval(firstOrder(), "late-payment-key", 39_900);
    AtomicInteger inquiries = new AtomicInteger();
    doReturn(TEN_THOUSAND_CANCELLED).when(gateway).lookup(any());
    doAnswer(
            call -> {
              if (inquiries.incrementAndGet() > 1) {
                return PARTLY_CANCELLED;
              }
              CompletableFuture.runAsync(charges::reconcileHeldOrders).join();
              return call.callRealMethod();
            })
        .when(gateway)
        .inquire(any(), anyLong());

    charges.reconcileHeldOrders();

    assertThat(inquiries).hasValue(2);
    assertThat(count("refund_request")).isZero();
    jobs.runReconciliation();
    assertOnlyHeld(ready, 29_900);
  }

  @Test
  void 먼저_물은_작업이_전액_취소를_확인하면_그사이_찾은_승인의_환불을_접수하지_않고_다음_주기에_보류를_닫는다() {
    Ready ready = releasedAfterCancellation();
    String order = firstOrder();
    paymentGateway.recordApproval(order, "late-payment-key", 39_900);
    AtomicBoolean first = new AtomicBoolean();
    doAnswer(
            call -> {
              if (first.compareAndSet(false, true)) {
                CompletableFuture.runAsync(charges::reconcileHeldOrders).join();
                paymentGateway.recordCanceledApproval(order, 39_900);
              }
              return call.callRealMethod();
            })
        .when(gateway)
        .inquire(any(), anyLong());

    charges.reconcileHeldOrders();

    assertThat(count("refund_request")).isZero();
    jobs.runReconciliation();
    assertClosedWithoutRefund(ready);
  }

  @Test
  void 해지_뒤_다시_결제하려다_옛_주문의_승인을_찾으면_보내지_않고_다음_주기에_환불을_접수한다() {
    Ready ready = releasedAfterCancellation();
    consentAgain(ready);
    paymentGateway.recordApproval(firstOrder(), "late-payment-key", 39_900);

    assertThatThrownBy(() -> payments.retryPayment(ready.owner().principal()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_VERIFYING));

    assertOnlyHeld(ready, 39_900);
    assertNewInvoiceNotSent();
    jobs.runReconciliation();
    jobs.runReconciliation();
    assertEndedWithFullRefundReceived(ready);
    assertNewInvoiceNotSent();
  }

  @Test
  void 자동_청구가_멈춰_있어도_해지_뒤_찾은_승인의_환불을_다음_주기에_접수한다() {
    Ready ready = releasedAfterCancellation();
    paymentGateway.recordApproval(firstOrder(), "late-payment-key", 39_900);
    Object liveKey = ReflectionTestUtils.getField(guard, "liveKey");
    ReflectionTestUtils.setField(guard, "liveKey", true);
    try {
      assertThat(guard.canRunScheduledCharges()).isFalse();
      jobs.runAll(Instant.now());
      assertOnlyHeld(ready, 39_900);
      jobs.runAll(Instant.now());
    } finally {
      ReflectionTestUtils.setField(guard, "liveKey", liveKey);
    }

    assertEndedWithFullRefundReceived(ready);
    assertThat(heldOrders.all()).isEmpty();
  }

  private void assertOnlyHeld(Ready ready, long amount) {
    assertThat(count("refund_request")).isZero();
    assertThat(firstOrderInvoiceStatus()).isEqualTo("CANCELLED");
    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(heldOrders.all()).singleElement().matches(HeldChargeOrders.Order::approvalRecorded);
    assertThat(
            heldOrders.latestOpenApproval(firstOrder()).map(HeldChargeOrders.OpenApproval::amount))
        .contains(amount);
  }

  private void assertClosedWithoutRefund(Ready ready) {
    assertThat(count("refund_request")).isZero();
    assertThat(heldOrders.all()).isEmpty();
    assertThat(firstOrderInvoiceStatus()).isEqualTo("CANCELLED");
    assertThat(status(ready)).isEqualTo("ENDED");
  }

  private String firstOrderInvoiceStatus() {
    return jdbcTemplate.queryForObject(
        "SELECT i.status FROM billing_invoice i"
            + " JOIN billing_charge_attempt a ON a.invoice_id = i.id WHERE a.pg_order_id = ?",
        String.class,
        firstOrder());
  }

  private void assertNewInvoiceNotSent() {
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT i.status FROM billing_invoice i WHERE NOT EXISTS (SELECT 1 FROM"
                    + " billing_charge_attempt a WHERE a.invoice_id = i.id)",
                String.class))
        .containsExactly("UNBILLED");
  }

  @Test
  void 환불_접수를_저장하지_못하면_승인을_보류로_남기고_다음_점검에서_한_번만_접수한다() {
    Ready ready = releasedAfterCancellation();
    paymentGateway.resolve(firstOrder(), PaymentStatus.SUCCEEDED);
    jdbcTemplate.execute(
        "ALTER TABLE refund_request ADD CONSTRAINT refuse_late_refund"
            + " CHECK (reason_code <> 'LATE_APPROVAL') NOT VALID");
    try {
      jobs.runReconciliation();
      jobs.runReconciliation();
    } finally {
      jdbcTemplate.execute("ALTER TABLE refund_request DROP CONSTRAINT refuse_late_refund");
    }
    assertThat(invoice(ready)).containsEntry("status", "CANCELLED");
    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(count("refund_request")).isZero();
    assertThat(heldOrders.all()).singleElement().matches(HeldChargeOrders.Order::approvalRecorded);

    jobs.runReconciliation();
    jobs.runReconciliation();

    assertEndedWithFullRefundReceived(ready);
    assertThat(heldOrders.all()).isEmpty();
  }

  @Test
  void 해지하고_해소한_뒤_실제로_다시_결제한_구독은_옛_주문이_승인돼도_옛_결제만_환불을_접수한다() {
    Ready ready = releasedAfterCancellation();
    consentAgain(ready);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    payments.retryPayment(ready.owner().principal());
    assertThat(status(ready)).isEqualTo("ACTIVE");
    Map<String, Object> period = period(ready);

    paymentGateway.resolve(firstOrder(), PaymentStatus.SUCCEEDED);
    jobs.runReconciliation();
    jobs.runReconciliation();

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(period(ready)).isEqualTo(period);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT a.pg_order_id FROM refund_request r JOIN billing_charge_attempt a"
                    + " ON a.id = r.reason_event_id WHERE r.status = 'RECEIVED'",
                String.class))
        .containsExactly(firstOrder());
    assertThat(paymentGateway.cancels()).isEmpty();
  }

  @Test
  void 같은_청구서의_다른_결제가_이미_성공했으면_옛_주문의_승인은_보류로만_남긴다() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    release();
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    payments.retryPayment(ready.owner().principal());
    assertThat(status(ready)).isEqualTo("ACTIVE");
    cancellation(ready, Instant.now().minusSeconds(1), Instant.now().minusSeconds(1));

    paymentGateway.resolve(firstOrder(), PaymentStatus.SUCCEEDED);
    jobs.runReconciliation();

    assertThat(count("refund_request")).isZero();
    assertThat(heldOrders.all())
        .singleElement()
        .satisfies(order -> assertThat(order.orderId()).isEqualTo(firstOrder()))
        .matches(HeldChargeOrders.Order::approvalRecorded)
        .matches(HeldChargeOrders.Order::anotherSucceeded);
    assertThat(holdSummary()).contains(HeldChargeOrders.REFUND_NOT_RECEIVED);
    jdbcTemplate.update("UPDATE incident_log SET status = 'CLOSED', closed_at = now()");
    alerts.scan(Instant.now());
    assertThat(holdSummary()).contains(HeldChargeOrders.REFUND_NOT_RECEIVED);
    assertThat(reconciliationReasons()).contains(HeldChargeOrders.REFUND_NOT_RECEIVED);
  }

  @Test
  void 성공한_결제가_하나뿐인_보류에는_두_건이라는_이유를_붙이지_않는다() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    release();

    paymentGateway.resolve(firstOrder(), PaymentStatus.SUCCEEDED);
    jobs.runReconciliation();
    alerts.scan(Instant.now());

    assertThat(heldOrders.all())
        .singleElement()
        .matches(HeldChargeOrders.Order::approvalRecorded)
        .matches(order -> !order.anotherSucceeded());
    assertThat(holdSummary()).doesNotContain(HeldChargeOrders.REFUND_NOT_RECEIVED);
    assertThat(reconciliationReasons()).doesNotContain(HeldChargeOrders.REFUND_NOT_RECEIVED);
  }

  @Test
  void 교체_직전_확인_SQL은_끝난_구독에_남은_결과를_모르는_청구서만_센다() {
    Ready ready = prePayment();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.firstPayment(ready.owner().principal(), null);
    assertThat(endedWithUnknownPayment()).isZero();

    cancel(ready);
    assertThat(endedWithUnknownPayment()).isEqualTo(1);
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'PROCESSING'");
    assertThat(endedWithUnknownPayment()).isEqualTo(1);
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");

    approveLate(ready);
    assertThat(endedWithUnknownPayment()).isZero();
  }

  private long endedWithUnknownPayment() {
    return jdbcTemplate.execute(
        (Statement statement) -> {
          statement.execute(
              """
              BEGIN TRANSACTION READ ONLY;
              SELECT count(DISTINCT i.id) AS ended_with_unknown_payment
                FROM billing_invoice i
                JOIN subscription s ON s.id = i.subscription_id
               WHERE s.status = 'ENDED'
                 AND i.status IN ('PROCESSING', 'VERIFYING');
              ROLLBACK;
              """);
          assertThat(statement.getMoreResults()).isTrue();
          try (ResultSet rows = statement.getResultSet()) {
            assertThat(rows.next()).isTrue();
            return rows.getLong("ended_with_unknown_payment");
          }
        });
  }

  private String holdSummary() {
    return jdbcTemplate.queryForObject(
        "SELECT summary FROM incident_log WHERE title LIKE '%CHARGE_ORDER_ON_HOLD%'"
            + " AND status = 'DETECTED'",
        String.class);
  }

  private List<String> reconciliationReasons() {
    return jdbcTemplate
        .queryForList("SELECT DISTINCT business_date FROM billing_reconciliation_entry", Date.class)
        .stream()
        .flatMap(
            date ->
                opsBilling
                    .reconciliation(date.toString(), null, null, true, new PageQuery(0, 25))
                    .items()
                    .stream())
        .map(ReconciliationItem::differenceReason)
        .toList();
  }

  @Test
  void 해지_예약을_철회했으면_늦게_확인된_갱신_승인을_그대로_반영한다() {
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), true, true);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runRenewals(Instant.now());
    cancellation(ready, Instant.now(), daysFromNow(1));
    cancellations.withdraw(ready.owner().principal());

    approveLate(ready);

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(count("refund_request")).isZero();
  }

  @Test
  void 해지_효력이_시도보다_뒤일_때만_해지_뒤_승인으로_본다() {
    Ready ready = pastDue();
    Instant midnight =
        LocalDate.now(SEOUL).atStartOfDay(SEOUL).toInstant().truncatedTo(ChronoUnit.MICROS);
    cancellation(ready, midnight.minusSeconds(60), midnight);
    Instant later = midnight.plusSeconds(1);

    assertThat(cancelledSince(ready, midnight.minusNanos(1_000), later)).isTrue();
    assertThat(cancelledSince(ready, midnight, later)).isFalse();
    assertThat(cancelledSince(ready, midnight.plusNanos(1_000), later)).isFalse();
    assertThat(cancelledSince(ready, midnight.minusSeconds(5), midnight)).isTrue();
    assertThat(cancelledSince(ready, midnight.minusSeconds(5), midnight.minusNanos(1_000)))
        .isFalse();
    jdbcTemplate.update(
        "UPDATE subscription_cancellation SET revoked_at = ?",
        Timestamp.from(midnight.minusSeconds(1)));
    assertThat(cancelledSince(ready, midnight.minusSeconds(5), later)).isFalse();
  }

  @Test
  void 접수한_환불의_경보는_사무소를_닫아도_처리될_때까지_남는다() {
    Ready ready = prePayment();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.firstPayment(ready.owner().principal(), null);
    cancel(ready);
    approveLate(ready);
    alerts.scan(Instant.now());

    jdbcTemplate.update("UPDATE office SET closed_at = now() WHERE id = ?", officeId(ready));
    alerts.scan(Instant.now().plus(Duration.ofDays(30)));

    assertThat(openIncidents(ready)).isEqualTo(1);
  }

  @Test
  void 옛_서버가_되살린_구독은_자동으로_바꾸지_않고_사람이_닫을_때까지_경보로_남긴다() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    cancel(ready);
    Instant paidAt = Instant.now();
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'SUCCESS', resolved_at = ?",
        Timestamp.from(paidAt));
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'PAID', paid_at = ?", Timestamp.from(paidAt));
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ACTIVE', ended_at = NULL, current_period_start = ?,"
            + " current_period_end = ? WHERE id = ?",
        Timestamp.from(paidAt),
        Timestamp.from(daysFromNow(30)),
        ready.subscriptionId());

    alerts.scan(Instant.now());
    alerts.scan(Instant.now().plus(Duration.ofDays(30)));
    assertThat(openIncidents(ready)).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE incident_log SET status = 'RECOVERED', recovered_at = now(),"
            + " summary = summary || ' | 자동 해제: 조건이 사라짐' WHERE status = 'DETECTED'");
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE incident_log SET status = 'CLOSED', closed_at = now() WHERE status = 'DETECTED'");
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isZero();
    jobs.runReconciliation();
    jobs.runLateApprovalRefundSweep();
    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(count("refund_request")).isZero();
  }

  private Ready releasedAfterCancellation() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    cancel(ready);
    release();
    assertThat(invoice(ready)).containsEntry("status", "CANCELLED");
    return ready;
  }

  private void release() {
    paymentGateway.forgetOrder(firstOrder());
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '2 hours'");
    HeldChargeOrders.Order order = heldOrders.all().getFirst();
    long operator = fixtures.approverOperator();
    jdbcTemplate.update(
        "INSERT INTO operator_role_assignment (operator_account_id, role) VALUES (?, 'BILLING')",
        operator);
    opsBilling.resolve(
        operator,
        order.entryId(),
        new ReconciliationResolveRequest("승인 여부를 알 수 없었음", "결제대행사 거래 조회 확인", null));
  }

  private String firstOrder() {
    return paymentGateway.charges().getFirst().orderId();
  }

  private void consentAgain(Ready ready) {
    fixtures.consent(
        ready.subscriptionId(),
        ready.owner().user().getId(),
        officeId(ready),
        39_900,
        3_627,
        39_900);
  }

  private void cancellation(Ready ready, Instant requested, Instant effective) {
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        ready.subscriptionId(),
        Timestamp.from(requested),
        Timestamp.from(effective),
        ready.owner().membership().getId());
  }

  private boolean cancelledSince(Ready ready, Instant attemptedAt, Instant now) {
    return queries.cancelledSince(ready.subscriptionId(), attemptedAt, now);
  }

  private Map<String, Object> period(Ready ready) {
    return jdbcTemplate.queryForMap(
        "SELECT current_period_start, current_period_end FROM subscription WHERE id = ?",
        ready.subscriptionId());
  }

  private Ready prePayment() {
    return ready(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)), true, true);
  }

  private Ready pastDue() {
    Instant due = daysFromNow(-2);
    Ready ready =
        ready(
            seed -> seed.status("PAST_DUE_GRACE").period(daysFromNow(-32), due).pastDueSince(due),
            true,
            true);
    fixtures
        .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
        .status("FAILED")
        .period(due, daysFromNow(28))
        .insert();
    return ready;
  }

  private void cancel(Ready ready) {
    MockHttpSession session = new MockHttpSession();
    stepUp.grant(session);
    cancellations.cancel(ready.owner().principal(), session);
  }

  private void approveLate(Ready ready) {
    paymentGateway.resolve(paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    jobs.runReconciliation();
    assertThat(invoice(ready)).containsEntry("status", "PAID");
  }

  private void await(CompletableFuture<?> paying) {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (paymentGateway.charges().isEmpty() && !paying.isDone()) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  private void assertEndedWithFullRefundReceived(Ready ready) {
    assertThat(status(ready)).isEqualTo("ENDED");
    assertFullRefundReceived(ready);
  }

  private void assertFullRefundReceived(Ready ready) {
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, reason_code, refund_amount FROM refund_request"
                    + " WHERE office_id = ?",
                officeId(ready)))
        .containsEntry("status", "RECEIVED")
        .containsEntry("reason_code", "LATE_APPROVAL")
        .containsEntry("refund_amount", 39_900L);
    assertThat(firstOrderInvoiceStatus()).isEqualTo("PAID");
    assertThat(paymentGateway.cancels()).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE recipient_user_id = ?"
                    + " AND message LIKE '%완료되었습니다%'",
                Long.class, ready.owner().user().getId()))
        .isZero();
  }

  private Map<String, Object> invoice(Ready ready) {
    return jdbcTemplate.queryForMap(
        "SELECT status FROM billing_invoice WHERE office_id = ?", officeId(ready));
  }

  private long paymentNotices(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ?"
            + " AND notification_type = 'PAYMENT'",
        Long.class,
        ready.owner().user().getId());
  }

  private long openIncidents(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM incident_log n JOIN billing_invoice i ON n.title LIKE"
            + " '%PAYMENT_APPROVED_AFTER_CANCELLATION:invoice:' || i.id"
            + " WHERE i.office_id = ? AND n.status = 'DETECTED'",
        Long.class, officeId(ready));
  }

  private long count(String table) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
  }

  private String status(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private static long officeId(Ready ready) {
    return ready.owner().office().getId();
  }
}
