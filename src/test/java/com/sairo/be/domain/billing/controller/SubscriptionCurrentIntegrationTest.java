package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.billing.legacy-purchase-enabled=false")
class SubscriptionCurrentIntegrationTest extends BillingIntegrationTestBase {

  private static final String URL = "/api/subscriptions/current";
  private static final String LEGACY_PREVIEW = "/api/subscriptions/purchase-consent/preview";

  @BeforeEach
  void seedPrice() {
    fixtures.standardPrice("2026-12-STD", daysFromNow(-1));
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
  }

  private static Instant daysFromNow(long days) {
    return Instant.now().plus(days, ChronoUnit.DAYS);
  }

  private ResultActions current(TestData.Staff owner) throws Exception {
    return mockMvc.perform(getRequest(URL).apply(cookieOf(owner)));
  }

  private long trialEvent() {
    return fixtures.trialEvent(
        "GENERAL", "DURATION", daysFromNow(-5), daysFromNow(30), null, "ACTIVE");
  }

  @Test
  void 신규_미동의_무료체험은_체험_종료_시각만_주고_구형_요금과_청구_시각은_주지_않는다() throws Exception {
    TestData.Staff owner = owner();
    Instant ends = daysFromNow(40);
    fixtures
        .subscription(owner.office().getId())
        .status("TRIAL")
        .trial(trialEvent(), daysFromNow(-20), ends)
        .insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("TRIAL"))
        .andExpect(jsonPath("$.plan").value("SOLO"))
        .andExpect(jsonPath("$.planBasis").value("MEMBER_COUNT"))
        .andExpect(jsonPath("$.contractPlan").value(nullValue()))
        .andExpect(jsonPath("$.memberCount").value(1))
        .andExpect(jsonPath("$.priceVersion").value(nullValue()))
        .andExpect(jsonPath("$.startCustomer").value(nullValue()))
        .andExpect(jsonPath("$.pendingPriceChangeNoticeCount").value(0))
        .andExpect(jsonPath("$.trialEndsAt").exists())
        .andExpect(jsonPath("$.firstBillingScheduledAt").value(nullValue()))
        .andExpect(jsonPath("$.nextChargeAt").value(nullValue()))
        .andExpect(jsonPath("$.nextChargeAmount").value(nullValue()))
        .andExpect(jsonPath("$.prePaymentSince").value(nullValue()))
        .andExpect(jsonPath("$.pastDueSince").value(nullValue()))
        .andExpect(jsonPath("$.cancellationEffectiveAt").value(nullValue()))
        .andExpect(jsonPath("$.outstandingAmount").value(0))
        .andExpect(jsonPath("$.canRetryPayment").value(false))
        .andExpect(jsonPath("$.latestInvoice").value(nullValue()))
        .andExpect(jsonPath("$.paymentMethod").value(nullValue()))
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(false))
        .andExpect(jsonPath("$.readiness.hasBillingKey").value(false))
        .andExpect(jsonPath("$.readiness.cardRegistrationAvailable").isBoolean())
        .andExpect(jsonPath("$.isInReturnPeriod").value(false))
        .andExpect(jsonPath("$.returnPeriodEndsAt").value(nullValue()))
        .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
        .andExpect(jsonPath("$.version").value(1))
        .andExpect(jsonPath("$.subscriptionId").isNumber());
  }

  @Test
  void 과금_인원이_2명이면_표시_요금제는_TEAM이고_저장_값은_SOLO로_남는다() throws Exception {
    TestData.Staff owner = owner();
    memberIn(owner, OfficeMembershipRole.AGENT);
    fixtures
        .subscription(owner.office().getId())
        .status("TRIAL")
        .trial(trialEvent(), daysFromNow(-20), daysFromNow(40))
        .insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.plan").value("TEAM"))
        .andExpect(jsonPath("$.planBasis").value("MEMBER_COUNT"))
        .andExpect(jsonPath("$.contractPlan").value(nullValue()))
        .andExpect(jsonPath("$.memberCount").value(2))
        .andExpect(jsonPath("$.nextChargeAmount").value(nullValue()));
    String stored =
        jdbcTemplate.queryForObject(
            "SELECT plan FROM subscription WHERE office_id = ?",
            String.class,
            owner.office().getId());
    assertThat(stored).isEqualTo("SOLO");
  }

  @Test
  void prePaymentWithoutAContractOrConsentDoesNotReturnLegacyPrice() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("PRE_PAYMENT")
            .prePaymentSince(daysFromNow(-3))
            .insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PRE_PAYMENT"))
        .andExpect(jsonPath("$.prePaymentSince").exists())
        .andExpect(jsonPath("$.nextChargeAt").value(nullValue()))
        .andExpect(jsonPath("$.nextChargeAmount").value(nullValue()))
        .andExpect(jsonPath("$.priceVersion").value(nullValue()))
        .andExpect(jsonPath("$.readiness.legacyPurchaseConsentAvailable").value(false))
        .andExpect(jsonPath("$.trialEndsAt").value(nullValue()))
        .andExpect(jsonPath("$.currentPeriodEnd").exists());
    assertError(
        mockMvc.perform(getRequest(LEGACY_PREVIEW).apply(cookieOf(owner))),
        ErrorCode.FEATURE_NOT_OPEN);

    fixtures.consent(
        subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.nextChargeAmount").value(nullValue()))
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(false))
        .andExpect(jsonPath("$.readiness.legacyPurchaseConsentAvailable").value(false));
    assertError(
        mockMvc.perform(getRequest(LEGACY_PREVIEW).apply(cookieOf(owner))),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(postRequest("/api/subscriptions/first-payment", "").apply(cookieOf(owner))),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM billing_invoice WHERE subscription_id = ?",
                Long.class,
                subscriptionId))
        .isZero();
  }

  @Test
  void prePaymentWithAnExistingValidLegacyConsentRetainsItsPrice() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("PRE_PAYMENT")
            .trial(trialEvent(), daysFromNow(-20), daysFromNow(-3))
            .prePaymentSince(daysFromNow(-3))
            .insert();
    fixtures.consent(
        subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PRE_PAYMENT"))
        .andExpect(jsonPath("$.nextChargeAmount").value(39_900))
        .andExpect(jsonPath("$.nextChargeBreakdown.totalAmount").value(39_900))
        .andExpect(jsonPath("$.nextChargeBreakdown.vatAmount").value(3_627))
        .andExpect(jsonPath("$.nextChargeBreakdown.supplyAmount").value(36_273))
        .andExpect(jsonPath("$.priceVersion").value("2026-12-STD"))
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(true))
        .andExpect(jsonPath("$.readiness.legacyPurchaseConsentAvailable").value(true));
    mockMvc
        .perform(getRequest(LEGACY_PREVIEW).apply(cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalAmountInclVat").value(39_900));
  }

  @Test
  void 구독중이면_다음_청구_시각과_금액_등록_카드_결제_준비_상태와_최근_청구서를_준다() throws Exception {
    TestData.Staff owner = owner();
    Instant periodStart = daysFromNow(-10);
    Instant periodEnd = daysFromNow(20);
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("ACTIVE")
            .period(periodStart, periodEnd)
            .insert();
    long consent =
        fixtures.consent(
            subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    fixtures.invoice(owner.office().getId(), subscriptionId, consent).insert();
    fixtures.billingCustomer(owner.office().getId(), "customer-key-1", true);
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ACTIVE"))
        .andExpect(jsonPath("$.nextChargeAt").exists())
        .andExpect(jsonPath("$.nextChargeAmount").value(39_900))
        .andExpect(jsonPath("$.paymentMethod.cardIssuer").value("국민카드"))
        .andExpect(jsonPath("$.paymentMethod.cardLast4").value("1234"))
        .andExpect(jsonPath("$.paymentMethod.registeredAt").exists())
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(true))
        .andExpect(jsonPath("$.readiness.hasBillingKey").value(true))
        .andExpect(jsonPath("$.latestInvoice.status").value("PAID"))
        .andExpect(jsonPath("$.latestInvoice.nextRetryAt").value(nullValue()))
        .andExpect(jsonPath("$.latestInvoice.lastFailureCategory").value(nullValue()))
        .andExpect(jsonPath("$.outstandingAmount").value(0))
        .andExpect(jsonPath("$.canRetryPayment").value(false));
  }

  @Test
  void 동의_한도가_현재_금액보다_작으면_결제_준비_상태의_동의가_유효하지_않다() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("ACTIVE")
            .period(daysFromNow(-10), daysFromNow(20))
            .insert();
    fixtures.consent(
        subscriptionId, owner.user().getId(), owner.office().getId(), 29_900, 2_718, 29_900);
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(false));
  }

  @Test
  void 해지_예약이_있으면_해지_발효_시각을_주고_다음_청구가_없다() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("ACTIVE")
            .period(daysFromNow(-10), daysFromNow(20))
            .insert();
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?)",
        subscriptionId,
        java.sql.Timestamp.from(daysFromNow(20)),
        owner.membership().getId());
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancellationEffectiveAt").exists())
        .andExpect(jsonPath("$.nextChargeAt").value(nullValue()))
        .andExpect(jsonPath("$.nextChargeAmount").value(nullValue()));
  }

  @Test
  void 미납_상태는_미납_시작_제한_종료_시각과_연체_청구액과_재결제_가능_여부를_준다() throws Exception {
    TestData.Staff owner = owner();
    Instant pastDue = daysFromNow(-9);
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("PAST_DUE_RESTRICTED")
            .period(daysFromNow(-39), pastDue)
            .pastDueSince(pastDue)
            .insert();
    fixtures.billingCustomer(owner.office().getId(), "customer-" + owner.office().getId(), true);
    long consent =
        fixtures.consent(
            subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    fixtures
        .invoice(owner.office().getId(), subscriptionId, consent)
        .status("FAILED")
        .amount(39_900)
        .period(pastDue, daysFromNow(21))
        .insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PAST_DUE_RESTRICTED"))
        .andExpect(jsonPath("$.pastDueSince").exists())
        .andExpect(jsonPath("$.restrictedAt").exists())
        .andExpect(jsonPath("$.terminationAt").exists())
        .andExpect(jsonPath("$.outstandingAmount").value(39_900))
        .andExpect(jsonPath("$.canRetryPayment").value(true))
        .andExpect(jsonPath("$.latestInvoice.status").value("FAILED"));
  }

  @Test
  void 처리_중인_결제가_있으면_재결제_버튼을_쓸_수_없다() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("PAST_DUE_GRACE")
            .period(daysFromNow(-31), daysFromNow(-1))
            .pastDueSince(daysFromNow(-1))
            .insert();
    long consent =
        fixtures.consent(
            subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    fixtures.invoice(owner.office().getId(), subscriptionId, consent).status("VERIFYING").insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canRetryPayment").value(false))
        .andExpect(jsonPath("$.latestInvoice.status").value("VERIFYING"));
  }

  @Test
  void 종료_후_반환기간_중이면_반환기간_종료_시각과_재결제_가능_여부를_준다() throws Exception {
    TestData.Staff owner = owner();
    fixtures.subscription(owner.office().getId()).status("ENDED").endedAt(daysFromNow(-5)).insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ENDED"))
        .andExpect(jsonPath("$.planBasis").value("STORED"))
        .andExpect(jsonPath("$.isInReturnPeriod").value(true))
        .andExpect(jsonPath("$.returnPeriodEndsAt").exists())
        .andExpect(jsonPath("$.canRetryPayment").value(false))
        .andExpect(jsonPath("$.nextChargeAt").value(nullValue()));
  }

  @Test
  void 반환기간이_지난_종료_구독은_반환기간이_아니다() throws Exception {
    TestData.Staff owner = owner();
    fixtures
        .subscription(owner.office().getId())
        .status("ENDED")
        .endedAt(daysFromNow(-31))
        .insert();
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.isInReturnPeriod").value(false))
        .andExpect(jsonPath("$.returnPeriodEndsAt").value(nullValue()))
        .andExpect(jsonPath("$.canRetryPayment").value(false));
  }

  @Test
  void 승인된_시작_고객_합의_요약과_응답_대기_가격_변경_안내_수를_준다() throws Exception {
    TestData.Staff owner = owner();
    long startPrice =
        fixtures.price("2026-12-START", "START_CUSTOMER", daysFromNow(-1), "ACTIVE", 29_900);
    long event =
        fixtures.trialEvent(
            "START_CUSTOMER",
            "FIXED_END",
            daysFromNow(-5),
            daysFromNow(30),
            daysFromNow(200),
            "ACTIVE");
    fixtures
        .subscription(owner.office().getId())
        .status("TRIAL")
        .trial(event, daysFromNow(-3), daysFromNow(200))
        .insert();
    long agreementId =
        fixtures.startCustomerAgreement(
            owner.office().getId(),
            event,
            startPrice,
            daysFromNow(-1),
            daysFromNow(365),
            "APPROVED");
    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.priceVersion").value("2026-12-START"))
        .andExpect(jsonPath("$.nextChargeAmount").value(nullValue()))
        .andExpect(jsonPath("$.nextChargeAt").value(nullValue()))
        .andExpect(jsonPath("$.firstBillingScheduledAt").value(nullValue()))
        .andExpect(jsonPath("$.readiness.hasValidConsent").value(false))
        .andExpect(jsonPath("$.startCustomer.agreementId").value(agreementId))
        .andExpect(jsonPath("$.startCustomer.priceVersion").value("2026-12-START"))
        .andExpect(jsonPath("$.startCustomer.priceEndsAt").exists());
  }

  @Test
  void 구독이_아직_없으면_404_RESOURCE_NOT_FOUND이다() throws Exception {
    assertError(
        mockMvc.perform(getRequest(URL).apply(cookieOf(owner()))), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 다른_사무소의_구독은_보이지_않고_자기_사무소_구독만_준다() throws Exception {
    TestData.Staff other = owner();
    fixtures.subscription(other.office().getId()).status("PRE_PAYMENT").insert();
    TestData.Staff mine = owner();
    fixtures.subscription(mine.office().getId()).status("ENDED").endedAt(daysFromNow(-1)).insert();
    current(mine)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ENDED"))
        .andExpect(jsonPath("$.officeId").value(mine.office().getId()));
  }

  @Test
  void 대표만_조회할_수_있다() throws Exception {
    assertOwnerOnly(getRequest(URL));
  }

  @Test
  void 결과를_모르는_주문이_있는_미납_청구서는_확인_중으로_내보내고_재결제를_막는다() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId = pastDueSubscription(owner);
    long invoiceId = invoice(owner, subscriptionId, "FAILED", -31);
    failedAttempt(invoiceId, "NOT_FOUND");
    jdbcTemplate.update("UPDATE billing_invoice SET next_retry_at = now()");

    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canRetryPayment").value(false))
        .andExpect(jsonPath("$.latestInvoice.invoiceId").value(invoiceId))
        .andExpect(jsonPath("$.latestInvoice.status").value("VERIFYING"))
        .andExpect(jsonPath("$.latestInvoice.nextRetryAt").value(nullValue()))
        .andExpect(jsonPath("$.latestInvoice.lastFailureCategory").value(nullValue()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM billing_reconciliation_entry", Long.class))
        .isZero();

    jdbcTemplate.update("UPDATE billing_charge_attempt SET failure_reason = 'REJECT_CARD_PAYMENT'");
    current(owner)
        .andExpect(jsonPath("$.canRetryPayment").value(true))
        .andExpect(jsonPath("$.latestInvoice.status").value("FAILED"))
        .andExpect(jsonPath("$.latestInvoice.nextRetryAt").exists())
        .andExpect(jsonPath("$.latestInvoice.lastFailureCategory").value("OTHER"));
  }

  @Test
  void 첫_결제를_막는_보류는_최신_청구서가_아니어도_확인_중으로_내보낸다() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("PRE_PAYMENT")
            .prePaymentSince(daysFromNow(-3))
            .insert();
    long held = invoice(owner, subscriptionId, "CANCELLED", -31);
    failedAttempt(held, "UNKNOWN");
    long latest = invoice(owner, subscriptionId, "FAILED", -1);
    failedAttempt(latest, "REJECT_CARD_PAYMENT");

    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.latestInvoice.invoiceId").value(held))
        .andExpect(jsonPath("$.latestInvoice.status").value("VERIFYING"));
  }

  @Test
  void 이미_낸_청구서의_중복_승인_확인은_이번_미납_재결제를_막지_않는다() throws Exception {
    TestData.Staff owner = owner();
    long subscriptionId = pastDueSubscription(owner);
    long paid = invoice(owner, subscriptionId, "PAID", -61);
    failedAttempt(paid, "RELEASED_BY_OPERATOR");
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, pg_amount, status) VALUES (CURRENT_DATE, 'PG_QUERY', ?, ?,"
            + " ?, 39900, 'PG_ONLY')",
        "ORDER-HOLD-" + paid,
        paid,
        owner.office().getId());
    long latest = invoice(owner, subscriptionId, "FAILED", -31);
    failedAttempt(latest, "REJECT_CARD_PAYMENT");

    current(owner)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canRetryPayment").value(true))
        .andExpect(jsonPath("$.latestInvoice.invoiceId").value(latest))
        .andExpect(jsonPath("$.latestInvoice.status").value("FAILED"));
  }

  private long pastDueSubscription(TestData.Staff owner) {
    fixtures.billingCustomer(owner.office().getId(), "customer-" + owner.office().getId(), true);
    return fixtures
        .subscription(owner.office().getId())
        .status("PAST_DUE_GRACE")
        .period(daysFromNow(-31), daysFromNow(-1))
        .pastDueSince(daysFromNow(-1))
        .insert();
  }

  private long invoice(TestData.Staff owner, long subscriptionId, String status, long startDay) {
    long consent =
        fixtures.consent(
            subscriptionId, owner.user().getId(), owner.office().getId(), 39_900, 3_627, 39_900);
    return fixtures
        .invoice(owner.office().getId(), subscriptionId, consent)
        .status(status)
        .period(daysFromNow(startDay), daysFromNow(startDay + 30))
        .insert();
  }

  private void failedAttempt(long invoiceId, String reason) {
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, failure_category, failure_reason, pg_order_id,"
            + " idempotency_key, attempted_at) VALUES ('TEST', 'sairo-stub',"
            + " 'sairo-stub-credential', ?, 1, 'FAILED', 'OTHER', ?, ?, ?, now())",
        invoiceId,
        reason,
        "ORDER-HOLD-" + invoiceId,
        java.util.UUID.randomUUID().toString());
  }
}
