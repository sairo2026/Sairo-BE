package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.dto.request.ConfirmedRetryRequest;
import com.sairo.be.domain.billing.dto.response.SubscriptionCurrentResponse;
import com.sairo.be.domain.billing.service.BillingContextService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.PurchaseQuoteService;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

@IntegrationTest
@TestPropertySource(properties = "sairo.billing.overdue-reissue-enabled=true")
class OverdueReissueIntegrationTest extends PaymentTestBase {

  private static final String CONFIRMED = "/api/subscriptions/retry-payment/confirmed";
  private static final String CURRENT = "/api/subscriptions/current";

  @Autowired private BillingJobService jobs;
  @Autowired private DirectPaymentService payments;
  @Autowired private BillingContextService billingContext;
  @Autowired private PurchaseQuoteService quotes;
  @Autowired private SubscriptionCurrentService subscriptions;
  @Autowired private com.sairo.be.domain.billing.repository.SubscriptionRepository repository;

  @Test
  void 동의가_없어_청구서_없이_미납이_된_구독은_동의한_뒤_원래_기간으로_한_번만_결제한다() throws Exception {
    Instant end = daysFromNow(-2);
    Ready ready = overdueWithoutInvoice(end);

    var quote =
        quotes.quote(officeId(ready), repository.findById(ready.subscriptionId()).orElseThrow());
    assertThat(quote.periodStart()).isEqualTo(end);
    assertThat(quote.periodEnd()).isEqualTo(nextEnd(end));
    consent(ready);

    mockMvc
        .perform(getRequest(CURRENT).apply(cookieOf(ready.owner())))
        .andExpect(jsonPath("$.canRetryPayment").value(true))
        .andExpect(jsonPath("$.retryPeriod.invoiceId").value(nullValue()))
        .andExpect(jsonPath("$.retryPeriod.amount").value(39_900));
    var shown = subscriptions.current(ready.owner().principal()).retryPeriod();
    assertThat(shown.startsAt().toInstant()).isEqualTo(end);
    assertThat(shown.endsAt().toInstant()).isEqualTo(nextEnd(end));

    LocalDate startsOn = TimeRules.displayDate(end);
    assertError(confirm(ready, 39_901, startsOn), ErrorCode.QUOTE_SUPERSEDED);
    assertError(confirm(ready, 39_900, startsOn.plusDays(1)), ErrorCode.QUOTE_SUPERSEDED);
    assertThat(invoices(ready)).isEmpty();

    confirm(ready, 39_900, startsOn)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    assertError(confirm(ready, 39_900, startsOn), ErrorCode.INVALID_TRANSITION);

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(invoices(ready))
        .singleElement()
        .satisfies(
            invoice ->
                assertThat(invoice)
                    .containsEntry("status", "PAID")
                    .containsEntry("billing_period_start", Timestamp.from(end))
                    .containsEntry("billing_period_end", Timestamp.from(nextEnd(end))));
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT current_period_end, cycle_anchor_at FROM subscription WHERE id = ?",
                ready.subscriptionId()))
        .containsEntry("current_period_end", Timestamp.from(nextEnd(end)))
        .containsEntry("cycle_anchor_at", Timestamp.from(BillingPeriods.boundary(end, -1)));
  }

  @Test
  void 반환_기간에_청구서가_없으면_꺼져_있는_동안_금액만_비운다() throws Exception {
    Ready ready = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-3)), true, true);

    SubscriptionCurrentResponse on = shown(ready, true);
    SubscriptionCurrentResponse off = shown(ready, false);

    assertThat(off).usingRecursiveComparison().ignoringFields("retryPeriod").isEqualTo(on);
    for (SubscriptionCurrentResponse shown : List.of(on, off)) {
      assertThat(shown.canRetryPayment()).isTrue();
      assertThat(shown.retryPeriod().invoiceId()).isNull();
      assertThat(TimeRules.displayDate(shown.retryPeriod().startsAt().toInstant()))
          .isEqualTo(TimeRules.displayDate(Instant.now()));
      assertThat(shown.retryPeriod().nextChargeAt()).isEqualTo(shown.retryPeriod().endsAt());
    }
    assertThat(on.retryPeriod().amount()).isEqualTo(39_900);
    assertThat(off.retryPeriod().amount()).isNull();

    reissue(false);
    try {
      mockMvc
          .perform(getRequest(CURRENT).apply(cookieOf(ready.owner())))
          .andExpect(jsonPath("$.canRetryPayment").value(true))
          .andExpect(jsonPath("$.retryPeriod.invoiceId").value(nullValue()))
          .andExpect(jsonPath("$.retryPeriod.amount").value(nullValue()));
      assertError(
          confirm(ready, 39_900, TimeRules.displayDate(Instant.now())), ErrorCode.FEATURE_NOT_OPEN);
    } finally {
      reissue(true);
    }
    assertThat(invoices(ready)).isEmpty();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 청구서가_있는_미납은_켜거나_끄거나_똑같이_보인다() throws Exception {
    Instant end = daysFromNow(-2);
    Ready ready = overdueWithoutInvoice(end);
    consent(ready);
    SubscriptionCurrentResponse withoutInvoice = shown(ready, false);
    assertThat(withoutInvoice.canRetryPayment()).isFalse();
    assertThat(withoutInvoice.retryPeriod()).isNull();
    paymentGateway.respondWith(PaymentStatus.FAILED);
    assertError(confirm(ready, 39_900, TimeRules.displayDate(end)), ErrorCode.PAYMENT_FAILED);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);

    SubscriptionCurrentResponse on = shown(ready, true);
    SubscriptionCurrentResponse off = shown(ready, false);

    assertThat(off).isEqualTo(on);
    assertThat(off.canRetryPayment()).isTrue();
    assertThat(off.retryPeriod().invoiceId()).isNotNull();
    assertThat(off.retryPeriod().amount()).isEqualTo(39_900);
  }

  private SubscriptionCurrentResponse shown(Ready ready, boolean enabled) {
    reissue(enabled);
    try {
      return subscriptions.current(ready.owner().principal());
    } finally {
      reissue(true);
    }
  }

  private void reissue(boolean enabled) {
    ReflectionTestUtils.setField(billingContext, "overdueReissueEnabled", enabled);
  }

  @Test
  void 다시_만든_청구서가_거절되면_자동으로_다시_청구하지_않고_같은_청구서로만_결제한다() throws Exception {
    Instant end = daysFromNow(-8);
    Ready ready = overdueWithoutInvoice(end);
    consent(ready);
    paymentGateway.respondWith(PaymentStatus.FAILED);

    assertError(confirm(ready, 39_900, TimeRules.displayDate(end)), ErrorCode.PAYMENT_FAILED);

    assertThat(invoices(ready))
        .singleElement()
        .satisfies(
            invoice ->
                assertThat(invoice)
                    .containsEntry("status", "FAILED")
                    .containsEntry("next_retry_at", null));
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    jobs.runRetries(daysFromNow(8));
    assertThat(paymentGateway.charges()).hasSize(1);

    var shown = subscriptions.current(ready.owner().principal()).retryPeriod();
    assertThat(shown.invoiceId()).isNotNull();
    assertError(confirm(ready, 39_900, TimeRules.displayDate(end)), ErrorCode.INVALID_TRANSITION);
    payments.confirmedRetry(
        ready.owner().principal(), new ConfirmedRetryRequest(shown.invoiceId(), 39_900, null));

    assertThat(subscriptionStatus(ready)).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(invoices(ready)).hasSize(1);
  }

  @Test
  void 같은_미납을_동시에_결제해도_청구서와_청구는_하나다() {
    Instant end = daysFromNow(-2);
    Ready ready = overdueWithoutInvoice(end);
    consent(ready);
    var request = new ConfirmedRetryRequest(null, 39_900, TimeRules.displayDate(end));
    paymentGateway.delayCharges(1_000);

    List<CompletableFuture<Boolean>> paying =
        List.of(1, 2).stream()
            .map(
                n ->
                    CompletableFuture.supplyAsync(
                            () -> payments.confirmedRetry(ready.owner().principal(), request))
                        .handle((paid, refused) -> refused == null))
            .toList();

    assertThat(paying.stream().filter(CompletableFuture::join)).hasSize(1);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(invoices(ready)).hasSize(1);
    assertThat(subscriptionStatus(ready)).isEqualTo("ACTIVE");
  }

  @Test
  void 원래_기간이_이미_끝난_미납은_청구서를_만들지_않는다() throws Exception {
    Instant end = daysFromNow(-33);
    Ready ready = overdueWithoutInvoice(end);
    consent(ready);

    mockMvc
        .perform(getRequest(CURRENT).apply(cookieOf(ready.owner())))
        .andExpect(jsonPath("$.canRetryPayment").value(false))
        .andExpect(jsonPath("$.retryPeriod").value(nullValue()));
    assertError(
        confirm(ready, 39_900, TimeRules.displayDate(end)), ErrorCode.PAYMENT_METHOD_REQUIRED);

    assertThat(invoices(ready)).isEmpty();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 결과를_모르는_예전_주문이_있으면_청구서를_만들지_않는다() throws Exception {
    Instant end = daysFromNow(-2);
    Ready ready = overdueWithoutInvoice(end);
    consent(ready);
    long consentId =
        jdbcTemplate.queryForObject(
            "SELECT max(id) FROM subscription_purchase_consent WHERE subscription_id = ?",
            Long.class,
            ready.subscriptionId());
    long earlier =
        fixtures
            .invoice(officeId(ready), ready.subscriptionId(), consentId)
            .status("CANCELLED")
            .period(BillingPeriods.boundary(end, -1), end)
            .insert();
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, failure_category, failure_reason, pg_order_id,"
            + " idempotency_key) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1,"
            + " 'FAILED', 'OTHER', 'PROVIDER_ERROR', ?, ?)",
        earlier,
        "ORD-" + earlier + "-001",
        java.util.UUID.randomUUID().toString());

    assertThat(subscriptions.current(ready.owner().principal()).canRetryPayment()).isFalse();
    assertError(confirm(ready, 39_900, TimeRules.displayDate(end)), ErrorCode.PAYMENT_VERIFYING);

    assertThat(invoices(ready)).hasSize(1);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 동의하지_않으면_원래_기간의_청구서도_만들지_않는다() throws Exception {
    Instant end = daysFromNow(-2);
    Ready ready = overdueWithoutInvoice(end);

    mockMvc
        .perform(getRequest(CURRENT).apply(cookieOf(ready.owner())))
        .andExpect(jsonPath("$.canRetryPayment").value(false))
        .andExpect(jsonPath("$.readiness.retryBlockedReason").value("NEW_CONSENT_REQUIRED"));
    assertError(
        confirm(ready, 39_900, TimeRules.displayDate(end)), ErrorCode.PAYMENT_METHOD_REQUIRED);

    assertThat(invoices(ready)).isEmpty();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 끝난_뒤_새로_동의하면_옛_청구서를_취소하고_오늘부터_한_달을_결제한다() throws Exception {
    Ready ready = ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-3)), true, true);
    long old =
        fixtures
            .invoice(officeId(ready), ready.subscriptionId(), ready.consentId())
            .status("FAILED")
            .period(daysFromNow(-10), daysFromNow(20))
            .insert();
    jdbcTemplate.update(
        "UPDATE billing_invoice SET created_at = ? WHERE id = ?",
        Timestamp.from(daysFromNow(-10)),
        old);
    consent(ready);

    assertThat(subscriptions.current(ready.owner().principal()).retryPeriod().invoiceId()).isNull();
    assertError(
        mockMvc.perform(
            postRequest(CONFIRMED, "{\"invoiceId\":%d,\"amount\":39900}".formatted(old))
                .apply(cookieOf(ready.owner()))),
        ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.charges()).isEmpty();

    LocalDate today = TimeRules.displayDate(Instant.now());
    confirm(ready, 39_900, today).andExpect(status().isOk());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(invoices(ready)).extracting("status").containsExactly("CANCELLED", "PAID");
    assertThat(
            TimeRules.displayDate(
                ((Timestamp) invoices(ready).getLast().get("billing_period_start")).toInstant()))
        .isEqualTo(today);
    assertThat(subscriptionStatus(ready)).isEqualTo("ACTIVE");
  }

  private Ready overdueWithoutInvoice(Instant end) {
    return ready(
        seed ->
            seed.status("PAST_DUE_GRACE")
                .period(BillingPeriods.boundary(end, -1), end)
                .pastDueSince(end),
        false,
        true);
  }

  private static Instant nextEnd(Instant end) {
    return BillingPeriods.boundary(BillingPeriods.boundary(end, -1), 2);
  }

  private void consent(Ready ready) {
    fixtures.consent(
        ready.subscriptionId(),
        ready.owner().user().getId(),
        officeId(ready),
        39_900,
        3_627,
        39_900);
  }

  private org.springframework.test.web.servlet.ResultActions confirm(
      Ready ready, long amount, LocalDate startsOn) throws Exception {
    return mockMvc.perform(
        postRequest(CONFIRMED, "{\"amount\":%d,\"startsOn\":\"%s\"}".formatted(amount, startsOn))
            .apply(cookieOf(ready.owner())));
  }

  private List<Map<String, Object>> invoices(Ready ready) {
    return jdbcTemplate.queryForList(
        "SELECT * FROM billing_invoice WHERE office_id = ? ORDER BY id", officeId(ready));
  }

  private String subscriptionStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private static long officeId(Ready ready) {
    return ready.owner().office().getId();
  }
}
