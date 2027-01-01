package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.ConsentWithdrawals;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.ConsentRequest;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.Conversion;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.State;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy.Offer;
import com.sairo.be.domain.billing.service.PromotionService;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@Import(FlatRateContractIntegrationTest.OffsetClockConfig.class)
class FlatRateContractIntegrationTest extends OpsConsoleTestBase {

  @Override
  protected TestData.Staff staff(OfficeMembershipRole role) {
    TestData.Staff staff = super.staff(role);
    verifyEmail(staff.user().getId());
    return staff;
  }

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

    void advanceTo(Instant target) {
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

  @Autowired private OffsetClock offsetClock;
  @Autowired private PromotionService promotions;
  @Autowired private BillingJobService billingJob;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private ConsentWithdrawals consentWithdrawals;
  @Autowired private InvoiceIssuer invoiceIssuer;
  @Autowired private BillingChargeService chargeService;
  @Autowired private SubscriptionCurrentService subscriptionCurrent;
  @Autowired private SubscriptionRepository subscriptionRepository;
  @Autowired private FlatRatePaidConversionService conversions;
  @Autowired private StubPaymentGateway paymentGateway;

  @Autowired
  @Qualifier("billingKeyCipher")
  private TextCipher billingKeyCipher;

  @AfterEach
  void restoreClock() {
    offsetClock.reset();
    paymentGateway.reset();
  }

  private static final String CONTRACT = "/api/subscriptions/flat-rate-contract";
  private static final String QUOTES = "/api/subscriptions/flat-rate-quotes";
  private static final String POLICY_VERSION = LaunchPromotionEnrollmentService.POLICY_VERSION;

  @Autowired private LaunchPromotionEnrollmentService enrollments;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;

  @DynamicPropertySource
  static void enableContractConfirmation(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-promotion-enabled", () -> true);
    properties.add("sairo.billing.launch-promotion-service-available-at", () -> "");
    properties.add("sairo.billing.flat-rate-quote-acceptance-enabled", () -> true);
    properties.add("sairo.billing.launch-trial-entitlement-enabled", () -> true);
    properties.add("sairo.billing.flat-rate-contract-confirmation-enabled", () -> true);
    properties.add("sairo.billing.flat-rate-paid-conversion-enabled", () -> true);
    properties.add("sairo.billing.legacy-purchase-enabled", () -> false);
  }

  @Test
  void ownerExplicitlyConfirmsAnImmutablePaidContractWithoutAnyCharge() throws Exception {
    Trial trial = issueTrial();
    Cookie session = trial.session();
    JsonNode offer =
        json(mockMvc
                .perform(get(CONTRACT).cookie(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.chargeEnabled").value(false))
                .andExpect(jsonPath("$.contract").doesNotExist())
                .andExpect(jsonPath("$.offer.kind").value("LAUNCH_TRIAL_CONTINUATION"))
                .andExpect(jsonPath("$.offer.status").value("AWAITING_CHARGE_APPROVAL"))
                .andExpect(jsonPath("$.offer.quoteId").value(trial.quoteId()))
                .andExpect(jsonPath("$.offer.memberLimit").value(1))
                .andExpect(jsonPath("$.offer.occupiedSeats").value(1))
                .andExpect(jsonPath("$.offer.monthlyAmountWon").value(39000))
                .andExpect(jsonPath("$.offer.vatAmountWon").value(3545))
                .andExpect(jsonPath("$.offer.statementVersion").value("FLAT_RATE_CONTRACT_V1"))
                .andReturn())
            .get("offer");
    assertThat(OffsetDateTime.parse(offer.get("firstChargeEligibleAt").asString()).toInstant())
        .isEqualTo(trial.endsAt());
    assertThat(offer.get("statement").asString()).contains("39,000원", "3,545원", "결제가 실행되지 않으며");

    String body = confirmation(offer);
    assertError(
        post(CONTRACT, body.replace("\"confirmed\":true", "\"confirmed\":false"), session),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            CONTRACT,
            body.replace("\"monthlyAmountWon\":39000", "\"monthlyAmountWon\":39001"),
            session),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            CONTRACT, body.replace(offer.get("statementHash").asString(), "0".repeat(64)), session),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(CONTRACT, body.replace(trial.quoteId(), UUID.randomUUID().toString()), session),
        ErrorCode.RESOURCE_NOT_FOUND);
    var stranger = staff(OfficeMembershipRole.OWNER);
    assertError(post(CONTRACT, body, memberSession(stranger)), ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();

    JsonNode first =
        json(
            mockMvc
                .perform(jsonPost(CONTRACT, body, session).header("Idempotency-Key", "qa-contract"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.kind").value("LAUNCH_TRIAL_CONTINUATION"))
                .andExpect(jsonPath("$.status").value("AWAITING_CHARGE_APPROVAL"))
                .andExpect(jsonPath("$.chargeEnabled").value(false))
                .andExpect(jsonPath("$.monthlyAmountWon").value(39000))
                .andExpect(jsonPath("$.vatAmountWon").value(3545))
                .andExpect(jsonPath("$.statementHash").value(offer.get("statementHash").asString()))
                .andReturn());
    String contractId = first.get("contractId").asString();
    assertThat(
            json(
                mockMvc
                    .perform(
                        jsonPost(CONTRACT, body, session).header("Idempotency-Key", "qa-contract"))
                    .andExpect(status().isOk())
                    .andReturn()))
        .isEqualTo(first);
    post(CONTRACT, body, session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractId").value(contractId));
    mockMvc
        .perform(get(CONTRACT).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contract.contractId").value(contractId))
        .andExpect(jsonPath("$.offer").doesNotExist());

    assertThat(
            count(
                """
                SELECT count(*) FROM billing_flat_rate_contract
                 WHERE office_id = ? AND quote_id = ? AND confirmed_by_membership_id = ?
                   AND confirmed_by_user_id = ? AND plan_code = 'PERSONAL' AND member_limit = 1
                   AND occupied_seats = 1 AND monthly_amount_won = 39000 AND vat_amount_won = 3545
                   AND vat_rate_bp = 1000 AND first_charge_eligible_at = ?
                """,
                trial.officeId(),
                UUID.fromString(trial.quoteId()),
                trial.owner().membership().getId(),
                trial.owner().user().getId(),
                Timestamp.from(trial.endsAt())))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent")).isZero();
    assertThat(count("SELECT count(*) FROM billing_customer")).isZero();
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_flat_rate_contract SET monthly_amount_won = 1 WHERE office_id = ?",
                trial.officeId()),
        "55000",
        "flat rate contract is immutable");
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "DELETE FROM billing_flat_rate_contract WHERE office_id = ?", trial.officeId()),
        "55000",
        "flat rate contract is immutable");
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "INSERT INTO billing_invoice (office_id, subscription_id) VALUES (?, ?)",
                trial.officeId(),
                trial.subscriptionId()),
        "55000",
        "flat rate contract requires a separately approved paid route");
    assertError(
        mockMvc.perform(get("/api/subscriptions/purchase-consent/preview").cookie(session)),
        ErrorCode.FEATURE_NOT_OPEN);
    post("/api/subscriptions/first-payment", "{}", session).andExpect(status().is4xxClientError());
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();

    approveTarget(
        insertProposedTarget(trial.owner().office(), Offer.INTERVIEW, trial.proposerId()),
        trial.reviewerId());
    Instant extended = BillingPeriods.boundary(trial.joinedAt(), 6);
    JsonNode after =
        json(mockMvc.perform(get(CONTRACT).cookie(session)).andExpect(status().isOk()).andReturn());
    assertThat(
            OffsetDateTime.parse(after.get("contract").get("firstChargeEligibleAt").asString())
                .toInstant())
        .isEqualTo(extended);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE first_charge_eligible_at ="
                    + " ?",
                Timestamp.from(trial.endsAt())))
        .isEqualTo(1);
  }

  @Test
  void promotionCurrentShowsTheSeatPlanAmountBeforeAndAfterContractConfirmation() throws Exception {
    Trial trial = issueTrial();
    Cookie session = trial.session();
    mockMvc
        .perform(get("/api/billing/promotion-periods/current").cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.potentialPaidAmount").value(39000));

    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(session)).andExpect(status().isOk()).andReturn())
            .get("offer");
    post(CONTRACT, confirmation(offer), session).andExpect(status().isOk());

    mockMvc
        .perform(get("/api/billing/promotion-periods/current").cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.potentialPaidAmount").value(39000));
  }

  @Test
  void confirmationRechecksTheLatestPriceAndTheDatabaseRejectsForgedSnapshots() throws Exception {
    Trial trial = issueTrial();
    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(trial.session())).andReturn()).get("offer");
    String body = confirmation(offer);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_flat_rate_contract (id, office_id, kind, quote_id,
                    confirmed_by_membership_id, confirmed_by_user_id, seat_revision, plan_code,
                    price_revision, member_limit, occupied_seats, monthly_amount_won,
                    vat_amount_won, vat_rate_bp, terms_code, terms_version, terms_content_hash,
                    statement_version, statement_text, statement_hash, first_charge_eligible_at,
                    confirmed_at, status)
                SELECT gen_random_uuid(), e.office_id, 'LAUNCH_TRIAL_CONTINUATION', e.quote_id,
                       q.quoted_by_membership_id, ?, e.seat_revision, q.plan_code,
                       q.price_revision, 1, 1, 100, 0, 1000,
                       p.terms_code, p.terms_version, p.terms_content_hash,
                       'FLAT_RATE_CONTRACT_V1', 'forged', encode(sha256('forged'::bytea), 'hex'),
                       e.ends_at, now(), 'AWAITING_CHARGE_APPROVAL'
                  FROM billing_launch_trial_entitlement e
                  JOIN billing_flat_rate_quote q ON q.id = e.quote_id
                  JOIN billing_flat_rate_price_version p
                    ON (p.plan_code, p.revision) = (q.plan_code, q.price_revision)
                 WHERE e.office_id = ?
                """,
                trial.owner().user().getId(),
                trial.officeId()),
        "23514",
        "flat rate contract does not match its approved records");

    AppUser deputy = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    assertThatThrownBy(
            () ->
                new TestData(appUserRepository, officeRepository, officeMembershipRepository)
                    .approvedStaffIn(trial.owner().office(), deputy, OfficeMembershipRole.DEPUTY))
        .hasRootCauseInstanceOf(SQLException.class);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT 'PERSONAL', 2, 1, 39000, true, 1000, terms_code, terms_version, content_hash,
               greatest(effective_at, now() - interval '1 second'), 'QA-PRICE-2'
          FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
    assertError(post(CONTRACT, body, trial.session()), ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(get(CONTRACT).cookie(trial.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offer").doesNotExist());
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
  }

  @Test
  void verifiedIneligibleOfficeRecordsAGeneralCandidateAwaitingSeparateApproval() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    insertEnrollment(
        officeId, owner.office(), "NONE", "OUTSIDE_GENERAL_WINDOW", "INELIGIBLE", joinedAt);
    long subscriptionId = prePaymentSubscription(officeId, joinedAt);
    publishPersonalPrice();
    Cookie session = memberSession(owner);
    String quoteId = acceptedQuote(session);

    mockMvc
        .perform(get(CONTRACT).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offer").doesNotExist());
    JsonNode offer =
        json(mockMvc
                .perform(get(CONTRACT).param("quoteId", quoteId).cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer.kind").value("GENERAL_FIRST_PAID"))
                .andExpect(jsonPath("$.offer.status").value("AWAITING_PAID_ELIGIBILITY_APPROVAL"))
                .andExpect(jsonPath("$.offer.firstChargeEligibleAt").doesNotExist())
                .andExpect(jsonPath("$.chargeEnabled").value(false))
                .andReturn())
            .get("offer");
    assertThat(offer.get("statement").asString()).contains("일반 정액제 계약을 확정합니다", "이 확정으로 결제되지는 않습니다");
    String body = confirmation(offer);
    assertError(
        post(
            CONTRACT,
            body.replace(
                "\"firstChargeEligibleAt\":null",
                "\"firstChargeEligibleAt\":\"2027-07-01T00:00:00+09:00\""),
            session),
        ErrorCode.INVALID_REQUEST);
    post(CONTRACT, body, session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kind").value("GENERAL_FIRST_PAID"))
        .andExpect(jsonPath("$.status").value("AWAITING_PAID_ELIGIBILITY_APPROVAL"))
        .andExpect(jsonPath("$.firstChargeEligibleAt").doesNotExist())
        .andExpect(jsonPath("$.chargeEnabled").value(false));

    assertThat(
            count(
                """
                SELECT count(*) FROM billing_flat_rate_contract
                 WHERE office_id = ? AND kind = 'GENERAL_FIRST_PAID' AND seat_revision IS NULL
                   AND first_charge_eligible_at IS NULL
                   AND billing_flat_rate_contract_charge_not_before(office_id) = confirmed_at
                """,
                officeId))
        .isEqualTo(1);
    assertThat(conversions.status(owner.principal()).state()).isEqualTo(State.NOT_AVAILABLE);
    assertThat(conversions.status(owner.principal()).contractId()).isNull();
    for (String table :
        new String[] {
          "billing_invoice",
          "billing_charge_attempt",
          "subscription_purchase_consent",
          "billing_office_seat_term",
          "promotion_grant",
          "billing_customer"
        }) {
      assertThat(count("SELECT count(*) FROM " + table)).isZero();
    }
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                subscriptionId))
        .isEqualTo(1);
    assertError(
        mockMvc.perform(get("/api/subscriptions/purchase-consent/preview").cookie(session)),
        ErrorCode.FEATURE_NOT_OPEN);
    post("/api/subscriptions/first-payment", "{}", session).andExpect(status().is4xxClientError());
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "INSERT INTO billing_invoice (office_id, subscription_id) VALUES (?, ?)",
                officeId,
                subscriptionId),
        "55000",
        "flat rate contract requires a separately approved paid route");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
  }

  @Test
  void laterSpecialBenefitPreservesTheFirstPaidRecordAndAllowsASeparateTrialContinuation()
      throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    insertEnrollment(
        officeId, owner.office(), "NONE", "OUTSIDE_GENERAL_WINDOW", "INELIGIBLE", joinedAt);
    prePaymentSubscription(officeId, joinedAt);
    publishPersonalPrice();

    Cookie session = memberSession(owner);
    String quoteId = acceptedQuote(session);
    JsonNode firstOffer =
        json(mockMvc.perform(get(CONTRACT).param("quoteId", quoteId).cookie(session)).andReturn())
            .get("offer");
    post(CONTRACT, confirmation(firstOffer), session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kind").value("GENERAL_FIRST_PAID"));

    var proposer = operator("Offer proposer", OperatorRole.OPS);
    var reviewer = operator("Offer reviewer", OperatorRole.BILLING);
    publishOutreachCampaign(proposer.id(), reviewer.id());
    approveTarget(
        insertProposedTarget(owner.office(), Offer.OUTREACH, proposer.id()), reviewer.id());

    mockMvc
        .perform(get(CONTRACT).param("quoteId", quoteId).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contract").doesNotExist())
        .andExpect(jsonPath("$.offer").doesNotExist());

    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(joinedAt, ZoneOffset.UTC), true, joinedAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(joinedAt));
    post(
            "/api/subscriptions/launch-promotion/apply",
            "{\"quoteId\":" + quote(quoteId) + "}",
            session)
        .andExpect(status().isOk());

    JsonNode continuation =
        json(mockMvc.perform(get(CONTRACT).cookie(session)).andReturn()).get("offer");
    assertThat(continuation.get("kind").asString()).isEqualTo("LAUNCH_TRIAL_CONTINUATION");
    post(CONTRACT, confirmation(continuation), session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kind").value("LAUNCH_TRIAL_CONTINUATION"))
        .andExpect(jsonPath("$.chargeEnabled").value(false));
    assertThat(
            count("SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?", officeId))
        .isEqualTo(2);
    assertThat(conversions.status(owner.principal()).state()).isEqualTo(State.FREE_PERIOD);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
  }

  @Test
  void uncertainOrFreeEligibleOfficesAreNotTreatedAsGeneralPaidCandidates() throws Exception {
    publishPersonalPrice();
    Instant joinedAt = databaseNow();
    var pending = staff(OfficeMembershipRole.OWNER);
    recordVerifiedRegistration(pending, joinedAt);
    var proposer = operator("Free benefit proposer", OperatorRole.OPS);
    var reviewer = operator("Free benefit reviewer", OperatorRole.BILLING);
    approveTarget(
        insertProposedTarget(pending.office(), Offer.OUTREACH, proposer.id()), reviewer.id());
    insertEnrollment(
        pending.office().getId(),
        pending.office(),
        "OUTREACH",
        "APPROVED_OUTREACH",
        "PENDING",
        joinedAt);
    prePaymentSubscription(pending.office().getId(), joinedAt);
    var unknown = staff(OfficeMembershipRole.OWNER);
    prePaymentSubscription(unknown.office().getId(), joinedAt);

    for (TestData.Staff owner : new TestData.Staff[] {pending, unknown}) {
      Cookie session = memberSession(owner);
      String quoteId = acceptedQuote(session);
      mockMvc
          .perform(get(CONTRACT).param("quoteId", quoteId).cookie(session))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.offer").doesNotExist());
      String body =
          """
          {"quoteId":%s,"termsVersion":"x","termsContentHash":"x","monthlyAmountWon":39000,"vatAmountWon":3545,"memberLimit":1,"firstChargeEligibleAt":null,"statementHash":"x","confirmed":true}
          """
              .formatted(quote(quoteId));
      assertError(post(CONTRACT, body, session), ErrorCode.INVALID_TRANSITION);
    }
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
  }

  @Test
  void ownerContinuesOnThePaidContractOnlyAfterFreeEndThroughConsentFirstPaymentAndRenewal()
      throws Exception {
    Trial trial = issueTrial();
    paymentGateway.reset();
    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(trial.session())).andReturn()).get("offer");
    post(CONTRACT, confirmation(offer), trial.session()).andExpect(status().isOk());
    assertError(
        mockMvc.perform(get("/api/billing/plans").cookie(trial.session())),
        ErrorCode.FEATURE_NOT_OPEN);
    StaffPrincipal principal = trial.owner().principal();
    new BillingFixtures(jdbcTemplate)
        .billingCustomerWithKey(
            trial.officeId(),
            "customer-key-" + trial.officeId(),
            billingKeyCipher.encrypt("plain-billing-key-1"));

    Conversion early = conversions.status(principal);
    assertThat(early.state()).isEqualTo(State.FREE_PERIOD);
    assertThat(early.firstPaymentRequiresExplicitAction()).isTrue();
    assertBusiness(
        () -> conversions.consent(principal, consentRequest(early), null),
        ErrorCode.INVALID_TRANSITION);
    assertBusiness(() -> firstPayment(principal), ErrorCode.INVALID_TRANSITION);
    assertPostgresRejects(
        () ->
            new BillingFixtures(jdbcTemplate)
                .consent(
                    trial.subscriptionId(),
                    trial.owner().user().getId(),
                    trial.officeId(),
                    39000,
                    3545,
                    39000,
                    Instant.now()),
        "55000",
        "flat rate contract requires a separately approved paid route");

    endFreePeriod(trial);
    billingJob.runFirstCharges(offsetClock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                trial.subscriptionId()))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
    assertBusiness(() -> firstPayment(principal), ErrorCode.FEATURE_NOT_OPEN);

    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(ready.cardReady()).isTrue();
    assertThat(ready.statement()).contains("39,000원", "3,545원", "첫 결제가 성공하기 전에는");
    assertBusiness(
        () ->
            conversions.consent(
                principal,
                new ConsentRequest(
                    ready.contractId(),
                    ready.termsVersion(),
                    ready.monthlyAmountWon(),
                    ready.vatAmountWon(),
                    ready.memberLimit(),
                    "0".repeat(64),
                    true),
                null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();

    setEmailVerified(principal.userId(), false);
    assertBusiness(
        () -> conversions.consent(principal, consentRequest(ready), "gate-key"),
        ErrorCode.VERIFIED_EMAIL_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent")).isZero();
    setEmailVerified(principal.userId(), true);

    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Callable<Conversion>> races =
          List.of(
              () -> conversions.consent(principal, consentRequest(ready), "race-a"),
              () -> conversions.consent(principal, consentRequest(ready), "race-b"));
      for (Future<Conversion> result : pool.invokeAll(races)) {
        assertThat(result.get().state()).isEqualTo(State.CONSENTED);
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
    setEmailVerified(principal.userId(), false);
    assertThat(conversions.consent(principal, consentRequest(ready), "race-a").state())
        .isEqualTo(State.CONSENTED);
    assertThat(conversions.consent(principal, consentRequest(ready), null).state())
        .isEqualTo(State.CONSENTED);
    setEmailVerified(principal.userId(), true);
    assertThat(conversions.status(principal).state()).isEqualTo(State.CONSENTED);
    var current = subscriptionCurrent.current(principal);
    assertThat(current.nextChargeAmount()).isEqualTo(39000L);
    assertThat(current.readiness().hasValidConsent()).isTrue();
    assertThat(current.readiness().legacyPurchaseConsentAvailable()).isFalse();
    assertPostgresRejects(
        () -> jdbcTemplate.update("UPDATE billing_flat_rate_paid_consent SET statement_text = 'x'"),
        "55000",
        "flat rate paid consent is immutable");
    long legacyConsentId =
        jdbcTemplate.queryForObject(
            "SELECT purchase_consent_id FROM billing_flat_rate_paid_consent", Long.class);
    assertPostgresRejects(
        () ->
            new BillingFixtures(jdbcTemplate)
                .invoice(trial.officeId(), trial.subscriptionId(), legacyConsentId)
                .amount(100)
                .period(offsetClock.instant(), BillingPeriods.boundary(offsetClock.instant(), 1))
                .insert(),
        "55000",
        "flat rate contract requires a separately approved paid route");

    paymentGateway.throwOnNextCharge(new IllegalStateException("gateway timeout"));
    firstPayment(principal);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'VERIFYING'"))
        .isEqualTo(1);
    assertBusiness(() -> firstPayment(principal), ErrorCode.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                trial.subscriptionId()))
        .isEqualTo(1);
    String orderId =
        jdbcTemplate.queryForObject("SELECT pg_order_id FROM billing_charge_attempt", String.class);
    paymentGateway.resolve(orderId, PaymentStatus.SUCCEEDED);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    billingJob.runReconciliation();
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = 39000"
                    + " AND purchase_consent_id = ?",
                legacyConsentId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                trial.subscriptionId()))
        .isEqualTo(1);
    assertThat(conversions.status(principal).state()).isEqualTo(State.PAID);

    Instant periodEnd =
        jdbcTemplate
            .queryForObject(
                "SELECT current_period_end FROM subscription WHERE id = ?",
                Timestamp.class,
                trial.subscriptionId())
            .toInstant();
    offsetClock.advanceTo(periodEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE amount = 39000")).isEqualTo(2);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND"
                    + " billing_period_start = ?",
                Timestamp.from(periodEnd)))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                trial.subscriptionId()))
        .isEqualTo(1);

    Instant thirdStart =
        jdbcTemplate
            .queryForObject(
                "SELECT current_period_end FROM subscription WHERE id = ?",
                Timestamp.class,
                trial.subscriptionId())
            .toInstant();
    offsetClock.advanceTo(thirdStart.plusSeconds(30));
    transactionTemplate.executeWithoutResult(
        tx ->
            invoiceIssuer
                .issue(
                    subscriptionRepository.findById(trial.subscriptionId()).orElseThrow(),
                    thirdStart,
                    BillingPeriods.boundary(thirdStart, 1),
                    thirdStart)
                .orElseThrow());
    int chargesBefore = paymentGateway.charges().size();
    assertThat(
            consentWithdrawals.record(
                subscriptionRepository.findById(trial.subscriptionId()).orElseThrow(),
                offsetClock.instant()))
        .isTrue();
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(chargesBefore);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PAST_DUE_GRACE'",
                trial.subscriptionId()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'UNBILLED'"
                    + " AND billing_period_start = ?",
                Timestamp.from(thirdStart)))
        .isEqualTo(1);
    Conversion again = conversions.status(principal);
    assertThat(again.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(again.statementVersion()).isEqualTo("FLAT_RATE_PAID_RECONSENT_V1");
    assertThat(again.statement()).contains("이미 이용 중인 사무소", "39,000원");
    assertThat(conversions.consent(principal, consentRequest(again), null).state())
        .isEqualTo(State.PAID);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(2);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE statement_version ="
                    + " 'FLAT_RATE_PAID_RECONSENT_V1'"))
        .isEqualTo(1);

    directPayment.retryPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(chargesBefore + 1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID'"
                    + " AND billing_period_start = ?",
                Timestamp.from(thirdStart)))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                trial.subscriptionId()))
        .isEqualTo(1);
  }

  @Test
  void aConsentedOfficeCanWithdrawAndThenConsentAgain() throws Exception {
    Trial trial = issueTrial();
    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(trial.session())).andReturn()).get("offer");
    post(CONTRACT, confirmation(offer), trial.session()).andExpect(status().isOk());
    StaffPrincipal principal = trial.owner().principal();
    new BillingFixtures(jdbcTemplate)
        .billingCustomerWithKey(
            trial.officeId(),
            "customer-key-" + trial.officeId(),
            billingKeyCipher.encrypt("plain-billing-key-1"));
    endFreePeriod(trial);
    Conversion ready = conversions.status(principal);
    assertThat(conversions.consent(principal, consentRequest(ready), null).state())
        .isEqualTo(State.CONSENTED);

    assertThat(
            consentWithdrawals.record(
                subscriptionRepository.findById(trial.subscriptionId()).orElseThrow(),
                offsetClock.instant()))
        .isTrue();
    assertThat(
            count(
                "SELECT count(*) FROM subscription_purchase_consent WHERE subscription_id = ?"
                    + " AND NOT agreed",
                trial.subscriptionId()))
        .isEqualTo(1);
    assertThat(conversions.status(principal).state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(conversions.consent(principal, consentRequest(ready), null).state())
        .isEqualTo(State.CONSENTED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(2);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void anIssuedInvoiceIsNotChargedOnceItsConsentWasWithdrawn() throws Exception {
    Trial trial = issueTrial();
    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(trial.session())).andReturn()).get("offer");
    post(CONTRACT, confirmation(offer), trial.session()).andExpect(status().isOk());
    StaffPrincipal principal = trial.owner().principal();
    new BillingFixtures(jdbcTemplate)
        .billingCustomerWithKey(
            trial.officeId(),
            "customer-key-" + trial.officeId(),
            billingKeyCipher.encrypt("plain-billing-key-1"));
    endFreePeriod(trial);
    paymentGateway.reset();
    Conversion ready = conversions.status(principal);
    conversions.consent(principal, consentRequest(ready), null);

    Instant now = offsetClock.instant();
    Long invoiceId =
        transactionTemplate.execute(
            tx ->
                invoiceIssuer
                    .issue(
                        subscriptionRepository.findById(trial.subscriptionId()).orElseThrow(),
                        now,
                        BillingPeriods.boundary(now, 1),
                        now)
                    .orElseThrow()
                    .getId());
    assertThat(
            consentWithdrawals.record(
                subscriptionRepository.findById(trial.subscriptionId()).orElseThrow(),
                offsetClock.instant()))
        .isTrue();

    assertBusiness(() -> chargeService.charge(invoiceId), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void conversionStaysClosedForAnOfficeWithoutAValidCardOrABoundOwner() throws Exception {
    Trial trial = issueTrial();
    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(trial.session())).andReturn()).get("offer");
    post(CONTRACT, confirmation(offer), trial.session()).andExpect(status().isOk());
    StaffPrincipal principal = trial.owner().principal();
    endFreePeriod(trial);

    Conversion noCard = conversions.status(principal);
    assertThat(noCard.state()).isEqualTo(State.CARD_REQUIRED);
    assertBusiness(
        () -> conversions.consent(principal, consentRequest(noCard), null),
        ErrorCode.PAYMENT_METHOD_REQUIRED);

    jdbcTemplate.update(
        "INSERT INTO billing_customer (office_id, toss_customer_key, billing_key_encrypted,"
            + " billing_key_registered_at, card_issuer, card_last4)"
            + " VALUES (?, ?, ?, now(), 'card', '1234')",
        trial.officeId(),
        "unknown-origin-" + trial.officeId(),
        billingKeyCipher.encrypt("plain-billing-key-1"));
    Conversion unknownOrigin = conversions.status(principal);
    assertThat(unknownOrigin.cardReady()).isFalse();
    assertBusiness(
        () -> conversions.consent(principal, consentRequest(unknownOrigin), null),
        ErrorCode.PAYMENT_METHOD_REQUIRED);

    var stranger = staff(OfficeMembershipRole.OWNER);
    assertBusiness(
        () -> conversions.consent(stranger.principal(), consentRequest(unknownOrigin), null),
        ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  private void endFreePeriod(Trial trial) {
    for (int step = 0; step < 12; step++) {
      String status =
          jdbcTemplate.queryForObject(
              "SELECT status FROM promotion_grant WHERE office_id = ?",
              String.class,
              trial.officeId());
      if ("CONVERSION_PENDING".equals(status)) {
        return;
      }
      Instant next =
          jdbcTemplate
              .queryForObject(
                  "SELECT next_period_start FROM promotion_grant WHERE office_id = ?",
                  Timestamp.class,
                  trial.officeId())
              .toInstant();
      Instant at = next.plusSeconds(60);
      offsetClock.advanceTo(at);
      promotions.runDue(at);
    }
    assertThat(
            count(
                "SELECT count(*) FROM promotion_grant WHERE office_id = ?"
                    + " AND status = 'CONVERSION_PENDING'",
                trial.officeId()))
        .isEqualTo(1);
  }

  private void setEmailVerified(Long userId, boolean verified) {
    jdbcTemplate.update(
        "UPDATE app_user SET email_verified_at = "
            + (verified ? "now()" : "NULL")
            + " WHERE id = ?",
        userId);
  }

  @Test
  void 인증된_이메일이_없으면_계약_확정을_거절하고_이미_만든_계약의_재호출은_통과시킨다() throws Exception {
    Trial trial = issueTrial();
    Cookie session = trial.session();
    JsonNode offer = json(mockMvc.perform(get(CONTRACT).cookie(session)).andReturn()).get("offer");
    String body = confirmation(offer);
    Long userId = trial.owner().user().getId();

    setEmailVerified(userId, false);
    assertError(
        mockMvc.perform(
            jsonPost(CONTRACT, body, session).header("Idempotency-Key", "gate-contract")),
        ErrorCode.VERIFIED_EMAIL_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();

    setEmailVerified(userId, true);
    JsonNode first =
        json(
            mockMvc
                .perform(
                    jsonPost(CONTRACT, body, session).header("Idempotency-Key", "gate-contract"))
                .andExpect(status().isOk())
                .andReturn());

    setEmailVerified(userId, false);
    mockMvc
        .perform(jsonPost(CONTRACT, body, session).header("Idempotency-Key", "gate-contract"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractId").value(first.get("contractId").asString()));
    post(CONTRACT, body, session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractId").value(first.get("contractId").asString()));
    mockMvc.perform(get(CONTRACT).cookie(session)).andExpect(status().isOk());
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
  }

  private static ConsentRequest consentRequest(Conversion conversion) {
    return new ConsentRequest(
        conversion.contractId(),
        conversion.termsVersion(),
        conversion.monthlyAmountWon(),
        conversion.vatAmountWon(),
        conversion.memberLimit(),
        conversion.statementHash(),
        true);
  }

  private static void assertBusiness(ThrowingCallable operation, ErrorCode code) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
  }

  private long prePaymentSubscription(long officeId, Instant since) {
    return new BillingFixtures(jdbcTemplate)
        .subscription(officeId)
        .status("PRE_PAYMENT")
        .prePaymentSince(since)
        .insert();
  }

  private void publishPersonalPrice() {
    new BillingFixtures(jdbcTemplate).purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT 'PERSONAL', 1, 1, 39000, true, 1000, terms_code, terms_version, content_hash,
               greatest(effective_at, now() - interval '1 minute'), 'QA-PRICE'
          FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
  }

  private void publishOutreachCampaign(long proposerId, long reviewerId) {
    jdbcTemplate.update(
        """
        INSERT INTO promotion_campaign
            (name, code, application_starts_at, application_ends_at, free_months, status,
             created_by_operator_id, activated_by_operator_id, self_redeemable)
        VALUES ('QA release benefit', 'LAUNCH_DEC_2026_OUTREACH',
                now() - interval '2 days', now() - interval '1 day',
                3, 'ACTIVE', ?, ?, false)
        """,
        proposerId,
        reviewerId);
  }

  private String acceptedQuote(Cookie session) throws Exception {
    JsonNode quote =
        json(
            post(QUOTES, "{\"planCode\":\"PERSONAL\"}", session)
                .andExpect(status().isCreated())
                .andReturn());
    String quoteId = quote.get("quoteId").asString();
    post(
            QUOTES + "/" + quoteId + "/accept",
            """
            {"totalAmountWon":39000,"termsVersion":%s,"termsContentHash":%s,"agreed":true}
            """
                .formatted(
                    quote(quote.get("termsVersion").asString()),
                    quote(quote.get("termsContentHash").asString())),
            session)
        .andExpect(status().isOk());
    return quoteId;
  }

  private void insertEnrollment(
      long officeId,
      Office identity,
      String offer,
      String reason,
      String status,
      Instant joinedAt) {
    jdbcTemplate.update(
        """
        INSERT INTO billing_launch_promotion_enrollment
            (office_id, registration_authority, real_estate_license_number, policy_version,
             offer, initial_offer, reason, status, joined_at, free_months)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        officeId,
        identity.getRegistrationAuthority(),
        identity.getRealEstateLicenseNumber(),
        POLICY_VERSION,
        offer,
        offer,
        reason,
        status,
        Timestamp.from(joinedAt),
        Offer.valueOf(offer).freeMonths());
  }

  private Trial issueTrial() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    approveTarget(
        insertProposedTarget(owner.office(), Offer.OUTREACH, proposer.id()), reviewer.id());
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    long officeId = owner.office().getId();
    var fixture = new BillingFixtures(jdbcTemplate);
    long subscriptionId =
        fixture.subscription(officeId).status("PRE_PAYMENT").prePaymentSince(joinedAt).insert();
    fixture.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT 'PERSONAL', 1, 1, 39000, true, 1000, terms_code, terms_version, content_hash,
               greatest(effective_at, now() - interval '1 minute'), 'QA-PRICE'
          FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
    publishOutreachCampaign(proposer.id(), reviewer.id());
    assertThat(enrollments.observeVerifiedOffice(officeId, null)).isPresent();
    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(joinedAt, ZoneOffset.UTC), true, joinedAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(joinedAt));

    Cookie session = memberSession(owner);
    JsonNode quote =
        json(
            post(QUOTES, "{\"planCode\":\"PERSONAL\"}", session)
                .andExpect(status().isCreated())
                .andReturn());
    String quoteId = quote.get("quoteId").asString();
    post(
            QUOTES + "/" + quoteId + "/accept",
            """
            {"totalAmountWon":39000,"termsVersion":%s,"termsContentHash":%s,"agreed":true}
            """
                .formatted(
                    quote(quote.get("termsVersion").asString()),
                    quote(quote.get("termsContentHash").asString())),
            session)
        .andExpect(status().isOk());
    post(
            "/api/subscriptions/launch-promotion/apply",
            "{\"quoteId\":" + quote(quoteId) + "}",
            session)
        .andExpect(status().isOk());
    Instant endsAt =
        jdbcTemplate
            .queryForObject(
                "SELECT ends_at FROM billing_launch_trial_entitlement WHERE office_id = ?",
                Timestamp.class,
                officeId)
            .toInstant();
    return new Trial(
        owner,
        session,
        officeId,
        subscriptionId,
        quoteId,
        joinedAt,
        endsAt,
        proposer.id(),
        reviewer.id());
  }

  private static String confirmation(JsonNode offer) {
    JsonNode eligibleAt = offer.path("firstChargeEligibleAt");
    return """
    {"quoteId":%s,"termsVersion":%s,"termsContentHash":%s,"monthlyAmountWon":%d,"vatAmountWon":%d,"memberLimit":%d,"firstChargeEligibleAt":%s,"statementHash":%s,"confirmed":true,"acknowledgedCheckItems":%s}
    """
        .formatted(
            quote(offer.get("quoteId").asString()),
            quote(offer.get("termsVersion").asString()),
            quote(offer.get("termsContentHash").asString()),
            offer.get("monthlyAmountWon").asLong(),
            offer.get("vatAmountWon").asLong(),
            offer.get("memberLimit").asInt(),
            eligibleAt.isNull() || eligibleAt.isMissingNode()
                ? "null"
                : quote(eligibleAt.asString()),
            quote(offer.get("statementHash").asString()),
            GeneralFirstPaidAndRequoteIntegrationTest.acknowledgedChecks(offer));
  }

  private Instant databaseNow() {
    return jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
  }

  private void recordVerifiedRegistration(TestData.Staff owner, Instant joinedAt) {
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
        owner.user().getId(),
        Timestamp.from(joinedAt),
        owner.office().getId());
  }

  private long insertProposedTarget(Office office, Offer offer, long proposerId) {
    return jdbcTemplate.queryForObject(
        """
        INSERT INTO billing_launch_promotion_target
            (policy_version, registration_authority, real_estate_license_number, offer,
             evidence_reference, proposed_by_operator_id)
        VALUES (?, ?, ?, ?, 'TEST-CONTRACT-EVIDENCE', ?) RETURNING id
        """,
        Long.class,
        POLICY_VERSION,
        office.getRegistrationAuthority(),
        office.getRealEstateLicenseNumber(),
        offer.name(),
        proposerId);
  }

  private void approveTarget(long targetId, long reviewerId) {
    jdbcTemplate.update(
        "UPDATE billing_launch_promotion_target SET approved_by_operator_id = ? WHERE id = ?",
        reviewerId,
        targetId);
  }

  private static void assertPostgresRejects(
      ThrowingCallable operation, String sqlState, String message) {
    assertThatThrownBy(operation)
        .rootCause()
        .isInstanceOfSatisfying(
            SQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo(sqlState);
              assertThat(failure.getMessage()).contains(message);
            });
  }

  private record Trial(
      TestData.Staff owner,
      Cookie session,
      long officeId,
      long subscriptionId,
      String quoteId,
      Instant joinedAt,
      Instant endsAt,
      long proposerId,
      long reviewerId) {}

  private void firstPayment(StaffPrincipal principal) {
    FirstPaymentRequest confirmation =
        billingQueries
            .findFlatRateTerms(principal.officeId())
            .map(
                terms ->
                    new FirstPaymentRequest(
                        terms.contractId(),
                        terms.priceRevision(),
                        billingQueries
                            .findLaunchPaidPromotionTerms(principal.officeId())
                            .filter(promotion -> !promotion.benefitRecorded())
                            .map(promotion -> promotion.firstPaymentAmountWon())
                            .orElse(terms.monthlyAmountWon())))
            .orElse(null);
    directPayment.firstPayment(principal, confirmation);
  }
}
