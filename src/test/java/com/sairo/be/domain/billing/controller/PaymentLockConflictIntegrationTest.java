package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@IntegrationTest
class PaymentLockConflictIntegrationTest extends PaymentTestBase {

  private static final String FIRST = "/api/subscriptions/first-payment";

  @AfterEach
  void dropTrigger() {
    jdbcTemplate.execute(
        "DROP TRIGGER IF EXISTS test_fail_payment_result ON billing_charge_attempt");
    jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_fail_payment_result()");
  }

  @ParameterizedTest
  @ValueSource(strings = {"40P01", "55P03"})
  void 결제_승인_뒤_저장이_잠금으로_실패하면_방문의_수정_충돌로_답하지_않는다(String sqlState) throws Exception {
    Ready ready =
        ready(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)), true, true);
    jdbcTemplate.execute(
        """
        CREATE FUNCTION test_fail_payment_result() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION USING ERRCODE = '%s', MESSAGE = 'test lock failure';
        END;
        $$
        """
            .formatted(sqlState));
    jdbcTemplate.execute(
        "CREATE TRIGGER test_fail_payment_result BEFORE UPDATE ON billing_charge_attempt FOR EACH"
            + " ROW WHEN (NEW.result = 'SUCCESS') EXECUTE FUNCTION test_fail_payment_result()");

    assertError(
        mockMvc.perform(postRequest(FIRST, "").apply(cookieOf(ready.owner()))),
        ErrorCode.INTERNAL_ERROR);

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(jdbcTemplate.queryForObject("SELECT status FROM billing_invoice", String.class))
        .isEqualTo("PROCESSING");
  }
}
