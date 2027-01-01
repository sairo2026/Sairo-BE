package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.ReconciliationResolveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeReapproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.service.OfficeRevocationService;
import com.sairo.be.domain.ops.service.OperatorRegistrationReviewService;
import com.sairo.be.domain.ops.service.OpsBillingService;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class UnapprovedOfficeChargeIntegrationTest extends PaymentTestBase {

  private static final List<String> GUARD_FIELDS =
      List.of("liveKey", "billingProperties", "testOfficeIds", "publicLiveBillingEnabled");

  @Autowired private LiveChargingGuard guard;
  @Autowired private BillingJobService jobs;
  @Autowired private BillingChargeService charges;
  @Autowired private OperatorRegistrationReviewService registrations;
  @Autowired private ReconciliationAlertService alerts;
  @Autowired private HeldChargeOrders heldOrders;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private SystemJobRunService jobRuns;
  @Autowired private PaymentGatewayRouter gatewayRouter;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private DirectPaymentService payments;
  @Autowired private SubscriptionCurrentService subscriptionCurrent;
  @Autowired private OpsBillingService opsBilling;
  @MockitoSpyBean private AdvisoryLock locks;
  @Autowired private OfficeRevocationService revocations;
  @Autowired private AccessContextService accessContext;

  private List<Object> originalGuard;

  @BeforeEach
  void liveEnvironmentWithOpenedOffices() {
    originalGuard =
        GUARD_FIELDS.stream().map(name -> ReflectionTestUtils.getField(guard, name)).toList();
    live(false);
  }

  @AfterEach
  void restoreGuard() {
    for (int i = 0; i < GUARD_FIELDS.size(); i++) {
      ReflectionTestUtils.setField(guard, GUARD_FIELDS.get(i), originalGuard.get(i));
    }
  }

  @Test
  void 인증이_취소된_사무소는_갱신일이_지나도_청구하지_않고_경보만_남긴다() {
    Ready approved = renewalDue(-1);
    Ready revoked = renewalDue(-1);
    revoke(revoked);

    jobs.runAll(Instant.now());

    assertThat(attempts(approved)).isEqualTo(1);
    assertUntouched(revoked, "ACTIVE");
    assertThat(invoices(revoked)).isZero();
    assertThat(jobRuns("renewal:" + revoked.subscriptionId())).isZero();
    alerts.scan(Instant.now());
    assertThat(openIncidents(revoked)).isEqualTo(1);
    assertThat(openIncidents(approved)).isZero();
  }

  @Test
  void 인증이_취소된_사무소는_재시도도_미납_제한과_종료도_하지_않는다() {
    Ready approved = retryDue(-2);
    Ready grace = retryDue(-10);
    Ready expired = retryDue(-40);
    revoke(grace);
    revoke(expired);

    jobs.runRetries(Instant.now());
    jobs.runDelinquency(Instant.now());

    assertThat(attempts(approved)).isEqualTo(1);
    assertUntouched(grace, "PAST_DUE_GRACE");
    assertUntouched(expired, "PAST_DUE_GRACE");
    assertThat(jobRuns("delinquency-")).isZero();
    alerts.scan(Instant.now());
    assertThat(openIncidents(grace)).isEqualTo(1);
    assertThat(openIncidents(expired)).isEqualTo(1);
  }

  @Test
  void 인증이_취소된_사무소는_예약된_첫_청구를_보내지_않는다() {
    live(true);
    long event =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
    Ready approved = trialDue(event);
    Ready revoked = trialDue(event);
    revoke(revoked);

    jobs.runFirstCharges(Instant.now());

    assertThat(attempts(approved)).isEqualTo(1);
    assertUntouched(revoked, "TRIAL");
    alerts.scan(Instant.now());
    assertThat(openIncidents(revoked)).isEqualTo(1);
  }

  @Test
  void 인증이_취소된_사무소는_첫_결제_대기_기한이_지나도_미납으로_끝내지_않는다() {
    live(true);
    Ready approved = prePaymentExpired();
    Ready revoked = prePaymentExpired();
    revoke(revoked);

    jobs.runPrePaymentExpiry(Instant.now());

    assertThat(status(approved)).isEqualTo("ENDED");
    assertUntouched(revoked, "PRE_PAYMENT");
    alerts.scan(Instant.now());
    assertThat(openIncidents(revoked)).isZero();
  }

  @Test
  void 운영자가_실패한_작업을_다시_실행해도_인증이_취소된_사무소는_청구하지_않는다() {
    Ready approved = renewalDue(-1);
    Ready revoked = renewalDue(-1);
    Ready retry = retryDue(-10);
    revoke(revoked);
    revoke(retry);

    assertThat(rerunRenewal(approved)).isTrue();
    assertThat(rerunRenewal(revoked)).isFalse();
    long invoice = invoiceOf(retry);
    long retryAt =
        jdbcTemplate
            .queryForObject(
                "SELECT next_retry_at FROM billing_invoice WHERE id = ?", Timestamp.class, invoice)
            .toInstant()
            .getEpochSecond();
    assertThat(jobs.rerunWork("billing-retry", "retry:" + invoice + ":" + retryAt, Instant.now()))
        .isEmpty();
  }

  @Test
  void 대상을_고른_뒤_인증이_취소되면_결제_시도를_만들지_않는다() {
    Ready ready = retryDue(-10);
    revoke(ready);

    assertThatThrownBy(() -> charges.chargeScheduledRenewal(invoiceOf(ready)))
        .isInstanceOf(BusinessException.class);

    assertUntouched(ready, "PAST_DUE_GRACE");
  }

  @Test
  void 보내기_직전에_인증이_취소되면_보내지_않고_시도만_끝내_보류도_경보도_남기지_않는다() {
    Ready ready = renewalDue(-1);
    beforeFinalCheck(ready, () -> revoke(ready));

    jobs.runRenewals(Instant.now());

    assertNothingSentTo(ready, "ACTIVE");
    assertThat(invoiceStatus(ready)).isEqualTo("UNBILLED");
    assertThat(lastAttempt(ready)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
    assertThat(heldOrders.onSubscription(ready.subscriptionId())).isFalse();
    alerts.scan(Instant.now());
    assertThat(revocationSummary(ready)).doesNotContain("진행 중 결제 있음");
    jobs.runAll(Instant.now().plus(Duration.ofMinutes(20)));
    alerts.scan(Instant.now().plus(Duration.ofMinutes(20)));
    assertNothingSentTo(ready, "ACTIVE");
    assertThat(incidentsOfInvoice(invoiceOf(ready))).isZero();
  }

  @Test
  void 보내지_않은_시도는_세지_않아_다시_승인된_뒤_첫_거절에_안내와_다음_재시도가_남는다() {
    Ready ready = retryDue(-2);
    Instant retryAt = daysFromNow(1);
    jdbcTemplate.update(
        "UPDATE billing_invoice SET next_retry_at = ? WHERE id = ?",
        Timestamp.from(retryAt),
        invoiceOf(ready));
    beforeFinalCheck(ready, () -> revoke(ready));
    assertRefused(() -> payments.retryPayment(ready.owner().principal()));
    assertNothingSentTo(ready, "PAST_DUE_GRACE");
    assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
    assertThat(nextRetryAt(ready)).isEqualTo(retryAt);

    approveAgain(ready, Instant.now());
    paymentGateway.respondWith(PaymentStatus.FAILED);
    assertThatThrownBy(() -> payments.retryPayment(ready.owner().principal()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_FAILED));

    assertThat(attempts(ready)).isEqualTo(2);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(paymentNotices(ready)).isEqualTo(1);
    assertThat(nextRetryAt(ready)).isNotNull();

    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    payments.retryPayment(ready.owner().principal());
    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(invoiceStatus(ready)).isEqualTo("PAID");
  }

  @Test
  void 보내지_않은_시도를_끝내지_못하면_처리_중으로_두고_회수_작업이_닫아_다시_승인된_뒤_한_번만_청구한다() {
    Ready ready = renewalDue(-1);
    AtomicBoolean closingFails = revokeAtFinalCheckWithoutClosing(ready);

    jobs.runRenewals(Instant.now());

    assertNothingSentTo(ready, "ACTIVE");
    assertThat(invoiceStatus(ready)).isEqualTo("PROCESSING");
    closingFails.set(false);
    age(ready);
    for (int run = 0; run < 2; run++) {
      jobs.runAll(Instant.now());
      assertThat(invoiceStatus(ready)).isEqualTo("UNBILLED");
      assertThat(lastAttempt(ready)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
      assertThat(heldOrders.onSubscription(ready.subscriptionId())).isFalse();
      assertNothingSentTo(ready, "ACTIVE");
    }

    revokedAt(ready, daysFromNow(-10));
    approveAgain(ready, daysFromNow(-5));
    jobs.runRenewals(Instant.now());
    jobs.runRenewals(Instant.now());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(attempts(ready)).isEqualTo(2);
    assertThat(invoiceStatus(ready)).isEqualTo("PAID");
  }

  @Test
  void 보내지_않은_첫_결제를_끝내지_못하면_처리_중으로_두고_회수_작업이_닫아_다시_승인된_뒤_한_번만_청구한다() {
    live(true);
    Ready ready = trialDue(trialEvent());
    AtomicBoolean closingFails = revokeAtFinalCheckWithoutClosing(ready);

    jobs.runFirstCharges(Instant.now());

    assertNothingSentTo(ready, "TRIAL");
    assertThat(invoiceStatus(ready)).isEqualTo("PROCESSING");
    closingFails.set(false);
    age(ready);
    for (int run = 0; run < 2; run++) {
      jobs.runAll(Instant.now());
      assertThat(invoiceStatus(ready)).isEqualTo("UNBILLED");
      assertThat(lastAttempt(ready)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
      assertThat(heldOrders.onSubscription(ready.subscriptionId())).isFalse();
      assertNothingSentTo(ready, "TRIAL");
    }

    revokedAt(ready, daysFromNow(-10));
    approveAgain(ready, daysFromNow(-5));
    jobs.runFirstCharges(Instant.now());
    jobs.runFirstCharges(Instant.now());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(attempts(ready)).isEqualTo(2);
    assertThat(invoiceStatus(ready)).isEqualTo("PAID");
    assertThat(status(ready)).isEqualTo("ACTIVE");
  }

  @Test
  void 반환_기간에_다시_결제하는_중에_철회하면_구독이_끝나_있어도_정리될_때까지_경보를_남긴다() {
    Ready paid = returningPayment();
    Ready released = returningPayment();

    revoke(paid);
    revoke(released);

    alerts.scan(Instant.now());
    for (Ready ready : List.of(paid, released)) {
      assertThat(status(ready)).isEqualTo("ENDED");
      assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
      assertThat(revocationSummary(ready)).contains("진행 중 결제 있음");
    }

    age(paid);
    paymentGateway.resolve(orderOf(paid), PaymentStatus.SUCCEEDED);
    jobs.runReconciliation();
    paymentGateway.forgetOrder(orderOf(released));
    age(released);
    release(released);
    alerts.scan(Instant.now());

    assertThat(invoiceStatus(paid)).isEqualTo("PAID");
    assertThat(status(paid)).isEqualTo("ACTIVE");
    assertThat(revocationIncidents(paid, "DETECTED")).isEqualTo(1);
    assertThat(status(released)).isEqualTo("ENDED");
    assertThat(revocationIncidents(released, "DETECTED")).isZero();
    assertThat(revocationIncidents(released, "RECOVERED")).isEqualTo(1);
  }

  @Test
  void 첫_결제의_결과를_몰라_체험이_끝난_뒤_철회해도_경보를_남긴다() {
    live(true);
    Ready ready = trialDue(trialEvent());
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runFirstCharges(Instant.now());
    assertThat(status(ready)).isEqualTo("ENDED");
    assertThat(invoiceStatus(ready)).isEqualTo("VERIFYING");

    revoke(ready);
    alerts.scan(Instant.now());

    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
    assertThat(revocationSummary(ready)).contains("진행 중 결제 있음");
  }

  @Test
  void 갱신_결제를_준비하지_못한_뒤_철회되면_미납으로_넘기지_않는다() {
    Ready approved = renewalDue(-1);
    AtomicInteger approvedCalls = losePaymentMethodThen(approved, () -> {});
    jobs.runRenewals(Instant.now());
    assertThat(approvedCalls).hasValue(2);
    assertThat(status(approved)).isEqualTo("PAST_DUE_GRACE");

    Ready revoked = renewalDue(-1);
    AtomicInteger revokedCalls = losePaymentMethodThen(revoked, () -> revoke(revoked));
    jobs.runRenewals(Instant.now());

    assertThat(revokedCalls).hasValue(2);
    assertUntouched(revoked, "ACTIVE");
  }

  @Test
  void 첫_결제를_준비하지_못한_뒤_철회되면_첫_결제_대기로_넘기지_않는다() {
    live(true);
    long event = trialEvent();
    Ready approved = trialDue(event);
    AtomicInteger approvedCalls = losePaymentMethodThen(approved, () -> {});
    jobs.runFirstCharges(Instant.now());
    assertThat(approvedCalls).hasValue(2);
    assertThat(status(approved)).isEqualTo("PRE_PAYMENT");

    Ready revoked = trialDue(event);
    AtomicInteger revokedCalls = losePaymentMethodThen(revoked, () -> revoke(revoked));
    jobs.runFirstCharges(Instant.now());

    assertThat(revokedCalls).hasValue(2);
    assertUntouched(revoked, "TRIAL");
  }

  @Test
  void 철회된_사무소의_직접_결제는_청구서를_만들거나_바꾸기_전에_거절한다() {
    Ready retry = retryDue(-10);
    Ready first =
        ready(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)), true, true);
    register(first);
    open(first);
    assertThat(subscriptionCurrent.current(retry.owner().principal()).canRetryPayment()).isTrue();
    revoke(retry);
    revoke(first);
    List<Map<String, Object>> before = allInvoices();
    assertThat(subscriptionCurrent.current(retry.owner().principal()).canRetryPayment()).isFalse();

    assertRefused(() -> payments.retryPayment(retry.owner().principal()));
    assertRefused(() -> payments.firstPayment(first.owner().principal(), null));

    assertThat(allInvoices()).isEqualTo(before);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 점검이_대상을_읽은_뒤_사람이_닫은_경보는_다시_만들지_않는다() {
    Ready first = renewalDue(20);
    Ready second = renewalDue(20);
    revoke(first);
    revoke(second);
    jdbcTemplate.update("DELETE FROM incident_log");
    AtomicBoolean closed = new AtomicBoolean();
    List<MailMessage> mails = new ArrayList<>();
    ReconciliationAlertService mailing =
        alertsMailing(
            mail -> {
              mails.add(mail);
              if (closed.compareAndSet(false, true)) {
                jdbcTemplate.update(
                    "INSERT INTO incident_log (title, affected_services, status, detected_at,"
                        + " closed_at, summary) VALUES (?, '결제', 'CLOSED', now(), now(), '처리함')",
                    revocationTitle(second).replace("%", "[대사경보] "));
              }
            });

    mailing.scan(Instant.now());

    assertThat(closed).isTrue();
    assertThat(revocationMails(mails, first)).hasSize(1);
    assertThat(revocationMails(mails, second)).isEmpty();
    assertThat(revocationIncidents(second, "DETECTED")).isZero();
    assertThat(revocationIncidents(second, "CLOSED")).isEqualTo(1);
  }

  @Test
  void 결제_시도를_만든_뒤_구독이_끝나거나_정지되면_인증과_상관없이_보내지_않는다() {
    Ready ended = retryDue(-2);
    beforeFinalCheck(ended, () -> stopSubscription(ended, "ENDED"));
    jobs.runRetries(Instant.now());
    assertNothingSentTo(ended, "ENDED");

    Ready endedAndRevoked = retryDue(-2);
    beforeFinalCheck(
        endedAndRevoked,
        () -> {
          stopSubscription(endedAndRevoked, "ENDED");
          revoke(endedAndRevoked);
        });
    jobs.runRetries(Instant.now());
    assertNothingSentTo(endedAndRevoked, "ENDED");

    Ready suspended = retryDue(-2);
    beforeFinalCheck(suspended, () -> stopSubscription(suspended, "SUSPENDED"));
    jobs.runRetries(Instant.now());
    assertNothingSentTo(suspended, "SUSPENDED");
  }

  @Test
  void 최종_확인을_지나_나간_결제는_철회를_막지_않고_경보에_진행_중이라고_남는다() {
    Ready idle = renewalDue(20);
    revoke(idle);
    assertThat(revocationSummary(idle)).doesNotContain("진행 중 결제 있음");

    Ready ready = renewalDue(-1);
    paymentGateway.delayCharges(6_000);
    CompletableFuture<Void> running =
        CompletableFuture.runAsync(() -> jobs.runRenewals(Instant.now()));
    try {
      await(() -> !paymentGateway.charges().isEmpty() || running.isDone());

      revoke(ready);

      assertThat(running).isNotDone();
      assertThat(revocationSummary(ready)).contains("진행 중 결제 있음");
    } finally {
      running.join();
    }
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(invoiceStatus(ready)).isEqualTo("PAID");
    List<MailMessage> mails = new ArrayList<>();
    alertsMailing(mails::add).scan(Instant.now());
    assertThat(revocationMails(mails, ready))
        .singleElement()
        .satisfies(mail -> assertThat(mail.body()).contains("진행 중 결제 있음"));
  }

  @Test
  void 결과를_모르는_결제가_있는_사무소를_철회하면_경보에_진행_중이라고_남는다() {
    Ready ready = renewalDue(-1);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runRenewals(Instant.now());
    assertThat(invoiceStatus(ready)).isEqualTo("VERIFYING");

    revoke(ready);

    assertThat(revocationSummary(ready)).contains("진행 중 결제 있음");
  }

  @Test
  void 옛_서버가_직접_처리_경보를_닫아도_다음_점검이_다시_열고_메일도_다시_보낸다() {
    Ready ready = renewalDue(20);
    revoke(ready);
    List<MailMessage> mails = new ArrayList<>();
    ReconciliationAlertService mailing = alertsMailing(mails::add);
    mailing.scan(Instant.now());
    mailing.scan(Instant.now());
    assertThat(revocationMails(mails, ready)).hasSize(1);

    jdbcTemplate.update(
        "UPDATE incident_log SET status = 'RECOVERED', recovered_at = now(),"
            + " summary = coalesce(summary, '') || ' | 자동 해제: 조건이 사라짐' WHERE title LIKE ?",
        revocationTitle(ready));
    mailing.scan(Instant.now());
    mailing.scan(Instant.now());

    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
    assertThat(revocationMails(mails, ready)).hasSize(2);

    jdbcTemplate.update(
        "UPDATE incident_log SET status = 'RECOVERED', recovered_at = now()"
            + " WHERE status = 'DETECTED' AND title LIKE ?",
        revocationTitle(ready));
    mailing.scan(Instant.now());

    assertThat(revocationIncidents(ready, "DETECTED")).isZero();
    assertThat(revocationMails(mails, ready)).hasSize(2);
  }

  @Test
  void 경보_점검_중에_인증을_취소해도_새_직접_처리_경보를_닫지_않는다() {
    Ready first = renewalDue(20);
    Ready second = renewalDue(20);
    revoke(first);
    AtomicBoolean revoked = new AtomicBoolean();
    List<MailMessage> mails = new ArrayList<>();
    ReconciliationAlertService mailing =
        alertsMailing(
            mail -> {
              mails.add(mail);
              if (revoked.compareAndSet(false, true)) {
                CompletableFuture.runAsync(() -> revoke(second)).join();
              }
            });

    mailing.scan(Instant.now());

    assertThat(revoked).isTrue();
    assertThat(revocationIncidents(second, "DETECTED")).isEqualTo(1);
    assertThat(revocationIncidents(second, "RECOVERED")).isZero();
    mailing.scan(Instant.now());
    assertThat(revocationMails(mails, second)).hasSize(1);
  }

  @Test
  void 인증이_취소된_동안_갱신_보류를_해소하면_절차만_끝내고_미납_전환과_실패_안내를_하지_않는다() {
    Ready renewal = renewalDue(-1);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runRenewals(Instant.now());
    revoke(renewal);

    assertReleasedWithoutChange(renewal, "ACTIVE");
  }

  @Test
  void 인증이_취소된_동안_첫_결제_보류를_해소하면_절차만_끝내고_체험을_끝내지_않는다() {
    live(true);
    Ready trial = trialDue(trialEvent());
    stopRightAfterSending(trial);
    assertThatThrownBy(() -> jobs.runFirstCharges(Instant.now()))
        .isInstanceOf(AssertionError.class)
        .hasMessage("프로세스 중단");
    assertThat(status(trial)).isEqualTo("TRIAL");
    revoke(trial);

    assertReleasedWithoutChange(trial, "TRIAL");
  }

  @Test
  void 인증_취소는_미납_처리와_같은_구독_잠금을_먼저_기다린다() {
    Ready ready = renewalDue(20);
    String lock = "billing:subscription:" + ready.subscriptionId();
    CompletableFuture<Void> revoking =
        transactionTemplate.execute(
            tx -> {
              locks.lockForTransaction(lock);
              CompletableFuture<Void> started = CompletableFuture.runAsync(() -> revoke(ready));
              await(() -> started.isDone() || waiters(lock) > 0);
              assertThat(started).isNotDone();
              jdbcTemplate.queryForList(
                  "SELECT id FROM office_registration WHERE resulting_office_id = ?"
                      + " FOR UPDATE NOWAIT",
                  officeId(ready));
              return started;
            });

    revoking.join();

    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
  }

  @Test
  void 다음_재시도_예정일_전에_다시_승인되면_예정대로_재시도하고_지난_예정일은_청구하지_않는다() {
    Ready beforeRetry = retryDue(-5);
    Ready afterRetry = retryDue(-5);
    revoke(beforeRetry);
    revokedAt(beforeRetry, daysFromNow(-4));
    approveAgain(beforeRetry, daysFromNow(-2));
    revoke(afterRetry);
    revokedAt(afterRetry, daysFromNow(-4));
    approveAgain(afterRetry, Instant.now());

    jobs.runRetries(Instant.now());

    assertThat(attempts(beforeRetry)).isEqualTo(1);
    assertThat(status(beforeRetry)).isEqualTo("ACTIVE");
    assertUntouched(afterRetry, "PAST_DUE_GRACE");
    alerts.scan(Instant.now());
    assertThat(openIncidents(beforeRetry)).isZero();
    assertThat(openIncidents(afterRetry)).isEqualTo(1);
  }

  @Test
  void 청구일_전에_다시_승인된_사무소는_원래대로_한_번_청구한다() {
    Ready ready = renewalDue(-1);
    revoke(ready);
    revokedAt(ready, daysFromNow(-10));
    approveAgain(ready, daysFromNow(-5));

    jobs.runRenewals(Instant.now());
    jobs.runRenewals(Instant.now());

    assertThat(attempts(ready)).isEqualTo(1);
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isZero();
  }

  @Test
  void 청구일이_여러_번_지난_뒤_다시_승인되면_밀린_기간을_청구하지_않고_경보로_둔다() {
    Ready ready = renewalDue(-70);
    revoke(ready);
    revokedAt(ready, daysFromNow(-75));
    approveAgain(ready, daysFromNow(-1));

    for (int run = 0; run < 3; run++) {
      jobs.runAll(Instant.now());
    }

    assertUntouched(ready, "ACTIVE");
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isEqualTo(1);
  }

  @Test
  void 해지를_예약한_사무소는_인증이_취소돼도_청구_없이_해지_시각에_끝나고_경보가_닫힌다() {
    Ready ready = renewalDue(-1);
    revoke(ready);
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isEqualTo(1);
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        ready.subscriptionId(),
        Timestamp.from(daysFromNow(-20)),
        Timestamp.from(daysFromNow(-1)),
        ready.owner().membership().getId());

    jobs.runRenewals(Instant.now());

    assertUntouched(ready, "ENDED");
    alerts.scan(Instant.now());
    assertThat(openIncidents(ready)).isZero();
  }

  @Test
  void 해지한_뒤_다시_결제한_사무소는_인증이_취소되면_옛_해지로_끝내지도_청구하지도_않는다() {
    Ready ready = renewalDue(-1);
    long paid =
        fixtures
            .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
            .period(daysFromNow(-31), daysFromNow(-1))
            .insert();
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        ready.subscriptionId(),
        Timestamp.from(daysFromNow(-40)),
        Timestamp.from(daysFromNow(-40)),
        ready.owner().membership().getId());
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, pg_order_id, idempotency_key, result, attempted_at,"
            + " resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, ?,"
            + " CAST(gen_random_uuid() AS text), 'SUCCESS', ?, ?)",
        paid,
        "AGAIN-" + paid,
        Timestamp.from(daysFromNow(-31)),
        Timestamp.from(daysFromNow(-31)));
    revoke(ready);

    jobs.runRenewals(Instant.now());

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(attempts(ready)).isEqualTo(1);
    assertThat(invoices(ready)).isEqualTo(1);
    assertThat(jobRuns("renewal:" + ready.subscriptionId())).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 신청_기록이_없는_사무소는_그대로_청구하고_내부_시험_사무소는_이_경보의_대상이_아니다() {
    Ready unregistered = activeDue(-1);
    open(unregistered);
    Ready internal = renewalDue(-1);
    classifyAsInternalTest(internal);
    revoke(internal);

    jobs.runRenewals(Instant.now());

    assertThat(attempts(unregistered)).isEqualTo(1);
    assertUntouched(internal, "ACTIVE");
    alerts.scan(Instant.now());
    assertThat(openIncidents(internal)).isZero();
  }

  @Test
  void 인증을_취소하면_청구일과_상관없이_바로_직접_처리_경보를_한_번_남긴다() {
    Ready ready = renewalDue(20);

    revoke(ready);

    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
    String summary =
        jdbcTemplate.queryForObject(
            "SELECT summary FROM incident_log WHERE title LIKE ?",
            String.class,
            revocationTitle(ready));
    assertThat(summary)
        .contains("사무소 " + officeId(ready) + " 구독 상태 ACTIVE")
        .doesNotContain(ready.owner().office().getName());
    assertThatThrownBy(() -> revoke(ready)).isInstanceOf(BusinessException.class);
    alerts.scan(Instant.now());
    alerts.scan(Instant.now());
    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
    assertThat(revocationMails(ready)).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE incident_log SET status = 'CLOSED', closed_at = now() WHERE title LIKE ?",
        revocationTitle(ready));
    alerts.scan(Instant.now());
    assertThat(revocationIncidents(ready, "DETECTED")).isZero();

    approveAgain(ready, Instant.now());
    revoke(ready);
    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
    approveAgain(ready, Instant.now());
    alerts.scan(Instant.now());
    assertThat(revocationIncidents(ready, "DETECTED")).isZero();
    assertThat(revocationIncidents(ready, "RECOVERED")).isEqualTo(1);
  }

  @Test
  void 직접_처리_경보를_저장하지_못해도_취소와_청구_차단은_되고_다음_점검이_경보를_만든다() {
    Ready ready = renewalDue(-1);
    jdbcTemplate.execute(
        "ALTER TABLE incident_log ADD CONSTRAINT refuse_revocation_alert"
            + " CHECK (title NOT LIKE '%OFFICE_REVOKED_HANDLING_REQUIRED%') NOT VALID");
    try {
      revoke(ready);
      jobs.runRenewals(Instant.now());
    } finally {
      jdbcTemplate.execute("ALTER TABLE incident_log DROP CONSTRAINT refuse_revocation_alert");
    }

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_registration WHERE id = ?",
                String.class,
                registrationId(ready)))
        .isEqualTo("REVOKED");
    assertUntouched(ready, "ACTIVE");
    assertThat(revocationIncidents(ready, "DETECTED")).isZero();
    alerts.scan(Instant.now());
    assertThat(revocationIncidents(ready, "DETECTED")).isEqualTo(1);
  }

  @Test
  void 구독이_끝난_사무소와_내부_시험_사무소의_인증_취소에는_직접_처리_경보를_남기지_않는다() {
    Ready ended = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-2)), false, false);
    register(ended);
    Ready internal = renewalDue(20);
    classifyAsInternalTest(internal);

    revoke(ended);
    revoke(internal);

    alerts.scan(Instant.now());
    assertThat(revocationIncidents(ended, "DETECTED")).isZero();
    assertThat(revocationIncidents(internal, "DETECTED")).isZero();
  }

  @Test
  void 정리_설정이_꺼져_있으면_취소해도_구독과_환불을_건드리지_않고_재승인도_열리지_않는다() {
    Ready ready = renewalDue(20);
    fixtures
        .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
        .period(daysFromNow(-10), daysFromNow(20))
        .insert();

    revocations.revoke(
        fixtures.creatorOperator(), officeId(ready), new OpsOfficeRevokeRequest("시험"));
    jobs.runAll(Instant.now());

    assertThat(status(ready)).isEqualTo("ACTIVE");
    assertThat(number("SELECT count(*) FROM refund_request WHERE office_id = ?", officeId(ready)))
        .isZero();
    alerts.scan(Instant.now());
    assertThat(
            number(
                "SELECT count(*) FROM incident_log WHERE title LIKE ?",
                "%OFFICE_REVOKED_DECISION_NEEDED:office:" + officeId(ready)))
        .isZero();
    assertThatThrownBy(
            () ->
                revocations.reapprove(
                    fixtures.creatorOperator(),
                    officeId(ready),
                    new OpsOfficeReapproveRequest("시험")))
        .isInstanceOfSatisfying(
            BusinessException.class,
            failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));
    assertThat(accessContext.judge(ready.owner().user().getId()).accessCondition())
        .isEqualTo(AccessCondition.AUTH_REVOKED);
  }

  private void beforeFinalCheck(Ready ready, Runnable action) {
    AtomicBoolean done = new AtomicBoolean();
    doAnswer(
            call -> {
              if (attempts(ready) == 1 && done.compareAndSet(false, true)) {
                CompletableFuture.runAsync(action).join();
              }
              return call.callRealMethod();
            })
        .when(locks)
        .lockForTransaction("billing:subscription:" + ready.subscriptionId());
  }

  private AtomicBoolean revokeAtFinalCheckWithoutClosing(Ready ready) {
    AtomicBoolean closingFails = new AtomicBoolean(true);
    Thread sender = Thread.currentThread();
    AtomicInteger calls = new AtomicInteger();
    doAnswer(
            call -> {
              if (Thread.currentThread() == sender && attempts(ready) == 1) {
                int order = calls.incrementAndGet();
                if (order == 1) {
                  CompletableFuture.runAsync(() -> revoke(ready)).join();
                } else if (closingFails.get()) {
                  throw new IllegalStateException("시험 오류");
                }
              }
              return call.callRealMethod();
            })
        .when(locks)
        .lockForTransaction("billing:subscription:" + ready.subscriptionId());
    return closingFails;
  }

  private void stopRightAfterSending(Ready ready) {
    Thread sender = Thread.currentThread();
    AtomicBoolean stopped = new AtomicBoolean();
    doAnswer(
            call -> {
              if (Thread.currentThread() == sender
                  && !paymentGateway.charges().isEmpty()
                  && stopped.compareAndSet(false, true)) {
                throw new AssertionError("프로세스 중단");
              }
              return call.callRealMethod();
            })
        .when(locks)
        .lockForTransaction("billing:subscription:" + ready.subscriptionId());
  }

  private AtomicInteger losePaymentMethodThen(Ready ready, Runnable action) {
    Thread sender = Thread.currentThread();
    AtomicInteger calls = new AtomicInteger();
    doAnswer(
            call -> {
              if (Thread.currentThread() == sender && invoices(ready) == 1) {
                int order = calls.incrementAndGet();
                if (order == 1) {
                  CompletableFuture.runAsync(() -> forgetCardProvenance(ready)).join();
                } else if (order == 2) {
                  CompletableFuture.runAsync(action).join();
                }
              }
              return call.callRealMethod();
            })
        .when(locks)
        .lockForTransaction("billing:subscription:" + ready.subscriptionId());
    return calls;
  }

  private void forgetCardProvenance(Ready ready) {
    jdbcTemplate.execute("ALTER TABLE billing_customer DISABLE TRIGGER USER");
    try {
      jdbcTemplate.update(
          "UPDATE billing_customer SET billing_key_pg_environment = 'UNKNOWN',"
              + " billing_key_pg_merchant_id = NULL, billing_key_pg_credential_ref = NULL"
              + " WHERE office_id = ?",
          officeId(ready));
    } finally {
      jdbcTemplate.execute("ALTER TABLE billing_customer ENABLE TRIGGER USER");
    }
  }

  private Ready returningPayment() {
    Ready ready = retryDue(-2);
    stopSubscription(ready, "ENDED");
    fixtures.consent(
        ready.subscriptionId(),
        ready.owner().user().getId(),
        officeId(ready),
        39_900,
        3_627,
        39_900);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payments.retryPayment(ready.owner().principal());
    return ready;
  }

  private long trialEvent() {
    return fixtures.trialEvent(
        "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
  }

  private static void assertRefused(ThrowingCallable payment) {
    assertThatThrownBy(payment)
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FEATURE_NOT_OPEN));
  }

  private String lastAttempt(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT a.result || ' ' || a.failure_reason FROM billing_charge_attempt a"
            + " JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.office_id = ?"
            + " ORDER BY a.id DESC LIMIT 1",
        String.class,
        officeId(ready));
  }

  private String orderOf(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT a.pg_order_id FROM billing_charge_attempt a"
            + " JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.office_id = ?"
            + " ORDER BY a.id DESC LIMIT 1",
        String.class,
        officeId(ready));
  }

  private Instant nextRetryAt(Ready ready) {
    Timestamp at =
        jdbcTemplate.queryForObject(
            "SELECT next_retry_at FROM billing_invoice WHERE id = ?",
            Timestamp.class,
            invoiceOf(ready));
    return at == null ? null : at.toInstant();
  }

  private List<Map<String, Object>> allInvoices() {
    return jdbcTemplate.queryForList(
        "SELECT id, status, amount, next_retry_at FROM billing_invoice ORDER BY id");
  }

  private long incidentsOfInvoice(long invoice) {
    return number("SELECT count(*) FROM incident_log WHERE title LIKE ?", "%:invoice:" + invoice);
  }

  private void age(Ready ready) {
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = ? WHERE invoice_id = ?",
        Timestamp.from(Instant.now().minus(Duration.ofHours(2))),
        invoiceOf(ready));
  }

  private void assertNothingSentTo(Ready ready, String status) {
    assertThat(attempts(ready)).isEqualTo(1);
    assertThat(
            paymentGateway.charges().stream()
                .filter(sent -> sent.orderId().startsWith("SAIRO-" + invoiceOf(ready) + "-")))
        .isEmpty();
    assertThat(status(ready)).isEqualTo(status);
    assertThat(paymentNotices(ready)).isZero();
  }

  private void stopSubscription(Ready ready, String status) {
    jdbcTemplate.update(
        "UPDATE subscription SET status = ?, ended_at = ?, suspended_at = ? WHERE id = ?",
        status,
        "ENDED".equals(status) ? Timestamp.from(Instant.now()) : null,
        "SUSPENDED".equals(status) ? Timestamp.from(Instant.now()) : null,
        ready.subscriptionId());
  }

  private void assertReleasedWithoutChange(Ready ready, String status) {
    assertThat(attempts(ready)).isEqualTo(1);
    assertThat(paymentGateway.charges()).hasSize(1);
    paymentGateway.forgetOrder(orderOf(ready));
    long noticesBefore = paymentNotices(ready);
    age(ready);
    charges.recoverStaleProcessing(Instant.now());
    assertThat(invoiceStatus(ready)).isEqualTo("VERIFYING");
    assertThat(heldOrders.onSubscription(ready.subscriptionId())).isTrue();

    release(ready);

    assertThat(heldOrders.onSubscription(ready.subscriptionId())).isFalse();
    assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
    assertThat(status(ready)).isEqualTo(status);
    assertThat(paymentNotices(ready)).isEqualTo(noticesBefore);
    jobs.runAll(Instant.now());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(attempts(ready)).isEqualTo(1);
    assertThat(status(ready)).isEqualTo(status);
  }

  private void release(Ready ready) {
    HeldChargeOrders.Order order =
        heldOrders.all().stream()
            .filter(held -> held.subscriptionId() == ready.subscriptionId())
            .findFirst()
            .orElseThrow();
    long operator = fixtures.approverOperator();
    jdbcTemplate.update(
        "INSERT INTO operator_role_assignment (operator_account_id, role) VALUES (?, 'BILLING')",
        operator);
    opsBilling.resolve(
        operator,
        order.entryId(),
        new ReconciliationResolveRequest("승인 여부를 알 수 없었음", "결제대행사 거래 조회 확인", null));
  }

  private static void await(BooleanSupplier condition) {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  private long waiters(String lock) {
    return number(
        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted"
            + " AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
        lock);
  }

  private ReconciliationAlertService alertsMailing(Consumer<MailMessage> receiver) {
    return new ReconciliationAlertService(
        jdbcClient, jobRuns, gatewayRouter, receiver::accept, "ops@example.invalid");
  }

  private static List<MailMessage> revocationMails(List<MailMessage> mails, Ready ready) {
    return mails.stream()
        .filter(mail -> mail.subject().contains("OFFICE_REVOKED_HANDLING_REQUIRED"))
        .filter(mail -> mail.body().contains("대상: office:" + officeId(ready) + "\n"))
        .toList();
  }

  private String revocationSummary(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT summary FROM incident_log WHERE title LIKE ?",
        String.class,
        revocationTitle(ready));
  }

  private String invoiceStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceOf(ready));
  }

  private void classifyAsInternalTest(Ready ready) {
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'CLASSIFY', ?, '시험')",
        officeId(ready),
        fixtures.creatorOperator());
  }

  private static String revocationTitle(Ready ready) {
    return "%OFFICE_REVOKED_HANDLING_REQUIRED:office:" + officeId(ready);
  }

  private long revocationIncidents(Ready ready, String status) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM incident_log WHERE title LIKE ? AND status = ?",
        Long.class,
        revocationTitle(ready),
        status);
  }

  private long revocationMails(Ready ready) {
    return number(
        "SELECT count(*) FROM system_job_run WHERE status = 'SUCCESS' AND"
            + " starts_with(idempotency_key, ?)",
        "recon-alert:OFFICE_REVOKED_HANDLING_REQUIRED:office:" + officeId(ready) + ":");
  }

  private void live(boolean publicLive) {
    ReflectionTestUtils.setField(guard, "liveKey", true);
    ReflectionTestUtils.setField(
        guard,
        "billingProperties",
        new BillingProperties(1000, Duration.ofMinutes(15), true, "", "", List.of()));
    ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of());
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", publicLive);
  }

  private Ready activeDue(long dueInDays) {
    Instant due = daysFromNow(dueInDays);
    return ready(
        seed -> seed.status("ACTIVE").period(BillingPeriods.boundary(due, -1), due), true, true);
  }

  private Ready renewalDue(long dueInDays) {
    Ready ready = activeDue(dueInDays);
    register(ready);
    open(ready);
    return ready;
  }

  private Ready retryDue(long unpaidSinceDays) {
    Instant due = daysFromNow(unpaidSinceDays);
    Ready ready =
        ready(
            seed ->
                seed.status("PAST_DUE_GRACE")
                    .period(daysFromNow(unpaidSinceDays - 30), due)
                    .pastDueSince(due),
            true,
            true);
    register(ready);
    open(ready);
    long invoice =
        fixtures
            .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
            .amount(39_900)
            .status("FAILED")
            .period(due, daysFromNow(unpaidSinceDays + 30))
            .insert();
    jdbcTemplate.update(
        "UPDATE billing_invoice SET next_retry_at = ? WHERE id = ?",
        Timestamp.from(daysFromNow(-1)),
        invoice);
    return ready;
  }

  private Ready trialDue(long event) {
    Ready ready =
        ready(
            seed -> seed.status("TRIAL").trial(event, daysFromNow(-61), daysFromNow(-1)),
            true,
            true);
    register(ready);
    return ready;
  }

  private Ready prePaymentExpired() {
    Ready ready =
        ready(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-40)), false, false);
    register(ready);
    return ready;
  }

  private void register(Ready ready) {
    long registration =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation, reviewed_at,"
                + " resulting_office_id) VALUES (?, 'APPROVED', 'INDIVIDUAL', '합성', ?, ?, '합성',"
                + " '합성', '00000000000', '합성', '대표', ?, ?) RETURNING id",
            Long.class,
            ready.owner().user().getId(),
            "UNAPPROVED-" + officeId(ready),
            "%010d".formatted(officeId(ready)),
            Timestamp.from(daysFromNow(-120)),
            officeId(ready));
    history(registration, "PENDING_REVIEW", "APPROVED", daysFromNow(-120));
  }

  private void revoke(Ready ready) {
    registrations.revokeOffice(
        fixtures.creatorOperator(), officeId(ready), new OpsOfficeRevokeRequest("시험"));
  }

  private void revokedAt(Ready ready, Instant at) {
    jdbcTemplate.update(
        "UPDATE office_registration_status_history SET created_at = ? WHERE to_status = 'REVOKED'"
            + " AND registration_id = ?",
        Timestamp.from(at),
        registrationId(ready));
  }

  private void approveAgain(Ready ready, Instant at) {
    jdbcTemplate.update(
        "UPDATE office_registration SET status = 'APPROVED', revoked_at = NULL,"
            + " revocation_reason = NULL WHERE id = ?",
        registrationId(ready));
    history(registrationId(ready), "REVOKED", "APPROVED", at);
  }

  private void history(long registration, String from, String to, Instant at) {
    jdbcTemplate.update(
        "INSERT INTO office_registration_status_history (registration_id, from_status, to_status,"
            + " changed_by_type, changed_by_operator_id, reason, created_at)"
            + " VALUES (?, ?, ?, 'OPERATOR', ?, '시험', ?)",
        registration,
        from,
        to,
        fixtures.creatorOperator(),
        Timestamp.from(at));
  }

  private long registrationId(Ready ready) {
    return number(
        "SELECT id FROM office_registration WHERE resulting_office_id = ?", officeId(ready));
  }

  private void open(Ready ready) {
    jdbcTemplate.update(
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'OPEN', ?, '시험')",
        officeId(ready),
        fixtures.creatorOperator());
  }

  private boolean rerunRenewal(Ready ready) {
    long due =
        jdbcTemplate
            .queryForObject(
                "SELECT current_period_end FROM subscription WHERE id = ?",
                Timestamp.class,
                ready.subscriptionId())
            .toInstant()
            .getEpochSecond();
    return jobs.rerunWork(
            "billing-renewal", "renewal:" + ready.subscriptionId() + ":" + due, Instant.now())
        .isPresent();
  }

  private void assertUntouched(Ready ready, String status) {
    assertThat(attempts(ready)).isZero();
    assertThat(status(ready)).isEqualTo(status);
    assertThat(paymentNotices(ready)).isZero();
  }

  private long attempts(Ready ready) {
    return number(
        "SELECT count(*) FROM billing_charge_attempt a JOIN billing_invoice i"
            + " ON i.id = a.invoice_id WHERE i.office_id = ?",
        officeId(ready));
  }

  private long invoices(Ready ready) {
    return number("SELECT count(*) FROM billing_invoice WHERE office_id = ?", officeId(ready));
  }

  private long invoiceOf(Ready ready) {
    return number(
        "SELECT id FROM billing_invoice WHERE office_id = ? ORDER BY id DESC LIMIT 1",
        officeId(ready));
  }

  private long paymentNotices(Ready ready) {
    return number(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ? AND notification_type ="
            + " 'PAYMENT'",
        ready.owner().user().getId());
  }

  private long jobRuns(String prefix) {
    return number(
        "SELECT count(*) FROM system_job_run WHERE starts_with(idempotency_key, ?)", prefix);
  }

  private long openIncidents(Ready ready) {
    return number(
        "SELECT count(*) FROM incident_log WHERE status = 'DETECTED' AND title LIKE ?",
        "%OFFICE_NOT_APPROVED_CHARGE_STOPPED:subscription:" + ready.subscriptionId());
  }

  private String status(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private static long officeId(Ready ready) {
    return ready.owner().office().getId();
  }

  private long number(String sql, Object argument) {
    return jdbcTemplate.queryForObject(sql, Long.class, argument);
  }
}
