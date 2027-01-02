package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
class PayingOfficesReadyQueryIntegrationTest extends OpsConsoleTestBase {

  private static final String OPEN = "개별 개방이 열려 있음";
  private static final String CONTRACT = "계약이 살아 있고 무료 기간이 남음";
  private static final String CARD = "결제 카드가 있음";
  private static final String EMAIL = "대표가 한 명이고 이메일을 인증함";
  private static final String SEATS = "구성원 수가 한도 안에 있음";
  private static final String CANCELLATION = "해지 예약이 없음";
  private static final String TERMS = "다시 동의할 약관이 없음";
  private static final String COMING_TERMS = "무료 기간이 끝나기 전에 재동의 약관이 새로 시행되지 않음";

  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private TransactionTemplate transactionTemplate;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  private String query;

  record Owner(TestData.Staff staff, long officeId, long subscriptionId) {
    StaffPrincipal principal() {
      return staff.principal();
    }
  }

  @Test
  void eachBlockerStopsOnlyItsOwnCheckOfItsOwnOffice() throws Exception {
    String file =
        new ClassPathResource("billing/paying-offices-ready.sql")
            .getContentAsString(StandardCharsets.UTF_8);
    query = file.substring(0, file.indexOf(';'));
    assertThat(file.toLowerCase()).doesNotContainPattern("\\b(insert|update|delete|grant)\\b");
    paymentGateway.reset();
    seedThreeMonthPolicy();
    publishPrices();
    Owner first = paid();
    Owner second = paid();
    String mark = mark(second);
    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
          jdbcTemplate.update(
              "UPDATE billing_customer SET billing_key_pg_environment = 'LIVE',"
                  + " billing_key_pg_merchant_id = 'merchant',"
                  + " billing_key_pg_credential_ref = 'credential'");
        });

    List<Map<String, Object>> ready = jdbcTemplate.queryForList(query);
    assertThat(ready).hasSize(17);
    assertThat(ready).allSatisfy(row -> assertThat(row.get("result")).isEqualTo("통과"));
    assertThat(ready).extracting(row -> row.get("mark")).contains("전체", mark(first), mark);

    assertStops(
        mark,
        CARD,
        "멈춤",
        "UPDATE billing_customer SET billing_key_pg_environment = 'TEST' WHERE office_id = ?",
        second.officeId());
    assertStops(
        mark, CARD, "멈춤", "DELETE FROM billing_customer WHERE office_id = ?", second.officeId());
    assertStops(
        mark,
        EMAIL,
        "멈춤",
        "UPDATE app_user SET email_verified_at = NULL WHERE id = ?",
        userId(second));
    assertStops(
        mark,
        CANCELLATION,
        "멈춤",
        "INSERT INTO subscription_cancellation"
            + " (subscription_id, effective_at, cancelled_by_membership_id)"
            + " VALUES (?, now() + interval '1 month', ?)",
        second.subscriptionId(),
        second.staff().membership().getId());
    assertStops(
        mark,
        OPEN,
        "멈춤",
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " SELECT office_id, 'CLOSE', operator_id, 'TEST' FROM"
            + " billing_live_office_opening_event WHERE office_id = ?",
        second.officeId());
    assertStops(
        mark,
        CONTRACT,
        "멈춤",
        "UPDATE office SET closed_at = now() WHERE id = ?",
        second.officeId());
    assertStops(
        mark,
        SEATS,
        "멈춤",
        "WITH added AS (INSERT INTO app_user (name, kakao_provider_key)"
            + " SELECT '합성 구성원', 'synthetic-' || n FROM generate_series(1, (SELECT member_limit"
            + " FROM billing_flat_rate_contract WHERE office_id = ?)) n RETURNING id)"
            + " INSERT INTO office_membership (office_id, user_id, role, status, approved_at)"
            + " SELECT ?, id, 'AGENT', 'APPROVED', now() FROM added",
        second.officeId(),
        second.officeId());

    agreeToTerms(first, "TOS", "9.0");
    String terms =
        "INSERT INTO terms_catalog (terms_code, terms_version, title, category, required,"
            + " document_url, content_hash, effective_at, display_context, reconsent_required)"
            + " SELECT 'TOS', ?, '이용약관', 'TERMS', true, '/legal/terms', content_hash,"
            + " now() + CAST(? AS interval), 'SIGNUP', true FROM terms_catalog"
            + " WHERE terms_code = 'SUBSCRIPTION_PURCHASE'";
    assertStops(mark, TERMS, "멈춤", terms, "9.0", "-1 hour");
    agreeToTerms(first, "TOS", "1.2");
    assertStops(mark, TERMS, "확인", terms, "1.2", "-1 hour");
    assertThat(changedBy(terms, "9.1", "1 month"))
        .containsExactlyInAnyOrder(
            mark(first) + "|" + COMING_TERMS + "|확인", mark + "|" + COMING_TERMS + "|확인");
    assertThat(changedBy(terms, "9.1", "5 months")).isEmpty();
    assertThat(
            changedBy(
                "UPDATE subscription SET status = 'PAST_DUE_GRACE', past_due_since = now()"
                    + " WHERE id = ?",
                second.subscriptionId()))
        .containsExactly("전체|결제한 사무소가 두 곳임|멈춤");
  }

  private void assertStops(String mark, String item, String result, String sql, Object... args) {
    assertThat(changedBy(sql, args)).containsExactly(mark + "|" + item + "|" + result);
  }

  private List<String> changedBy(String sql, Object... args) {
    return transactionTemplate.execute(
        tx -> {
          tx.setRollbackOnly();
          jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
          assertThat(jdbcTemplate.update(sql, args)).isPositive();
          return jdbcTemplate.queryForList(query).stream()
              .filter(row -> !"통과".equals(row.get("result")))
              .map(row -> row.get("mark") + "|" + row.get("item") + "|" + row.get("result"))
              .toList();
        });
  }

  private void agreeToTerms(Owner office, String code, String version) {
    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
          jdbcTemplate.update(
              "INSERT INTO terms_agreement (user_id, terms_code, terms_version, agreed,"
                  + " consent_path) VALUES (?, ?, ?, true, 'SIGNUP_EMAIL')",
              userId(office),
              code,
              version);
        });
  }

  private String mark(Owner office) {
    return jdbcTemplate.queryForObject(
        "SELECT left(md5(id::text), 6) FROM billing_flat_rate_contract WHERE office_id = ?",
        String.class,
        office.officeId());
  }

  private static long userId(Owner office) {
    return office.staff().user().getId();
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
    long subscriptionId =
        fixtures.subscription(officeId).status("PRE_PAYMENT").prePaymentSince(now).insert();
    fixtures.billingCustomerWithKey(
        officeId, "customer-key-" + officeId, billingKeyCipher.encrypt("plain-billing-key-1"));
    recordOpening(officeId, "OPEN");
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
