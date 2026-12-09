package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.BillingKeyResult;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.port.toss.TossPaymentGateway;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@IntegrationTest
@Import(OfficeFourCardRegistrationOnlyIntegrationTest.IsolatedTestGateway.class)
@TestPropertySource(
    properties = {
      "sairo.toss.live-routing-enabled=true",
      "sairo.toss.live-secret-key=synthetic-live-credential",
      "sairo.toss.live-client-key=live_ck_sairo_synthetic_card_only",
      "sairo.toss.client-key=test_ck_sairo_unused_card_only",
      "sairo.toss.live-merchant-id=synthetic-live-merchant",
      "sairo.toss.base-url=http://127.0.0.1:1",
      "sairo.billing.charging-started=false",
      "sairo.billing.public-live-billing-enabled=false",
      "sairo.billing.live-billing-test-office-ids=4",
      "sairo.billing.legacy-purchase-enabled=false",
      "sairo.billing.flat-rate-quote-acceptance-enabled=false",
      "sairo.billing.flat-rate-contract-confirmation-enabled=false",
      "sairo.billing.flat-rate-paid-conversion-enabled=false",
      "sairo.billing.flat-rate-general-first-paid-enabled=false",
      "sairo.billing.launch-paid-promotion-enabled=false",
      "sairo.billing.launch-paid-promotion-test-office-ids="
    })
class OfficeFourCardRegistrationOnlyIntegrationTest extends BillingIntegrationTestBase {

  private static final String SESSION = "/api/subscriptions/billing-key/session";
  private static final String REGISTER = "/api/subscriptions/billing-key";

  @MockitoBean(name = "tossLivePaymentGateway")
  private TossPaymentGateway liveGateway;

  @Autowired private BillingJobService billingJobs;

  @TestConfiguration(proxyBeanMethods = false)
  static class IsolatedTestGateway {
    @Bean
    StubPaymentGateway billingTestGateway() {
      return new StubPaymentGateway();
    }
  }

  @Test
  void officeFourCanRegisterWithCurrentNoticeWhileEveryChargePathRemainsClosed() throws Exception {
    assertThat(count("SELECT max(version::int) FROM flyway_schema_history WHERE success"))
        .isEqualTo(63L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT setval(pg_get_serial_sequence('office', 'id'), 4, false)", Long.class))
        .isEqualTo(4L);
    var allowed = owner();
    var denied = owner();
    long allowedOffice = allowed.office().getId();
    long deniedOffice = denied.office().getId();
    assertThat(allowedOffice).isEqualTo(4L);
    assertThat(deniedOffice).isNotEqualTo(4L);
    fixtures.subscription(allowedOffice).status("PRE_PAYMENT").insert();
    fixtures.subscription(deniedOffice).status("PRE_PAYMENT").insert();
    fixtures.cardNoticeTerms(BillingFixtures.CARD_NOTICE_VERSION);
    when(liveGateway.provenance())
        .thenReturn(new PgProvenance(PgEnvironment.LIVE, "synthetic-live-merchant", "fake-ref"));
    when(liveGateway.issueBillingKey(anyString(), anyString()))
        .thenReturn(
            new BillingKeyResult(
                "synthetic-billing-key", "synthetic-issuer", "1234", "synthetic-live-merchant"));

    assertError(
        mockMvc.perform(postRequest(SESSION, "{}").apply(cookieOf(allowed))),
        ErrorCode.STEP_UP_REQUIRED);
    Cookie deniedCookie = cookieWithStepUp(denied);
    assertError(mockMvc.perform(postRequest(SESSION, "{}").apply(deniedCookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(postRequest(REGISTER, card("irrelevant", BillingFixtures.CARD_NOTICE_VERSION))
            .apply(deniedCookie)), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM billing_customer WHERE office_id = ?", deniedOffice))
        .isZero();

    Cookie allowedCookie = cookieWithStepUp(allowed);
    String customerKey =
        AuthFlowSupport.json(
                mockMvc
                    .perform(postRequest(SESSION, "{}").apply(allowedCookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.clientKey").value("live_ck_sairo_synthetic_card_only"))
                    .andReturn())
            .get("customerKey").asString();
    assertError(
        mockMvc.perform(postRequest(REGISTER, card(customerKey, "obsolete")).apply(allowedCookie)),
        ErrorCode.TERMS_VERSION_CHANGED);
    verify(liveGateway, never()).issueBillingKey(anyString(), anyString());
    mockMvc
        .perform(postRequest(REGISTER, card(customerKey, BillingFixtures.CARD_NOTICE_VERSION))
            .apply(allowedCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registered").value(true))
        .andExpect(jsonPath("$.firstBillingScheduledAt").doesNotExist());
    verify(liveGateway).issueBillingKey("synthetic-auth", customerKey);
    assertThat(count("""
        SELECT count(*) FROM billing_customer
        WHERE office_id = 4 AND billing_key_pg_environment = 'LIVE'
          AND billing_key_encrypted IS NOT NULL
        """)).isEqualTo(1L);
    assertThat(count("""
        SELECT count(*) FROM terms_agreement
        WHERE office_id = 4 AND consent_path = 'CARD_REGISTRATION'
        """)).isEqualTo(1L);
    assertThat(count("""
        SELECT count(*) FROM subscription
        WHERE office_id = 4 AND status = 'PRE_PAYMENT' AND first_billing_scheduled_at IS NULL
        """)).isEqualTo(1L);

    String firstPayment = """
        {"contractId":"53662ffc-795d-463d-8e64-89d4ed7100ed",
         "expectedPriceRevision":1,"expectedAmountWon":19500}
        """;
    for (Cookie cookie : new Cookie[] {allowedCookie, deniedCookie}) {
      assertError(
          mockMvc.perform(postRequest("/api/subscriptions/first-payment", firstPayment).apply(cookie)),
          ErrorCode.INVALID_TRANSITION);
      assertError(
          mockMvc.perform(postRequest("/api/subscriptions/retry-payment", "{}").apply(cookie)),
          ErrorCode.INVALID_TRANSITION);
    }
    Instant due = Instant.now().minusSeconds(60);
    jdbcTemplate.update(
        "UPDATE subscription SET first_billing_scheduled_at = ? WHERE office_id = 4",
        java.sql.Timestamp.from(due));
    Instant now = Instant.now();
    assertThat(billingJobs.runFirstCharges(now).total()).isZero();
    assertThat(billingJobs.runRenewals(now).total()).isZero();
    billingJobs.runRetries(now);
    assertThat(billingJobs.rerunWork("billing-first-charge", "first-charge:4:scheduled", now))
        .isEmpty();
    verify(liveGateway, never()).charge(any());
    verify(liveGateway, never()).confirm(any());
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
  }

  private long count(String query, Object... arguments) {
    return jdbcTemplate.queryForObject(query, Long.class, arguments);
  }

  private static String card(String customerKey, String notice) {
    return """
        {"authKey":"synthetic-auth","customerKey":"%s","cardNoticeVersion":"%s"}
        """.formatted(customerKey, notice);
  }
}