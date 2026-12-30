package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.ops.dto.request.OpsOfficeReapproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.service.OfficeRevocationService;
import com.sairo.be.domain.ops.service.OperatorRegistrationReviewService;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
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
  void 결제_시도를_만든_뒤_보내기_직전에_인증이_취소되면_보내지_않는다() {
    Ready ready = renewalDue(-1);
    beforeFinalCheck(ready, () -> revoke(ready));

    jobs.runRenewals(Instant.now());

    assertNothingSentTo(ready, "ACTIVE");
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
    await(() -> !paymentGateway.charges().isEmpty() || running.isDone());

    revoke(ready);

    assertThat(running).isNotDone();
    assertThat(revocationSummary(ready)).contains("진행 중 결제 있음");
    running.join();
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
  void 인증이_취소된_동안_보류를_해소하면_절차만_끝내고_미납_전환과_실패_안내를_하지_않는다() {
    live(true);
    long event =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
    Ready renewal = renewalDue(-1);
    Ready trial = trialDue(event);
    beforeFinalCheck(renewal, () -> revoke(renewal));
    jobs.runRenewals(Instant.now());
    beforeFinalCheck(trial, () -> revoke(trial));
    jobs.runFirstCharges(Instant.now());
    assertThat(paymentGateway.charges()).isEmpty();

    for (Ready ready : List.of(renewal, trial)) {
      jdbcTemplate.update(
          "UPDATE billing_charge_attempt SET attempted_at = ? WHERE invoice_id = ?",
          Timestamp.from(Instant.now().minus(Duration.ofHours(2))),
          invoiceOf(ready));
      charges.recoverStaleProcessing(Instant.now());
      release(ready);
      assertThat(heldOrders.onSubscription(ready.subscriptionId())).isFalse();
      assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
      assertThat(paymentNotices(ready)).isZero();
    }
    assertThat(status(renewal)).isEqualTo("ACTIVE");
    assertThat(status(trial)).isEqualTo("TRIAL");
    jobs.runAll(Instant.now());
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(status(renewal)).isEqualTo("ACTIVE");
    assertThat(status(trial)).isEqualTo("TRIAL");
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

  private void release(Ready ready) {
    HeldChargeOrders.Order order =
        heldOrders.all().stream()
            .filter(held -> held.subscriptionId() == ready.subscriptionId())
            .findFirst()
            .orElseThrow();
    charges.requireReleasable(order);
    transactionTemplate.executeWithoutResult(
        tx -> charges.release(order, heldOrders.openEntryIds(order.orderId())));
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
    return ready(
        seed -> seed.status("ACTIVE").period(daysFromNow(dueInDays - 30), daysFromNow(dueInDays)),
        true,
        true);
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
    return number("SELECT id FROM billing_invoice WHERE office_id = ?", officeId(ready));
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
