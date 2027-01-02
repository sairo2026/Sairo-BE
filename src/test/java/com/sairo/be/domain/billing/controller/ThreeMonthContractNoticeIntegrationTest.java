package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.Offer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.State;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.home.service.NotificationDeliveryService;
import com.sairo.be.domain.legal.service.SubprocessingConsentCopy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.billing.charging-started=true",
      "sairo.billing.flat-rate-paid-conversion-enabled=true",
      "sairo.billing.launch-offer-published=true",
      "sairo.billing.refund-subscription-end-enabled=true",
      "sairo.billing.launch-paid-promotion-statement-version=V2",
      "sairo.billing.public-live-billing-enabled=false",
      "sairo.billing.launch-paid-promotion-enabled=false",
      "sairo.billing.launch-promotion-enabled=false",
      "sairo.billing.launch-conversion-notice-enabled=false",
      "sairo.billing.launch-trial-entitlement-enabled=false",
      "sairo.billing.legacy-purchase-enabled=false",
      "sairo.billing.flat-rate-contract-confirmation-enabled=false",
      "sairo.billing.flat-rate-general-first-paid-enabled=false",
      "sairo.billing.flat-rate-quote-acceptance-enabled=false",
      "sairo.billing.revoked-office-settlement-enabled=false",
      "sairo.billing.held-order-release-enabled=false",
      "sairo.billing.held-auto-charge-release-enabled=false",
      "sairo.privacy.subprocessing-consent.enabled=true",
      "sairo.privacy.subprocessing-consent.launch-guard=true",
      "sairo.privacy.subprocessing-consent.customer-email-gate=true",
      "sairo.privacy.subprocessing-consent.post-grace-policy=RESTRICT_NEW_CUSTOMER_DATA_WRITES",
      "sairo.privacy.subprocessing-consent.effective-on=2026-12-01",
      "sairo.privacy.subprocessing-consent.grace-ends-on=2026-12-31"
    })
@Import(ThreeMonthContractNoticeIntegrationTest.OffsetClockConfig.class)
class ThreeMonthContractNoticeIntegrationTest extends OpsConsoleTestBase {

  static final class OffsetClock extends Clock {
    private volatile Duration offset = Duration.ZERO;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.now().plus(offset);
    }

    void moveTo(Instant target) {
      offset = Duration.between(Instant.now(), target);
    }

    void reset() {
      offset = Duration.ZERO;
    }
  }

  @TestConfiguration
  static class OffsetClockConfig {
    @Bean
    @Primary
    OffsetClock offsetClock() {
      return new OffsetClock();
    }
  }

  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final String PROMOTION = "/api/subscriptions/launch-paid-promotion";
  private static final String SUBPROCESSING = "/api/offices/current/subprocessing-consent";
  private static final List<Long> NOTICE_DAYS = List.of(30L, 14L, 7L, 1L);

  @Autowired private OffsetClock offsetClock;
  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private BillingJobService billingJob;
  @Autowired private NotificationDeliveryService notificationDelivery;
  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private LiveChargingGuard liveChargingGuard;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  private Object originalLiveKey;

  enum Subprocessing {
    NEVER_AGREED,
    WITHDRAWN,
    AGREED
  }

  record Owner(TestData.Staff staff, long officeId, long subscriptionId) {
    StaffPrincipal principal() {
      return staff.principal();
    }
  }

  record Paid(Owner office, ZonedDateTime startsAt) {
    Instant freeEnd() {
      return startsAt.plusMonths(4).toInstant();
    }
  }

  @BeforeEach
  void chargeOnlyOfficesOpenedOneByOne() {
    paymentGateway.reset();
    originalLiveKey = ReflectionTestUtils.getField(liveChargingGuard, "liveKey");
    ReflectionTestUtils.setField(liveChargingGuard, "liveKey", true);
  }

  @AfterEach
  void restore() {
    ReflectionTestUtils.setField(liveChargingGuard, "liveKey", originalLiveKey);
    offsetClock.reset();
    paymentGateway.reset();
  }

  @ParameterizedTest
  @CsvSource({
    "NEVER_AGREED,01-04T10:00:00+09:00",
    "NEVER_AGREED,12-31T12:00:00+09:00",
    "WITHDRAWN,12-31T12:00:00+09:00",
    "AGREED,01-04T10:00:00+09:00"
  })
  void allFourNoticesAreSentWhateverTheSubprocessingConsentIs(
      Subprocessing consent, String firstPaidOn) throws Exception {
    Paid paid = paidOn(firstPaidOn);
    Owner office = paid.office();
    assertThat(ReflectionTestUtils.getField(billingJob, "launchConversionNoticeEnabled"))
        .isEqualTo(false);
    bring(office, consent);
    assertCustomerWrites(office, consent);

    List<Long> sentOn = new ArrayList<>();
    for (long days = 32; days >= 1; days--) {
      Instant due = paid.freeEnd().minus(days, ChronoUnit.DAYS);
      long before = notices(office);
      runJobsAt(due.minusSeconds(60));
      assertThat(notices(office)).as("%d일 전이 되기 1분 전", days).isEqualTo(before);
      runJobsAt(due);
      long after = notices(office);
      runJobsAt(due.plus(12, ChronoUnit.HOURS));
      assertThat(notices(office)).as("%d일 전 반복 실행", days).isEqualTo(after);
      assertThat(mailedNotices(office)).as("%d일 전 메일", days).isEqualTo(after);
      for (long sent = before; sent < after; sent++) {
        sentOn.add(days);
      }
    }
    assertThat(sentOn).isEqualTo(NOTICE_DAYS);
    assertCustomerWrites(office, consent);

    runJobsAt(paid.freeEnd());
    runJobsAt(paid.freeEnd().plus(1, ChronoUnit.DAYS));
    assertThat(notices(office)).isEqualTo(4);
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    assertThat(amounts()).containsExactly(29500L);
  }

  @ParameterizedTest
  @CsvSource({"NEVER_AGREED", "WITHDRAWN"})
  void anOwnerWithoutSubprocessingConsentCanAgreeToTheNormalPrice(Subprocessing consent)
      throws Exception {
    Paid paid = paidOn("12-31T12:00:00+09:00");
    Owner office = paid.office();
    bring(office, consent);
    long consentEvents = subprocessingEvents(office);
    runJobsAt(paid.freeEnd().minus(30, ChronoUnit.DAYS));
    assertThat(notices(office)).isOne();
    assertCustomerWrites(office, consent);

    JsonNode offered = read(PROMOTION, office);
    assertThat(offered.get("reconsentRequired").booleanValue()).isTrue();
    assertThat(offered.get("schedule").get("renewalConsentRecorded").booleanValue()).isFalse();
    JsonNode agreed = send(PROMOTION + "/consent", renewalConsent(offered), office);
    assertThat(agreed.get("schedule").get("renewalConsentRecorded").booleanValue()).isTrue();
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'",
                office.officeId()))
        .isOne();
    assertThat(subprocessingEvents(office)).isEqualTo(consentEvents);
    assertCustomerWrites(office, consent);

    for (long days : NOTICE_DAYS) {
      runJobsAt(paid.freeEnd().minus(days, ChronoUnit.DAYS).plusSeconds(60));
    }
    assertThat(notices(office)).isOne();
    assertThat(amounts()).containsExactly(29500L);
    runJobsAt(paid.freeEnd());
    runJobsAt(paid.freeEnd().plus(1, ChronoUnit.DAYS));
    assertThat(amounts()).containsExactly(29500L, 59000L);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  private void bring(Owner office, Subprocessing consent) throws Exception {
    if (consent == Subprocessing.NEVER_AGREED) {
      assertThat(subprocessingEvents(office)).isZero();
      return;
    }
    send(
        SUBPROCESSING,
        "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\",\"copyVersion\":\""
            + SubprocessingConsentCopy.VERSION
            + "\",\"purposeCodes\":[\"SERVICE_INFRA\"]}",
        office);
    if (consent == Subprocessing.WITHDRAWN) {
      send(SUBPROCESSING + "/withdrawals", "{\"purposeCodes\":[\"SERVICE_INFRA\"]}", office);
    }
  }

  private void assertCustomerWrites(Owner office, Subprocessing consent) throws Exception {
    boolean blocked = consent != Subprocessing.AGREED;
    assertThat(read(SUBPROCESSING, office).get("restricted").booleanValue()).isEqualTo(blocked);
    if (blocked) {
      assertError(
          post("/api/customers", "{}", session(office)), ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    }
  }

  private Cookie session(Owner office) {
    Instant now = offsetClock.instant();
    return sessions.cookie(sessions.createMemberSession(office.principal(), now, now));
  }

  private JsonNode read(String path, Owner office) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(get(path).cookie(session(office))).andExpect(status().isOk()).andReturn());
  }

  private JsonNode send(String path, String body, Owner office) throws Exception {
    return AuthFlowSupport.json(
        post(path, body, session(office)).andExpect(status().isOk()).andReturn());
  }

  private static String renewalConsent(JsonNode offered) {
    JsonNode contract = offered.get("contract");
    JsonNode consent = offered.get("consent");
    return "{\"contractId\":"
        + contract.get("contractId")
        + ",\"termsVersion\":"
        + consent.get("termsVersion")
        + ",\"monthlyAmountWon\":"
        + contract.get("monthlyAmountWon")
        + ",\"firstPaymentAmountWon\":"
        + contract.get("firstPaymentAmountWon")
        + ",\"statementHash\":"
        + consent.get("statementHash")
        + ",\"confirmed\":true,\"refundTermsAcknowledged\":true,\"expectedCardRegisteredAt\":"
        + consent.get("cardRegisteredAt")
        + "}";
  }

  private Paid paidOn(String monthDayAndTime) {
    seedThreeMonthPolicy();
    publishPrices();
    publishSubprocessingDocuments();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    offsetClock.moveTo(upcoming(monthDayAndTime));
    Offer offer = promotions.status(principal, PlanCode.PRO).offer();
    assertThat(offer.freeMonths()).isEqualTo(3);
    PromotionStatus contracted = promotions.contract(principal, contractRequest(offer), null);
    assertThat(promotions.consent(principal, consentRequest(contracted), null).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    var terms = billingQueries.findFlatRateTerms(office.officeId()).orElseThrow();
    var promotion = billingQueries.findLaunchPaidPromotionTerms(office.officeId()).orElseThrow();
    directPayment.firstPayment(
        principal,
        new FirstPaymentRequest(
            terms.contractId(), terms.priceRevision(), promotion.firstPaymentAmountWon()));
    assertThat(amounts()).containsExactly(29500L);
    Map<String, Object> benefit =
        jdbcTemplate.queryForMap(
            "SELECT paid_period_starts_at, free_period_ends_at"
                + " FROM billing_launch_paid_promotion_benefit WHERE office_id = ?",
            office.officeId());
    Paid paid = new Paid(office, instant(benefit, "paid_period_starts_at").atZone(SEOUL));
    assertThat(instant(benefit, "free_period_ends_at")).isEqualTo(paid.freeEnd());
    return paid;
  }

  private void runJobsAt(Instant at) {
    offsetClock.moveTo(at);
    billingJob.runAll(at);
    offsetClock.moveTo(at.plusSeconds(1));
    notificationDelivery.deliverDue();
  }

  private List<Long> amounts() {
    return paymentGateway.charges().stream().map(charge -> charge.amount()).toList();
  }

  private String subscriptionStatus(Owner office) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, office.subscriptionId());
  }

  private long subprocessingEvents(Owner office) {
    return count(
        "SELECT count(*) FROM office_subprocessing_consent_event WHERE office_id = ?",
        office.officeId());
  }

  private long notices(Owner office) {
    return count(
        "SELECT count(*) FROM notification WHERE office_id = ? AND recipient_user_id = ?"
            + " AND notification_type = 'PLAN_CHANGED'"
            + " AND message LIKE '%그 전에 구독 화면에서 동의해%'",
        office.officeId(), office.staff().user().getId());
  }

  private long mailedNotices(Owner office) {
    return count(
        "SELECT count(*) FROM notification_delivery d JOIN notification n"
            + " ON n.id = d.notification_id WHERE n.office_id = ? AND d.channel = 'EMAIL'"
            + " AND d.event_code = 'LAUNCH_RENEWAL_CONSENT' AND d.status = 'DELIVERED'",
        office.officeId());
  }

  private static Instant instant(Map<String, Object> row, String column) {
    return ((Timestamp) row.get(column)).toInstant();
  }

  private void seedThreeMonthPolicy() {
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment,
               eligible_plan_codes, exclude_special_targets, public_visible, public_title,
               public_description, evidence_reference, proposed_at, approved_at)
          VALUES (?, 'SCHEDULE', now() - interval '2 days', now() - interval '1 day',
                  now() + interval '2 years', 50, 3, ARRAY['PERSONAL', 'PRO', 'BUSINESS'], true,
                  true, '출시 유료 혜택', '첫 달 반값, 이후 3개월 무료', ?, now(), now())
          """,
          LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM,
          "REPRESENTATIVE_DIRECTIVE_20261206");
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_paid_promotion_policy_revision"
              + " ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    }
  }

  private void publishSubprocessingDocuments() {
    long publisher = operator("Publisher", OperatorRole.BILLING).id();
    for (String type : List.of("PROCESSING_OUTSOURCING", "SUBPROCESSORS")) {
      jdbcTemplate.update(
          "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
              + " requires_consent, effective_at, published_at, created_by_operator_id,"
              + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, '2.0',"
              + " 'PUBLISHED', ?, '요약', true, now() - interval '2 hours', now(), ?, ?, ?)",
          type,
          type + " 2.0 본문",
          publisher,
          publisher,
          publisher);
    }
  }

  private void publishPrices() {
    new BillingFixtures(jdbcTemplate).purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT p.code, 1, p.member_limit, p.monthly_amount_won, true, 1000, t.terms_code,
               t.terms_version, t.content_hash,
               greatest(t.effective_at, now() - interval '1 minute'), 'QA-PRICE'
          FROM billing_seat_plan p
          CROSS JOIN terms_catalog t
         WHERE p.code IN ('PERSONAL', 'PRO', 'BUSINESS') AND t.terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
  }

  private Owner office() {
    TestData.Staff staff = verifiedStaff(OfficeMembershipRole.OWNER);
    long officeId = staff.office().getId();
    Instant now =
        jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    jdbcTemplate.update(
        """
        INSERT INTO office_registration
            (applicant_user_id, entity_type, registration_authority, real_estate_license_number,
             business_registration_number, requested_office_name, requested_representative_name,
             requested_representative_phone, requested_address, applicant_registration_relation,
             status, resulting_office_id, reviewed_at)
        SELECT ?, entity_type, registration_authority, real_estate_license_number,
               business_registration_number, name, representative_name, representative_phone,
               address, 'OWNER', 'APPROVED', id, ?
          FROM office WHERE id = ?
        """,
        staff.user().getId(),
        Timestamp.from(now.minusSeconds(5)),
        officeId);
    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    long subscriptionId =
        fixtures.subscription(officeId).status("PRE_PAYMENT").prePaymentSince(now).insert();
    fixtures.billingCustomerWithKey(
        officeId, "customer-key-" + officeId, billingKeyCipher.encrypt("plain-billing-key-1"));
    assertThat(liveChargingGuard.officeAllowed(officeId)).isFalse();
    assertThat(liveChargingGuard.officeAllowedForScheduledRun(officeId)).isFalse();
    recordOpening(officeId, "OPEN");
    assertThat(liveChargingGuard.officeAllowed(officeId)).isTrue();
    assertThat(liveChargingGuard.officeAllowedForScheduledRun(officeId)).isTrue();
    return new Owner(staff, officeId, subscriptionId);
  }

  private void recordOpening(long officeId, String action) {
    jdbcTemplate.update(
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, 'TEST')",
        officeId,
        action,
        operator("Opener", OperatorRole.BILLING).id());
  }

  private static Instant upcoming(String monthDayAndTime) {
    Instant now = Instant.now();
    OffsetDateTime thisYear =
        OffsetDateTime.parse(now.atZone(SEOUL).getYear() + "-" + monthDayAndTime);
    return (thisYear.toInstant().isAfter(now) ? thisYear : thisYear.plusYears(1)).toInstant();
  }

  private static ContractRequest contractRequest(Offer offer) {
    return new ContractRequest(
        offer.planCode(),
        offer.policyRevisionId(),
        offer.monthlyAmountWon(),
        offer.firstPaymentAmountWon(),
        offer.discountPercent(),
        offer.freeMonths(),
        offer.memberLimit(),
        offer.termsVersion(),
        offer.termsContentHash(),
        offer.statementHash(),
        true,
        true);
  }

  private static ConsentRequest consentRequest(PromotionStatus status) {
    return new ConsentRequest(
        status.contract().contractId(),
        status.consent().termsVersion(),
        status.contract().monthlyAmountWon(),
        status.contract().firstPaymentAmountWon(),
        status.consent().statementHash(),
        true,
        true,
        status.consent().cardRegisteredAt());
  }
}
