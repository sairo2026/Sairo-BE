package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 승인 요청이 서버 오류로 끝나 결과를 모르는 청구다. 직후 주문 조회가 404여도 토스가 늦게 승인할 수 있으므로 바로 실패로 확정하지 않고 확인 중으로 둔다. 확인 중인
 * 청구서는 재시도와 재결제 대상이 아니므로 같은 청구서가 두 번 승인되지 않는다.
 */
@IntegrationTest
class UndeterminedChargeIntegrationTest extends PaymentTestBase {

  private static final String RETRY = "/api/subscriptions/retry-payment";

  @Autowired private BillingJobService jobService;

  private Ready pastDueWithFailedInvoice() {
    Ready ready =
        ready(
            seed ->
                seed.status("PAST_DUE_GRACE")
                    .period(daysFromNow(-31), daysFromNow(-1))
                    .pastDueSince(daysFromNow(-1)),
            true,
            true);
    fixtures
        .invoice(ready.owner().office().getId(), ready.subscriptionId(), ready.consentId())
        .status("FAILED")
        .period(daysFromNow(-1), daysFromNow(29))
        .insert();
    return ready;
  }

  private String invoiceStatus() {
    return jdbcTemplate.queryForObject("SELECT status FROM billing_invoice", String.class);
  }

  private long approvedAttempts() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM billing_charge_attempt WHERE result = 'SUCCESS'", Long.class);
  }

  /** 재결제 승인 요청이 서버 오류로 끝나고 토스 주문 조회는 404인 상태를 만든다. */
  private String undeterminedRetry(Ready ready) throws Exception {
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    mockMvc
        .perform(postRequest(RETRY, "").apply(cookieOf(ready.owner())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paymentStatus").value("VERIFYING"));
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    paymentGateway.forgetOrder(orderId);
    return orderId;
  }

  @Test
  void 승인_결과를_모르는_직후_주문_조회가_404여도_확인_중으로_두고_재시도와_재결제를_막아_늦은_승인을_한_번만_반영한다() throws Exception {
    Ready ready = pastDueWithFailedInvoice();
    String orderId = undeterminedRetry(ready);

    jobService.runReconciliation();
    assertThat(invoiceStatus()).isEqualTo("VERIFYING");

    assertError(
        mockMvc.perform(postRequest(RETRY, "").apply(cookieOf(ready.owner()))),
        ErrorCode.PAYMENT_VERIFYING);
    jobService.runRetries(Instant.now().plus(Duration.ofDays(10)));
    assertThat(paymentGateway.charges()).hasSize(1);

    // 토스가 늦게 승인했다. 다음 결과 확인이 같은 주문으로 확정한다.
    paymentGateway.recordApproval(orderId, "late-payment-key", 39_900);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    jobService.runReconciliation();

    assertThat(invoiceStatus()).isEqualTo("PAID");
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(approvedAttempts()).isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM subscription WHERE id = ?",
                String.class,
                ready.subscriptionId()))
        .isEqualTo("ACTIVE");
  }

  @Test
  void 주문_조회_404가_한_시간_넘게_이어지면_실패로_확정하고_새_주문으로_다시_결제할_수_있다() throws Exception {
    Ready ready = pastDueWithFailedInvoice();
    String orderId = undeterminedRetry(ready);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = now() - interval '2 hours'"
            + " WHERE pg_order_id = ?",
        orderId);

    jobService.runReconciliation();

    assertThat(invoiceStatus()).isEqualTo("FAILED");
    mockMvc
        .perform(postRequest(RETRY, "").apply(cookieOf(ready.owner())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paymentStatus").value("PAID"));
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges().get(1).orderId()).isNotEqualTo(orderId);
    assertThat(approvedAttempts()).isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE pg_order_id = ?"
                    + " AND resolved_at IS NULL",
                Long.class,
                orderId))
        .isZero();
  }
}
