package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class AccessOverdueReasonIntegrationTest extends PaymentTestBase {

  @Autowired private BillingJobService jobs;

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
