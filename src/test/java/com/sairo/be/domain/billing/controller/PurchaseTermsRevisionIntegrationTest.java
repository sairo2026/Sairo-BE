package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import jakarta.servlet.http.Cookie;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 구독 구매 약관 개정 버전이 시행된 뒤의 갱신이다. 시계를 개정 시행 뒤인 KST 2026-12-29 22:00에 두고, 시행 전 버전으로 받은 동의가 재동의가 필요 없는
 * 개정에서는 그대로 유효하고 재동의가 필요한 개정이 끼어 있으면 막히는지 본다.
 */
@IntegrationTest
@Import(PurchaseTermsRevisionIntegrationTest.AfterRevisionClock.class)
class PurchaseTermsRevisionIntegrationTest extends PaymentTestBase {

  /** KST 2026-12-29 22:00이다. */
  static final Instant NOW = Instant.parse("2026-12-29T13:00:00Z");

  /** KST 2026-12-16 00:00이다. */
  private static final Instant REVISION_EFFECTIVE_AT = Instant.parse("2026-12-15T15:00:00Z");

  /** 개정 시행 전인 KST 2026-11-19이다. 실제 날짜와 상관없이 동의가 시행 전에 받은 것으로 둔다. */
  private static final Instant CONSENT_AT = REVISION_EFFECTIVE_AT.minus(Duration.ofDays(27));

  private static final String RETRY = "/api/subscriptions/retry-payment";
  private static final String CURRENT = "/api/subscriptions/current";

  @TestConfiguration
  static class AfterRevisionClock {
    @Bean
    @Primary
    Clock afterRevisionClock() {
      return Clock.fixed(NOW, ZoneOffset.UTC);
    }
  }

  @Autowired private BillingJobService jobService;
  @Autowired private Clock clock;
  @Autowired private ObjectMapper objectMapper;

  /** 시행 전 버전(픽스처 기본 버전)으로 동의했고 기간이 방금 끝난 구독이다. */
  private Ready dueAfterRevision() {
    return ready(
        seed ->
            seed.status("ACTIVE")
                .period(NOW.minus(Duration.ofDays(30)), NOW.minus(Duration.ofMinutes(6))),
        true,
        true,
        CONSENT_AT);
  }

  /** 세션 저장소는 실제 시각으로 만료를 판정하므로 마지막 접근 시각은 지금으로 둔다. 발급 시각만 고정 시계에 맞춘다. */
  private Cookie cookieAtClock(Ready ready) {
    return sessions.cookie(
        sessions.createMemberSession(ready.owner().principal(), clock.instant(), Instant.now()));
  }

  private String subscriptionStatus(long subscriptionId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, subscriptionId);
  }

  private long invoiceCount(long subscriptionId) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM billing_invoice WHERE subscription_id = ?",
        Long.class,
        subscriptionId);
  }

  @Test
  void 재동의가_필요_없는_개정이_시행된_뒤에도_이전_버전_동의로_갱신을_청구한다() throws Exception {
    fixtures.purchaseTermsRevision("1.1", REVISION_EFFECTIVE_AT, false);
    Ready ready = dueAfterRevision();

    jobService.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(invoiceCount(ready.subscriptionId())).isEqualTo(1L);
    assertThat(subscriptionStatus(ready.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT consent_version FROM billing_invoice WHERE subscription_id = ?",
                String.class,
                ready.subscriptionId()))
        .isEqualTo(BillingFixtures.PURCHASE_TERMS_VERSION);
    mockMvc
        .perform(getRequest(CURRENT).apply(cookieAtClock(ready)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(true));
  }

  @Test
  void 재동의가_필요_없는_개정_뒤_미납_구독은_이전_버전_동의로_재결제할_수_있다() throws Exception {
    fixtures.purchaseTermsRevision("1.1", REVISION_EFFECTIVE_AT, false);
    Ready ready =
        ready(
            seed ->
                seed.status("PAST_DUE_GRACE")
                    .period(NOW.minus(Duration.ofDays(31)), NOW.minus(Duration.ofDays(1)))
                    .pastDueSince(NOW.minus(Duration.ofDays(1))),
            true,
            true,
            CONSENT_AT);
    fixtures
        .invoice(ready.owner().office().getId(), ready.subscriptionId(), ready.consentId())
        .status("FAILED")
        .period(NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(29)))
        .insert();

    mockMvc
        .perform(postRequest(RETRY, "").apply(cookieAtClock(ready)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"));
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void 재동의가_필요한_개정이_끼어_있으면_이전_버전_동의로는_갱신하지_않는다() throws Exception {
    fixtures.purchaseTermsRevision("1.1", REVISION_EFFECTIVE_AT, false);
    fixtures.purchaseTermsRevision("1.2", REVISION_EFFECTIVE_AT.plus(Duration.ofDays(5)), true);
    Ready ready = dueAfterRevision();

    jobService.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(invoiceCount(ready.subscriptionId())).isZero();
    assertThat(subscriptionStatus(ready.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    mockMvc
        .perform(getRequest(CURRENT).apply(cookieAtClock(ready)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(false));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 청구서_없는_미납은_재결제할_수_없다고_알리고_받지_않는다(boolean reconsentRequired) throws Exception {
    fixtures.purchaseTermsRevision("1.1", REVISION_EFFECTIVE_AT, reconsentRequired);
    Ready ready =
        ready(
            seed ->
                seed.status("PAST_DUE_GRACE")
                    .period(NOW.minus(Duration.ofDays(31)), NOW.minus(Duration.ofDays(1)))
                    .pastDueSince(NOW.minus(Duration.ofDays(1))),
            true,
            true,
            CONSENT_AT);

    mockMvc
        .perform(getRequest(CURRENT).apply(cookieAtClock(ready)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canRetryPayment").value(false));
    mockMvc
        .perform(postRequest(RETRY, "").apply(cookieAtClock(ready)))
        .andExpect(status().isPaymentRequired());
    assertThat(invoiceCount(ready.subscriptionId())).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 카드가_없거나_보낼_상점이_다르면_미납_재결제를_할_수_없다고_알린다(boolean otherMerchant) throws Exception {
    Ready ready =
        ready(
            seed ->
                seed.status("PAST_DUE_GRACE")
                    .period(NOW.minus(Duration.ofDays(31)), NOW.minus(Duration.ofDays(1)))
                    .pastDueSince(NOW.minus(Duration.ofDays(1))),
            true,
            otherMerchant,
            CONSENT_AT);
    if (otherMerchant) {
      jdbcTemplate.update(
          "UPDATE billing_customer SET billing_key_encrypted = 'enc-other',"
              + " billing_key_pg_merchant_id = 'other-merchant',"
              + " billing_key_pg_credential_ref = 'other-credential' WHERE office_id = ?",
          ready.owner().office().getId());
    }

    mockMvc
        .perform(getRequest(CURRENT).apply(cookieAtClock(ready)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(true))
        .andExpect(jsonPath("$.canRetryPayment").value(false));
    mockMvc
        .perform(postRequest(RETRY, "").apply(cookieAtClock(ready)))
        .andExpect(status().isPaymentRequired());
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 개정_뒤_읽은_구매_동의_미리보기는_보인_그대로_동의할_수_있다(boolean reconsentRequired) throws Exception {
    fixtures.purchaseTermsRevision("1.1", REVISION_EFFECTIVE_AT, reconsentRequired);
    Ready ready =
        ready(
            seed -> seed.status("PRE_PAYMENT").prePaymentSince(NOW.minus(Duration.ofDays(1))),
            true,
            true,
            CONSENT_AT);
    JsonNode preview =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    getRequest("/api/subscriptions/purchase-consent/preview")
                        .apply(cookieAtClock(ready)))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(preview.get("termsVersion").asString()).isEqualTo("1.1");
    Map<String, Object> body = new LinkedHashMap<>();
    for (String field :
        List.of(
            "termsVersion",
            "plan",
            "memberCount",
            "priceVersion",
            "totalAmountInclVat",
            "amountLimit",
            "periodStart",
            "periodEnd",
            "nextChargeAt")) {
      body.put(field, preview.get(field));
    }
    body.put("agreed", true);

    mockMvc
        .perform(
            postRequest(
                    "/api/subscriptions/purchase-consent", objectMapper.writeValueAsString(body))
                .apply(cookieAtClock(ready)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.termsVersion").value("1.1"));
  }

  @Test
  void 아직_시행_전인_재동의_필요_개정은_지금의_동의_판정에_영향을_주지_않는다() {
    fixtures.purchaseTermsRevision("1.1", REVISION_EFFECTIVE_AT, false);
    fixtures.purchaseTermsRevision("2.0", NOW.plus(Duration.ofDays(10)), true);
    Ready ready = dueAfterRevision();

    jobService.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(ready.subscriptionId())).isEqualTo("ACTIVE");
  }
}
