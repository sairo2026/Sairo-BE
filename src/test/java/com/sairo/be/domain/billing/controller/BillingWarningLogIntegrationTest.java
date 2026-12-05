package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.RefundProcessingService;
import com.sairo.be.domain.billing.service.RefundProcessingService.ReviewCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.support.IntegrationTest;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** 결제 결과를 모르거나 청구 없이 넘긴 때는 운영자가 로그로 알 수 있어야 한다. 경고에는 사유만 남기고 결제 키·빌링키는 남기지 않는다. */
@IntegrationTest
@ExtendWith(OutputCaptureExtension.class)
class BillingWarningLogIntegrationTest extends PaymentTestBase {

  @Autowired private BillingJobService jobService;
  @Autowired private RefundProcessingService refundProcessing;

  private Ready dueRenewal(boolean consent) {
    return ready(
        seed -> seed.status("ACTIVE").period(daysFromNow(-31), daysFromNow(-1)), consent, true);
  }

  @Test
  void 승인_응답을_받지_못하면_사유만_담은_경고를_남긴다(CapturedOutput output) {
    dueRenewal(true);
    paymentGateway.throwOnNextCharge(new IllegalStateException("read timed out"));

    jobService.runRenewals(Instant.now());

    assertThat(output.getOut())
        .contains("WARN")
        .contains("결제 승인 응답을 받지 못해 확인 중으로 둡니다")
        .contains("reason=IllegalStateException")
        .doesNotContain(BILLING_KEY)
        .doesNotContain("stub-payment-");
  }

  @Test
  void 승인_결과가_확정되지_않으면_경고를_남긴다(CapturedOutput output) {
    dueRenewal(true);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);

    jobService.runRenewals(Instant.now());

    assertThat(output.getOut())
        .contains("결제 승인 결과가 확정되지 않아 확인 중으로 둡니다")
        .contains("reason=pg_undetermined")
        .doesNotContain(BILLING_KEY);
  }

  @Test
  void 구매_동의가_없어_갱신_청구서를_만들지_못하면_경고를_남긴다(CapturedOutput output) {
    Ready ready = dueRenewal(false);

    jobService.runRenewals(Instant.now());

    assertThat(output.getOut())
        .contains("갱신 청구서를 만들지 못해 청구 없이 넘깁니다")
        .contains("subscriptionId=" + ready.subscriptionId())
        .contains("reason=no_valid_purchase_consent");
  }

  @Test
  void 환불_취소_응답을_받지_못하면_경고를_남긴다(CapturedOutput output) {
    Ready ready = dueRenewal(true);
    long invoiceId =
        fixtures
            .invoice(ready.owner().office().getId(), ready.subscriptionId(), ready.consentId())
            .status("PAID")
            .period(daysFromNow(-1), daysFromNow(29))
            .insert();
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_transaction_id, pg_order_id, idempotency_key,"
            + " resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1,"
            + " 'SUCCESS', 'paykey-warn-1', 'ORDER-WARN-1', gen_random_uuid()::text, now())",
        invoiceId);
    long refundId =
        jdbcTemplate.queryForObject(
            "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
                + " reason_event_id, status) VALUES (?, ?, 'DUPLICATE_CHARGE', 'INVOICE', ?,"
                + " 'RECEIVED') RETURNING id",
            Long.class,
            ready.owner().office().getId(),
            invoiceId,
            invoiceId);
    long operatorId = fixtures.approverOperator();
    refundProcessing.review(refundId, operatorId, new ReviewCommand(true, null, null, null));
    paymentGateway.throwOnNextCancel(new IllegalStateException("read timed out"));

    refundProcessing.execute(refundId, operatorId);

    assertThat(output.getOut())
        .contains("환불 취소 응답을 받지 못해 확인 중으로 둡니다")
        .contains("refundId=" + refundId)
        .contains("reason=IllegalStateException")
        .doesNotContain("paykey-warn-1");
  }
}
