package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.CancellationService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.PlanNoticeJobService;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.home.repository.NotificationDeliveryRepository;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;

@IntegrationTest
class ResubscribedAfterCancellationIntegrationTest extends PaymentTestBase {

  @Autowired private DirectPaymentService payments;
  @Autowired private CancellationService cancellations;
  @Autowired private StepUpState stepUp;
  @Autowired private BillingJobService jobs;
  @Autowired private PlanNoticeJobService notices;
  @Autowired private NotificationDeliveryRepository deliveries;
  @Autowired private SubscriptionCurrentService subscriptions;

  @Test
  void 해지한_뒤_다시_결제하면_다음_갱신도_청구하고_이용을_이어_간다() {
    Ready ready = pastDue();
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ENDED");
    payAgain(ready);

    renewAfterPeriodEnd(ready);

    assertRenewed(ready, 2);
  }

  @Test
  void 이전_판이_다시_결제한_구독도_청구_작업이_옛_해지를_정리해_다음_갱신을_청구한다() {
    Ready ready = pastDue();
    cancel(ready);
    payAgain(ready);
    jdbcTemplate.update(
        "UPDATE subscription_cancellation SET revoked_at = NULL WHERE subscription_id = ?",
        ready.subscriptionId());

    jobs.runAll(Instant.now());
    renewAfterPeriodEnd(ready);

    assertRenewed(ready, 2);
  }

  @Test
  void 결제를_기다리는_동안_해지하고_거절된_뒤_다시_결제해도_다음_갱신을_청구한다() {
    Ready ready = pastDue();
    paymentGateway.respondWith(PaymentStatus.FAILED);
    paymentGateway.failWithCode("REJECT_CARD_PAYMENT");
    paymentGateway.delayCharges(4_000);
    CompletableFuture<Void> paying =
        CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()));
    awaitCharge(paying);
    cancel(ready);
    assertThat(paying).isNotDone();
    assertThatThrownBy(paying::join).isNotNull();
    assertThat(status(ready)).isEqualTo("ENDED");
    paymentGateway.delayCharges(0);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    payAgain(ready);

    renewAfterPeriodEnd(ready);

    assertRenewed(ready, 3);
  }

  @Test
  void 해지한_뒤_다시_결제하면_결제_안내에_다음_결제일이_나오고_결제_예정도_알린다() {
    Ready ready = pastDue();
    cancel(ready);
    payAgain(ready);

    assertThat(emails(ready, "PAYMENT"))
        .singleElement()
        .asString()
        .contains("결제가 완료되었습니다")
        .contains("다음 결제 예정일");
    assertThat(cancellationScheduled(ready)).isFalse();

    notices.runPaymentUpcomingNotices(periodEnd(ready).minus(3, ChronoUnit.DAYS));

    assertThat(emails(ready, "PAYMENT")).hasSize(2).last().asString().contains("39,900원");
  }

  @Test
  void 해지한_뒤_다시_결제하면_구독_조회에_해지_시각은_없고_다음_결제일이_나온다() {
    Ready ready = pastDue();
    cancel(ready);
    assertCurrent(ready, null, null);

    payAgain(ready);

    assertCurrent(ready, null, periodEnd(ready));
  }

  @Test
  void 다시_결제한_뒤_또_해지하면_새_해지가_기간_끝에_적용된다() {
    Ready ready = pastDue();
    cancel(ready);
    payAgain(ready);
    Instant end = periodEnd(ready);

    cancel(ready);

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(cancellationScheduled(ready)).isTrue();
    assertCurrent(ready, end, null);
    notices.runPaymentUpcomingNotices(end.minus(3, ChronoUnit.DAYS));
    assertThat(emails(ready, "PAYMENT")).hasSize(1);

    jobs.runRenewals(end.plusSeconds(1));

    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(
            jdbcTemplate
                .queryForObject(
                    "SELECT ended_at FROM subscription WHERE id = ?",
                    Timestamp.class,
                    ready.subscriptionId())
                .toInstant())
        .isEqualTo(end);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(latestConsentAgreed(ready)).isFalse();
  }

  @Test
  void 기간이_남았을_때_해지하면_기간_끝에_청구하지_않고_끝난다() {
    Instant end = daysFromNow(1);
    Ready ready =
        ready(
            seed -> seed.status("ACTIVE").period(BillingPeriods.boundary(end, -1), end),
            true,
            true);
    cancel(ready);
    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(cancellationScheduled(ready)).isTrue();
    assertCurrent(ready, end, null);

    jobs.runRenewals(end.plusSeconds(1));

    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM billing_invoice WHERE office_id = ?",
                Long.class,
                officeId(ready)))
        .isZero();
  }

  private void payAgain(Ready ready) {
    fixtures.consent(
        ready.subscriptionId(),
        ready.owner().user().getId(),
        officeId(ready),
        39_900,
        3_627,
        39_900);
    payments.retryPayment(ready.owner().principal());
    assertThat(status(ready)).isEqualTo("ACTIVE");
  }

  private void renewAfterPeriodEnd(Ready ready) {
    Instant end = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MICROS);
    Instant start = BillingPeriods.boundary(end, -1);
    jdbcTemplate.update(
        "UPDATE subscription SET current_period_start = ?, current_period_end = ?,"
            + " cycle_anchor_at = ? WHERE id = ?",
        Timestamp.from(start),
        Timestamp.from(end),
        Timestamp.from(start),
        ready.subscriptionId());
    jobs.runRenewals(Instant.now());
  }

  private void assertRenewed(Ready ready, int charges) {
    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(periodEnd(ready)).isAfter(Instant.now());
    assertThat(paymentGateway.charges()).hasSize(charges);
    assertThat(latestConsentAgreed(ready)).isTrue();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM billing_invoice WHERE office_id = ? AND status = 'PAID'",
                Long.class,
                officeId(ready)))
        .isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM refund_request WHERE office_id = ?",
                Long.class,
                officeId(ready)))
        .isZero();
  }

  private void assertCurrent(Ready ready, Instant cancellationEffectiveAt, Instant nextChargeAt) {
    var found = subscriptions.current(ready.owner().principal());
    assertThat(instant(found.cancellationEffectiveAt())).isEqualTo(cancellationEffectiveAt);
    assertThat(instant(found.nextChargeAt())).isEqualTo(nextChargeAt);
  }

  private static Instant instant(OffsetDateTime at) {
    return at == null ? null : at.toInstant();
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

  private boolean cancellationScheduled(Ready ready) {
    return deliveries.subscriptionState(officeId(ready)).orElseThrow().cancellationScheduled();
  }

  private List<String> emails(Ready ready, String type) {
    return jdbcTemplate.queryForList(
        "SELECT d.email_body FROM notification n JOIN notification_delivery d"
            + " ON d.notification_id = n.id WHERE n.recipient_user_id = ?"
            + " AND n.notification_type = ? AND d.email_body IS NOT NULL ORDER BY n.id",
        String.class,
        ready.owner().user().getId(),
        type);
  }

  private boolean latestConsentAgreed(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT agreed FROM subscription_purchase_consent WHERE subscription_id = ?"
            + " ORDER BY id DESC LIMIT 1",
        Boolean.class,
        ready.subscriptionId());
  }

  private Instant periodEnd(Ready ready) {
    return jdbcTemplate
        .queryForObject(
            "SELECT current_period_end FROM subscription WHERE id = ?",
            Timestamp.class,
            ready.subscriptionId())
        .toInstant();
  }

  private String status(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private static long officeId(Ready ready) {
    return ready.owner().office().getId();
  }
}
