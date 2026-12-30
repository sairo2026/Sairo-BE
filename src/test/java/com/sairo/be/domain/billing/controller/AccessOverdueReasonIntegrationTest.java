package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AccessJudgement;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class AccessOverdueReasonIntegrationTest extends PaymentTestBase {

  @Autowired private BillingJobService jobs;
  @Autowired private DirectPaymentService payments;
  @Autowired private AccessContextService access;
  @Autowired private TransactionTemplate transactionTemplate;
  @MockitoSpyBean private BillingQueryRepository queries;

  @Test
  void 청구서_없이_제한된_구독은_미납이라고_하지_않는다() throws Exception {
    Ready ready = renewalDue(false);

    jobs.runRenewals(Instant.now());
    jobs.runDelinquency(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("PAST_DUE_RESTRICTED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM billing_invoice", Long.class))
        .isZero();
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());
  }

  @Test
  void 결제가_거절돼_제한되면_대표에게만_미납이라고_하고_다시_결제한_결과를_모르면_말하지_않는다() throws Exception {
    Ready ready = renewalDue(true);
    paymentGateway.respondWith(PaymentStatus.FAILED);
    jobs.runRenewals(Instant.now());
    assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
    TestData.Staff agent = memberIn(ready.owner(), OfficeMembershipRole.AGENT);
    jobs.runDelinquency(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("PAST_DUE_RESTRICTED");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").value("UNPAID"));
    context(agent)
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());

    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runRetries(Instant.now());

    assertThat(invoiceStatus(ready)).isEqualTo("VERIFYING");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());
  }

  @Test
  void 체험이_끝나고_첫_결제가_거절되면_반환_기간에도_미납을_먼저_알린다() throws Exception {
    Ready ready = trialDue();
    paymentGateway.respondWith(PaymentStatus.FAILED);

    jobs.runFirstCharges(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("ENDED");
    assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").value("UNPAID"))
        .andExpect(jsonPath("$.returnPeriodEndsAt").isNotEmpty());
  }

  @Test
  void 체험이_끝나고_첫_결제의_결과를_모르면_까닭을_말하지_않는다() throws Exception {
    Ready ready = trialDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);

    jobs.runFirstCharges(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("ENDED");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist())
        .andExpect(jsonPath("$.returnPeriodEndsAt").isNotEmpty());
  }

  @Test
  void 청구서를_조회하지_못해도_로그인과_접근_상태는_그대로_알리고_까닭만_비운다() throws Exception {
    Ready ready = trialDue();
    paymentGateway.respondWith(PaymentStatus.FAILED);
    jobs.runFirstCharges(Instant.now());
    Cookie cookie = cookieOf(ready.owner());

    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("LOCK TABLE billing_invoice IN ACCESS EXCLUSIVE MODE");
          CompletableFuture.runAsync(() -> assertAccessWithoutReason(ready, cookie))
              .orTimeout(20, TimeUnit.SECONDS)
              .join();
        });

    context(ready.owner()).andExpect(jsonPath("$.overdueReason").value("UNPAID"));
  }

  @Test
  void 판정한_뒤_다시_결제가_끝나면_구독이_끝났다고_하지_않는다() throws Exception {
    Ready ready = returning();
    context(ready.owner()).andExpect(jsonPath("$.overdueReason").value("SUBSCRIPTION_ENDED"));
    AtomicBoolean paid = new AtomicBoolean();
    doAnswer(
            call -> {
              if (paid.compareAndSet(false, true)) {
                CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()))
                    .join();
              }
              return call.callRealMethod();
            })
        .when(queries)
        .overdueState(anyLong(), any());

    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());

    assertThat(paid).isTrue();
    assertThat(subscriptionStatus(ready)).isEqualTo("ACTIVE");
    context(ready.owner()).andExpect(jsonPath("$.accessCondition").value("ACTIVE"));
  }

  @Test
  void 다시_결제하는_동안에는_까닭을_말하지_않는다() throws Exception {
    Ready ready = returning();
    paymentGateway.delayCharges(5_000);
    CompletableFuture<Void> paying =
        CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()));
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (paymentGateway.charges().isEmpty() && !paying.isDone()) {
        assertThat(System.nanoTime()).isLessThan(deadline);
        Thread.sleep(20);
      }

      context(ready.owner())
          .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
          .andExpect(jsonPath("$.overdueReason").doesNotExist());
      assertThat(paying).isNotDone();
    } finally {
      paying.join();
    }
    context(ready.owner()).andExpect(jsonPath("$.accessCondition").value("ACTIVE"));
  }

  @Test
  void 구독과_상관없는_일회성_청구서는_까닭에_섞이지_않는다() throws Exception {
    Ready ready = returning();
    for (String status : List.of("VERIFYING", "UNBILLED")) {
      jdbcTemplate.update(
          "INSERT INTO billing_invoice (office_id, invoice_kind, billing_period_end, amount,"
              + " member_count_snapshot, unit_price_snapshot, vat_included_amount, price_version,"
              + " consent_amount_limit, consented_at, status, due_at, supply_amount, vat_amount,"
              + " vat_rate_bp_snapshot) VALUES (?, 'ONE_TIME', now(), 110000, 1, 110000, 110000,"
              + " '2026-12-STD', 110000, now(), ?, now() - interval '1 day', 100000, 10000, 1000)",
          ready.owner().office().getId(),
          status);
    }

    context(ready.owner()).andExpect(jsonPath("$.overdueReason").value("SUBSCRIPTION_ENDED"));
  }

  private void assertAccessWithoutReason(Ready ready, Cookie cookie) {
    try {
      mockMvc
          .perform(get("/api/auth/context").cookie(cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
          .andExpect(jsonPath("$.returnPeriodEndsAt").isNotEmpty())
          .andExpect(jsonPath("$.overdueReason").doesNotExist());
      AccessJudgement judgement = access.judge(ready.owner().user().getId());
      assertThat(judgement.accessCondition()).isEqualTo(AccessCondition.PAYMENT_OVERDUE);
      assertThat(judgement.overdueReason()).isNull();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private Ready returning() {
    return ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-2)), true, true);
  }

  private ResultActions context(TestData.Staff staff) throws Exception {
    return mockMvc
        .perform(get("/api/auth/context").cookie(cookieOf(staff)))
        .andExpect(status().isOk());
  }

  private Ready renewalDue(boolean consent) {
    return ready(
        seed -> seed.status("ACTIVE").period(daysFromNow(-41), daysFromNow(-11)), consent, true);
  }

  private Ready trialDue() {
    long event =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
    return ready(
        seed -> seed.status("TRIAL").trial(event, daysFromNow(-61), daysFromNow(-1)), true, true);
  }

  private String subscriptionStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private String invoiceStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE subscription_id = ?",
        String.class,
        ready.subscriptionId());
  }
}
