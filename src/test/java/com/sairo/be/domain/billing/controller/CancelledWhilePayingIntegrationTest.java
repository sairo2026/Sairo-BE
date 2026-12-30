package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.CancellationService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class CancelledWhilePayingIntegrationTest extends PaymentTestBase {

  @Autowired private DirectPaymentService payments;
  @Autowired private CancellationService cancellations;
  @Autowired private StepUpState stepUp;
  @Autowired private BillingJobService jobs;
  @Autowired private BillingChargeService charges;
  @Autowired private HeldChargeOrders heldOrders;
  @Autowired private ReconciliationAlertService alerts;
  @Autowired private TransactionTemplate transactionTemplate;
  @MockitoSpyBean private AdvisoryLock locks;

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
  void 해지한_뒤_반환_기간에_다시_결제하면_그대로_구독을_시작한다() {
    Ready ready = pastDue();
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ENDED");
    fixtures.consent(
        ready.subscriptionId(),
        ready.owner().user().getId(),
        officeId(ready),
        39_900,
        3_627,
        39_900);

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
    assertThat(invoice(ready)).containsEntry("status", "PAID");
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
