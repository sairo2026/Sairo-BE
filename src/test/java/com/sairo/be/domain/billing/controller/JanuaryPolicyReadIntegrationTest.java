package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.Offer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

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
      "sairo.billing.flat-rate-quote-acceptance-enabled=false"
    })
class JanuaryPolicyReadIntegrationTest extends OpsConsoleTestBase {

  private static final String POLICIES = "/api/ops/launch-paid-promotion-policies";
  private static final int DRAFT = 1;
  private static final int EFFECTIVE = 2;
  private static final int WINDOW_END = 3;
  private static final int PROGRAM = 4;
  private static final int TRIAL = 5;
  private static final int PRICES = 6;
  private static final int ONE_MONTH = 7;
  private static final int OPENINGS = 8;
  private static final int PAYING = 9;

  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private TransactionTemplate transactionTemplate;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  private String query;

  record Owner(TestData.Staff staff, long officeId) {
    StaffPrincipal principal() {
      return staff.principal();
    }
  }

  @Test
  void theReadTellsWhatToApproveAndWhatChangedByTheApproval() throws Exception {
    String file =
        new ClassPathResource("billing/january-policy-read.sql")
            .getContentAsString(StandardCharsets.UTF_8);
    assertThat(file.toLowerCase()).doesNotContainPattern("\\b(insert|update|delete|grant)\\b");
    Instant closes = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String[] statements =
        file.replace("timestamptz '2027-02-01 00:00+09'", "timestamptz '" + closes + "'")
            .split(";");
    assertThat(statements[0]).contains(closes.toString());
    query = statements[0];
    paymentGateway.reset();
    seedThreeMonthPolicy();
    publishPrices();
    Owner first = paid();
    Owner second = paid();
    replica(
        "UPDATE billing_launch_paid_promotion_policy_revision SET application_ends_at = now()"
            + " WHERE evidence_reference = ?",
        "REPRESENTATIVE_DIRECTIVE_20261206");

    assertThat(stopped("before_approval")).containsExactly(DRAFT);

    Cookie representative =
        sessionOf(
            operator("대표", OperatorRole.REPRESENTATIVE, OperatorRole.OPS, OperatorRole.BILLING));
    stepUp(representative);
    Instant effective = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
    String january =
        """
        {"programCode":"%s","action":"SCHEDULE","effectiveAt":"%s","applicationStartsAt":"%s",
         "applicationEndsAt":"%s","firstPaymentDiscountPercent":50,"freeMonthsAfterFirstPayment":1,
         "eligiblePlanCodes":["PERSONAL","PRO","BUSINESS"],"capacity":null,
         "firstPaymentDeadlineAt":null,"excludeSpecialTargets":true,"publicVisible":true,
         "publicTitle":"신규 혜택","publicDescription":"첫 달 반값, 이후 1개월 무료",
         "internalDescription":"격리 시험","evidenceReference":"ONE-MONTH"}
        """
            .formatted(
                LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM, effective, effective, closes);
    long id =
        json(post(POLICIES, january, representative).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();

    Map<Integer, Map<String, Object>> before = read();
    assertThat(before).hasSize(11);
    assertThat(stopped("before_approval")).isEmpty();
    assertThat(stopped("after_approval")).contains(DRAFT, EFFECTIVE, WINDOW_END);
    assertThat(before.get(PRICES).get("detail"))
        .isEqualTo("PERSONAL 39000/19500, PRO 59000/29500, BUSINESS 79000/39500");
    assertDraftStops(id, "free_months_after_first_payment = 3", DRAFT);
    assertDraftStops(id, "first_payment_discount_percent = 40", DRAFT);
    assertDraftStops(id, "application_ends_at = application_ends_at + interval '1 day'", DRAFT);
    assertDraftStops(id, "public_visible = false", DRAFT);
    assertDraftStops(id, "eligible_plan_codes = ARRAY['PRO']", DRAFT);
    assertDraftStops(id, "program_code = 'LAUNCH_PAID_OTHER'", DRAFT, PROGRAM);
    assertDraftStops(
        id,
        "effective_at = (SELECT effective_at FROM billing_launch_paid_promotion_policy_revision"
            + " WHERE evidence_reference = 'REPRESENTATIVE_DIRECTIVE_20261206'"
            + " ORDER BY id DESC LIMIT 1)",
        DRAFT);
    assertDraftStops(id, "effective_at = now() + interval '1 hour'", DRAFT);

    post(POLICIES + "/" + id + "/approve", january, representative).andExpect(status().isOk());

    Map<Integer, Map<String, Object>> after = read();
    assertThat(stopped("after_approval")).isEmpty();
    assertThat(stopped("before_approval")).containsExactly(DRAFT, EFFECTIVE);
    for (int same = OPENINGS; same <= 11; same++) {
      assertThat(after.get(same)).isEqualTo(before.get(same));
    }
    assertThat(jdbcTemplate.queryForList(statements[1]))
        .hasSize((int) count("SELECT count(*) FROM billing_launch_paid_promotion_policy_revision"));

    assertStops("after_approval", policy("action = 'PAUSE'"), id, EFFECTIVE, WINDOW_END);
    assertStops(
        "after_approval",
        policy("application_ends_at = application_ends_at + interval '1 day'"),
        id,
        EFFECTIVE,
        WINDOW_END);
    assertStops(
        "after_approval",
        "INSERT INTO trial_event (name, starts_at, ends_at, office_created_during,"
            + " first_application_during, status, approved_by_operator_id,"
            + " created_by_operator_id, free_end_mode, audience)"
            + " SELECT '일반 체험', now() - interval '1 day', now() + interval '1 day', false,"
            + " false, 'ACTIVE', id, id, 'DURATION', 'GENERAL' FROM operator_account"
            + " ORDER BY id LIMIT ?",
        1,
        TRIAL);
    assertStops(
        "after_approval",
        "UPDATE subscription SET current_period_end = current_period_end + interval '1 day'"
            + " WHERE office_id = ?",
        second.officeId(),
        PAYING);
    assertStops(
        "after_approval",
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " SELECT office_id, 'CLOSE', operator_id, 'TEST' FROM"
            + " billing_live_office_opening_event WHERE office_id = ?",
        first.officeId(),
        PAYING);

    Owner newcomer = office();
    Offer offer = promotions.status(newcomer.principal(), PlanCode.PRO).offer();
    assertThat(offer.freeMonths()).isOne();
    promotions.contract(newcomer.principal(), contractRequest(offer), null);
    Map<Integer, Map<String, Object>> sold = read();
    assertThat(stopped("after_approval")).containsExactly(ONE_MONTH);
    assertThat(sold.get(ONE_MONTH).get("detail")).isEqualTo("1건");
    assertThat(sold.get(OPENINGS).get("detail")).isNotEqualTo(after.get(OPENINGS).get("detail"));
    for (int same = PAYING; same <= 11; same++) {
      assertThat(sold.get(same)).isEqualTo(after.get(same));
    }
  }

  private Map<Integer, Map<String, Object>> read() {
    return jdbcTemplate.queryForList(query).stream()
        .collect(
            Collectors.toMap(
                row -> ((Number) row.get("no")).intValue(),
                row -> row,
                (left, right) -> left,
                TreeMap::new));
  }

  private List<Integer> stopped(String column) {
    return read().entrySet().stream()
        .filter(row -> !List.of("통과", "견줌", "해당 없음").contains(row.getValue().get(column)))
        .map(Map.Entry::getKey)
        .toList();
  }

  private void assertDraftStops(long id, String change, Integer... expected) {
    assertStops("before_approval", policy(change), id, expected);
  }

  private static String policy(String change) {
    return "UPDATE billing_launch_paid_promotion_policy_revision SET " + change + " WHERE id = ?";
  }

  private void assertStops(String column, String sql, Object argument, Integer... expected) {
    List<Integer> found =
        transactionTemplate.execute(
            tx -> {
              tx.setRollbackOnly();
              jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
              assertThat(jdbcTemplate.update(sql, argument)).isPositive();
              return stopped(column);
            });
    assertThat(found).containsExactly(expected);
  }

  private void replica(String sql, Object... args) {
    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
          assertThat(jdbcTemplate.update(sql, args)).isPositive();
        });
  }

  private Owner paid() {
    Owner office = office();
    StaffPrincipal principal = office.principal();
    Offer offer = promotions.status(principal, PlanCode.PRO).offer();
    PromotionStatus contracted = promotions.contract(principal, contractRequest(offer), null);
    promotions.consent(principal, consentRequest(contracted), null);
    var terms = billingQueries.findFlatRateTerms(office.officeId()).orElseThrow();
    var promotion = billingQueries.findLaunchPaidPromotionTerms(office.officeId()).orElseThrow();
    directPayment.firstPayment(
        principal,
        new FirstPaymentRequest(
            terms.contractId(), terms.priceRevision(), promotion.firstPaymentAmountWon()));
    return office;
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
    fixtures.subscription(officeId).status("PRE_PAYMENT").prePaymentSince(now).insert();
    fixtures.billingCustomerWithKey(
        officeId, "customer-key-" + officeId, billingKeyCipher.encrypt("plain-billing-key-1"));
    recordOpening(officeId, "OPEN");
    return new Owner(staff, officeId);
  }

  private void recordOpening(long officeId, String action) {
    jdbcTemplate.update(
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, 'TEST')",
        officeId,
        action,
        operator("Opener", OperatorRole.BILLING).id());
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
        true);
  }
}
