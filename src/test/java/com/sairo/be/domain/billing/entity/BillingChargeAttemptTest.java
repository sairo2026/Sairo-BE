package com.sairo.be.domain.billing.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class BillingChargeAttemptTest {

  private static final Instant NOW = Instant.parse("2026-12-01T00:00:00Z");
  private static final String IDEMPOTENCY_KEY = "8f14e45f-ceea-4e67-a3b2-6f1d3c1b2a90";

  @Test
  void 청구_시도는_보낸_자격증명의_출처와_함께만_시작한다() {
    BillingChargeAttempt attempt =
        BillingChargeAttempt.begin(
            1L, 1, "SAIRO-1-1-abc", IDEMPOTENCY_KEY, NOW, StubPaymentGateway.PROVENANCE);

    assertThat(attempt.provenance()).isEqualTo(StubPaymentGateway.PROVENANCE);
    assertThatThrownBy(
            () ->
                BillingChargeAttempt.begin(
                    1L, 2, "SAIRO-1-2-abc", IDEMPOTENCY_KEY, NOW, PgProvenance.UNKNOWN))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void 결과를_반영해도_출처는_바뀌지_않는다() {
    BillingChargeAttempt attempt =
        BillingChargeAttempt.begin(
            1L, 1, "SAIRO-1-1-abc", IDEMPOTENCY_KEY, NOW, StubPaymentGateway.PROVENANCE);

    attempt.markVerifying("pay-1");
    attempt.markSuccess("pay-1", NOW.plusSeconds(1));

    assertThat(attempt.provenance()).isEqualTo(StubPaymentGateway.PROVENANCE);
  }
}
