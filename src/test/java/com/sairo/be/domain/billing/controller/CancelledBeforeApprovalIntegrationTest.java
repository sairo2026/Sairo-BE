package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.CancellationService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;

@IntegrationTest
class CancelledBeforeApprovalIntegrationTest extends PaymentTestBase {

  private enum Payment {
    FIRST,
    RENEWAL,
    PAST_DUE
  }

  @Autowired private BillingQueryRepository queries;
  @Autowired private DirectPaymentService payments;
  @Autowired private CancellationService cancellations;
  @Autowired private StepUpState stepUp;
  @Autowired private BillingJobService jobs;

  @ParameterizedTest
  @EnumSource(Payment.class)
  void 결과를_모르는_결제를_두고_해지하면_승인돼도_되살리지_않고_전액_환불을_접수만_한다(Payment payment) {
    Ready ready = unresolved(payment);
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ENDED");
    Map<String, Object> before = subscription(ready);

    approveLate();
    jobs.runReconciliation();
    jobs.runLateApprovalRefundSweep();

    assertThat(subscription(ready)).isEqualTo(before);
    assertFullRefundReceived(ready);
  }

  @ParameterizedTest
  @EnumSource(Payment.class)
  void 해지하지_않은_결제는_늦게_승인돼도_환불로_접수하지_않고_이용을_시작한다(Payment payment) {
    Ready ready = unresolved(payment);

    approveLate();
    jobs.runReconciliation();
    jobs.runLateApprovalRefundSweep();

    assertStartedWithoutRefund(ready);
  }

  @ParameterizedTest
  @EnumSource(Payment.class)
  void 바로_승인된_결제는_환불로_접수하지_않는다(Payment payment) {
    Ready ready = prepared(payment);

    pay(payment, ready);

    assertStartedWithoutRefund(ready);
  }

  @Test
  void 기간_끝_해지_예약의_효력이_지난_뒤_승인되면_기간을_늘리지_않고_전액_환불을_접수한다() {
    Ready ready = unresolved(Payment.PAST_DUE);
    Instant periodEnd = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ACTIVE', past_due_since = NULL,"
            + " current_period_start = ?, current_period_end = ? WHERE id = ?",
        Timestamp.from(monthBefore(periodEnd)),
        Timestamp.from(periodEnd),
        ready.subscriptionId());
    cancellation(ready, periodEnd.minusSeconds(60), periodEnd);
    Map<String, Object> before = subscription(ready);

    approveLate();

    assertThat(subscription(ready)).isEqualTo(before);
    assertFullRefundReceived(ready);
    jobs.runRenewals(Instant.now());
    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("refund_request")).isEqualTo(1);
  }

  @Test
  void 기간이_남았을_때_해지하면_기간_끝에_청구하지_않고_끝난다() {
    Instant periodEnd = daysFromNow(1);
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(monthBefore(periodEnd), periodEnd), true, true);
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ACTIVE");
    Instant passed = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.MICROS);
    jdbcTemplate.update(
        "UPDATE subscription SET current_period_end = ? WHERE id = ?",
        Timestamp.from(passed),
        ready.subscriptionId());
    jdbcTemplate.update(
        "UPDATE subscription_cancellation SET requested_at = ?, effective_at = ?",
        Timestamp.from(passed.minusSeconds(60)),
        Timestamp.from(passed));

    jobs.runRenewals(Instant.now());

    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("billing_invoice")).isZero();
    assertThat(count("refund_request")).isZero();
  }

  @Test
  void 기간_끝_해지_예약의_효력이_오기_전에_승인되면_그대로_반영한다() {
    Ready ready = unresolved(Payment.RENEWAL);
    cancellation(ready, Instant.now(), daysFromNow(1));

    approveLate();

    assertStartedWithoutRefund(ready);
  }

  @Test
  void 해지_예약을_철회했으면_늦게_확인된_승인을_그대로_반영한다() {
    Ready ready = unresolved(Payment.RENEWAL);
    cancellation(ready, Instant.now(), daysFromNow(1));
    cancellations.withdraw(ready.owner().principal());

    approveLate();

    assertStartedWithoutRefund(ready);
  }

  @Test
  void 결제사_응답을_기다리는_동안_해지해도_되살리지_않고_전액_환불을_접수만_한다() {
    Ready ready = prepared(Payment.PAST_DUE);
    paymentGateway.delayCharges(4_000);
    CompletableFuture<Void> paying =
        CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()));
    awaitCharge(paying);

    cancel(ready);

    assertThat(paying).isNotDone();
    paying.join();
    assertThat(status(ready)).isEqualTo("ENDED");
    assertFullRefundReceived(ready);
  }

  @Test
  void 해지한_뒤_새로_보낸_결제는_환불로_접수하지_않고_이용을_시작한다() {
    Ready ready = prepared(Payment.PAST_DUE);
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

    assertActiveWithoutRefund(ready);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT status FROM billing_invoice WHERE office_id = ? ORDER BY id",
                String.class,
                officeId(ready)))
        .containsExactly("CANCELLED", "PAID");
  }

  @Test
  void 해지_효력이_시도보다_뒤일_때만_해지_뒤_승인으로_본다() {
    Ready ready = prepared(Payment.PAST_DUE);
    Instant effective = Instant.now().minusSeconds(3_600).truncatedTo(ChronoUnit.MICROS);
    cancellation(ready, effective.minusSeconds(60), effective);
    Instant later = effective.plusSeconds(1);

    assertThat(cancelledSince(ready, effective.minusNanos(1_000), later)).isTrue();
    assertThat(cancelledSince(ready, effective, later)).isFalse();
    assertThat(cancelledSince(ready, effective.plusNanos(1_000), later)).isFalse();
    assertThat(cancelledSince(ready, effective.minusSeconds(5), effective)).isTrue();
    assertThat(cancelledSince(ready, effective.minusSeconds(5), effective.minusNanos(1_000)))
        .isFalse();
    jdbcTemplate.update(
        "UPDATE subscription_cancellation SET revoked_at = ?",
        Timestamp.from(effective.minusSeconds(1)));
    assertThat(cancelledSince(ready, effective.minusSeconds(5), later)).isFalse();
  }

  private Ready prepared(Payment payment) {
    Instant due = daysFromNow(-2);
    Instant ended = daysFromNow(-1);
    return switch (payment) {
      case FIRST ->
          ready(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)), true, true);
      case RENEWAL ->
          ready(seed -> seed.status("ACTIVE").period(monthBefore(ended), ended), true, true);
      case PAST_DUE -> {
        Ready ready =
            ready(
                seed ->
                    seed.status("PAST_DUE_GRACE").period(daysFromNow(-32), due).pastDueSince(due),
                true,
                true);
        fixtures
            .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
            .status("FAILED")
            .period(due, daysFromNow(28))
            .insert();
        yield ready;
      }
    };
  }

  private void pay(Payment payment, Ready ready) {
    switch (payment) {
      case FIRST -> payments.firstPayment(ready.owner().principal(), null);
      case RENEWAL -> jobs.runRenewals(Instant.now());
      case PAST_DUE -> payments.retryPayment(ready.owner().principal());
    }
  }

  private Ready unresolved(Payment payment) {
    Ready ready = prepared(payment);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(payment, ready);
    assertThat(invoiceStatus(ready)).isEqualTo("VERIFYING");
    return ready;
  }

  private void approveLate() {
    paymentGateway.resolve(paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    jobs.runReconciliation();
  }

  private void cancel(Ready ready) {
    MockHttpSession session = new MockHttpSession();
    stepUp.grant(session);
    cancellations.cancel(ready.owner().principal(), session);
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

  private void awaitCharge(CompletableFuture<?> paying) {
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

  private void assertStartedWithoutRefund(Ready ready) {
    assertActiveWithoutRefund(ready);
    assertThat(invoiceStatus(ready)).isEqualTo("PAID");
  }

  private void assertActiveWithoutRefund(Ready ready) {
    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT current_period_end > now() FROM subscription WHERE id = ?",
                Boolean.class,
                ready.subscriptionId()))
        .isTrue();
    assertThat(subscription(ready).get("current_period_end"))
        .isEqualTo(
            jdbcTemplate.queryForObject(
                "SELECT billing_period_end FROM billing_invoice"
                    + " WHERE office_id = ? AND status = 'PAID'",
                Timestamp.class,
                officeId(ready)));
    assertThat(count("refund_request")).isZero();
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
    assertThat(invoiceStatus(ready)).isEqualTo("PAID");
    assertThat(paymentGateway.cancels()).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification WHERE recipient_user_id = ?"
                    + " AND message LIKE '%완료되었습니다%'",
                Long.class, ready.owner().user().getId()))
        .isZero();
  }

  private Map<String, Object> subscription(Ready ready) {
    return jdbcTemplate.queryForMap(
        "SELECT status, current_period_start, current_period_end, ended_at FROM subscription"
            + " WHERE id = ?",
        ready.subscriptionId());
  }

  private String status(Ready ready) {
    return (String) subscription(ready).get("status");
  }

  private String invoiceStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE office_id = ?", String.class, officeId(ready));
  }

  private long count(String table) {
    return jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class);
  }

  private static Instant monthBefore(Instant end) {
    return BillingPeriods.boundary(end, -1);
  }

  private static long officeId(Ready ready) {
    return ready.owner().office().getId();
  }
}
