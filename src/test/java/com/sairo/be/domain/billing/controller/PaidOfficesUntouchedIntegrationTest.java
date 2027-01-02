package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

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
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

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
@Import(PaidOfficesUntouchedIntegrationTest.OffsetClockConfig.class)
class PaidOfficesUntouchedIntegrationTest extends OpsConsoleTestBase {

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
  private static final Set<String> RUN_RECORDS =
      Set.of("system_job_run", "billing_reconciliation_entry");

  @Autowired private OffsetClock offsetClock;
  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private BillingJobService billingJob;
  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private LiveChargingGuard liveChargingGuard;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  private Object originalLiveKey;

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

  @Test
  void theBillingCycleChangesNothingForPaidOfficesInTheirFreePeriod() {
    Paid first = paidOn("12-31T12:00:00+09:00");
    withoutServicePeriod(first.office());
    Paid second = payLater(Duration.ofHours(30));
    List<Paid> paid = List.of(first, second);
    for (Paid office : paid) {
      assertThat(subscriptionStatus(office.office())).isEqualTo("ACTIVE");
      assertThat(cancellations(office.office())).isZero();
    }
    List<Long> charged = amounts();
    Map<String, String> before = rows();

    for (Instant at = second.startsAt().toInstant().plus(1, ChronoUnit.HOURS);
        at.isBefore(first.freeEnd().minus(30, ChronoUnit.DAYS));
        at = at.plus(3, ChronoUnit.DAYS)) {
      offsetClock.moveTo(at);
      billingJob.runAll(at);
      assertThat(changedSince(before)).as("%s", at).isSubsetOf(RUN_RECORDS);
    }

    assertThat(amounts()).isEqualTo(charged).containsExactly(29500L, 29500L);
  }

  @Test
  void clearingEarlierCancellationsTouchesOnlyTheSubscriptionThatWasPaidAgain() {
    Paid first = paidOn("12-31T12:00:00+09:00");
    withoutServicePeriod(first.office());
    Paid second = payLater(Duration.ofHours(30));
    Map<String, String> before = rows();
    for (Instant at = second.startsAt().toInstant();
        at.isBefore(second.freeEnd().plus(3, ChronoUnit.DAYS));
        at = at.plus(1, ChronoUnit.DAYS)) {
      assertThat(billingQueries.revokeCancellationsBeforeRestart(null, at)).isZero();
    }
    assertThat(changedSince(before)).isEmpty();

    Instant now = second.startsAt().toInstant().plus(1, ChronoUnit.DAYS);
    Owner restarted = paidAgainAfterCancelling(now);
    before = rows();

    assertThat(billingQueries.revokeCancellationsBeforeRestart(null, now)).isOne();

    assertThat(changedSince(before)).containsExactly("subscription_cancellation");
    assertThat(cancellations(restarted)).isZero();
    assertThat(billingQueries.revokeCancellationsBeforeRestart(null, now)).isZero();
  }

  @Test
  void aCancellationReservedInTheFreePeriodStillEndsTheSubscriptionWithoutACharge() {
    Paid paid = paidOn("12-31T12:00:00+09:00");
    Owner office = paid.office();
    Instant requestedAt = paid.startsAt().plusDays(40).toInstant();
    insertCancellation(office, requestedAt, paid.freeEnd());

    for (Instant at = requestedAt; at.isBefore(paid.freeEnd()); at = at.plus(10, ChronoUnit.DAYS)) {
      offsetClock.moveTo(at);
      billingJob.runAll(at);
      assertThat(cancellations(office)).isOne();
      assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    }
    Instant after = paid.freeEnd().plusSeconds(60);
    offsetClock.moveTo(after);
    billingJob.runAll(after);

    assertThat(cancellations(office)).isOne();
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    assertThat(amounts()).containsExactly(29500L);
  }

  private Map<String, String> rows() {
    Map<String, String> rows = new TreeMap<>();
    for (String table :
        jdbcTemplate.queryForList(
            "SELECT tablename FROM pg_tables WHERE schemaname = 'public'", String.class)) {
      rows.put(
          table,
          jdbcTemplate.queryForObject(
              "SELECT md5(coalesce(string_agg(t::text, '|' ORDER BY t::text), '')) FROM public.\""
                  + table
                  + "\" t",
              String.class));
    }
    assertThat(rows).containsKeys("subscription", "subscription_cancellation", "billing_invoice");
    return rows;
  }

  private List<String> changedSince(Map<String, String> before) {
    Map<String, String> now = rows();
    return now.keySet().stream().filter(t -> !now.get(t).equals(before.get(t))).toList();
  }

  private long cancellations(Owner office) {
    return count(
        "SELECT count(*) FROM subscription_cancellation WHERE subscription_id = ?"
            + " AND revoked_at IS NULL",
        office.subscriptionId());
  }

  private void insertCancellation(Owner office, Instant requestedAt, Instant effectiveAt) {
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        office.subscriptionId(),
        Timestamp.from(requestedAt),
        Timestamp.from(effectiveAt),
        office.principal().membershipId());
  }

  private Owner paidAgainAfterCancelling(Instant now) {
    Owner office = office();
    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    Instant start = now.minus(2, ChronoUnit.DAYS);
    Instant end = now.plus(26, ChronoUnit.DAYS);
    long consentId =
        fixtures.consent(
            office.subscriptionId(),
            office.staff().user().getId(),
            office.officeId(),
            39_900,
            3_627,
            39_900,
            start);
    long invoiceId =
        fixtures
            .invoice(office.officeId(), office.subscriptionId(), consentId)
            .period(start, end)
            .insert();
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_order_id, idempotency_key, attempted_at)"
            + " VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, 'SUCCESS', ?, ?, ?)",
        invoiceId,
        "ORD-" + invoiceId + "-001",
        UUID.randomUUID().toString(),
        Timestamp.from(start.plusSeconds(60)));
    insertCancellation(office, start, start);
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ACTIVE', current_period_start = ?,"
            + " current_period_end = ?, cycle_anchor_at = ?, pre_payment_since = NULL"
            + " WHERE id = ?",
        Timestamp.from(start),
        Timestamp.from(end),
        Timestamp.from(start),
        office.subscriptionId());
    return office;
  }

  private void withoutServicePeriod(Owner office) {
    jdbcTemplate.execute(
        "ALTER TABLE billing_invoice DISABLE TRIGGER billing_guard_first_paid_service_period");
    try {
      assertThat(
              jdbcTemplate.update(
                  "UPDATE billing_invoice SET service_period_end = NULL WHERE office_id = ?",
                  office.officeId()))
          .isOne();
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_invoice ENABLE TRIGGER billing_guard_first_paid_service_period");
    }
  }

  private Paid paidOn(String monthDayAndTime) {
    seedThreeMonthPolicy();
    publishPrices();
    publishSubprocessingDocuments();
    Owner office = office();
    offsetClock.moveTo(upcoming(monthDayAndTime));
    return pay(office);
  }

  private Paid payLater(Duration after) {
    Instant now = offsetClock.instant();
    Owner office = office();
    offsetClock.moveTo(now.plus(after));
    return pay(office);
  }

  private Paid pay(Owner office) {
    StaffPrincipal principal = office.principal();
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
    assertThat(amounts()).last().isEqualTo(29500L);
    Map<String, Object> benefit =
        jdbcTemplate.queryForMap(
            "SELECT paid_period_starts_at, free_period_ends_at"
                + " FROM billing_launch_paid_promotion_benefit WHERE office_id = ?",
            office.officeId());
    Paid paid = new Paid(office, instant(benefit, "paid_period_starts_at").atZone(SEOUL));
    assertThat(instant(benefit, "free_period_ends_at")).isEqualTo(paid.freeEnd());
    return paid;
  }

  private List<Long> amounts() {
    return paymentGateway.charges().stream().map(charge -> charge.amount()).toList();
  }

  private String subscriptionStatus(Owner office) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, office.subscriptionId());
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
