package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingContextService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionSchedule;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionSchedule.Schedule;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.Offer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.State;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicyService;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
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
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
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
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
@Import(LaunchPaidPromotionIntegrationTest.OffsetClockConfig.class)
class LaunchPaidPromotionIntegrationTest extends OpsConsoleTestBase {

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

  private static final String ROOT = "/api/subscriptions/launch-paid-promotion";
  private static final String OPS_POLICIES = "/api/ops/launch-paid-promotion-policies";
  private static final String OPS_ISSUANCE = "/api/ops/special-promotion-issuance";
  private static final String PROGRAM = LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM;
  private static final String DIRECTIVE = "REPRESENTATIVE_DIRECTIVE_20261206";

  @Autowired private OffsetClock offsetClock;
  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private LaunchPaidPromotionPolicyService policies;
  @Autowired private LaunchPromotionPolicyService generalPolicies;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private BillingJobService billingJob;
  @Autowired private BillingChargeService chargeService;
  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private SubscriptionRepository subscriptionRepository;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private AdvisoryLock advisoryLock;
  @Autowired private OfficeClosureMembershipService closureMemberships;
  @Autowired private TermsCatalogService termsCatalog;
  @Autowired private TermsAgreementRepository termsAgreements;
  @Autowired private SubscriptionPurchaseConsentRepository purchaseConsents;
  @Autowired private BillingCustomerRepository billingCustomers;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private BillingContextService billingContext;
  @Autowired private PaymentGatewayRouter gatewayRouter;
  @Autowired private IdempotentRequests idempotentRequests;
  @Autowired private ObjectMapper objectMapper;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  @DynamicPropertySource
  static void enableLaunchPaidPromotion(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-paid-promotion-enabled", () -> true);
    properties.add("sairo.billing.launch-offer-published", () -> true);
  }

  @BeforeEach
  void resetGateway() {
    paymentGateway.reset();
  }

  @AfterEach
  void restore() {
    offsetClock.reset();
    paymentGateway.reset();
  }

  static Stream<Arguments> plansAndFirstPaymentTimes() {
    return Stream.of(
        Arguments.of(PlanCode.PERSONAL, 39000L, 19500L, null),
        // 1월 31일 첫 결제: 유료 끝 2월 28일, 무료 끝 5월 31일(말일 보정)
        Arguments.of(PlanCode.PRO, 59000L, 29500L, "2027-01-31T00:30:00+09:00"),
        // 10월 31일 첫 결제: 유료 끝 11월 30일, 무료 끝 2028년 2월 29일(윤년)
        Arguments.of(PlanCode.BUSINESS, 79000L, 39500L, "2027-10-31T09:00:00+09:00"));
  }

  @ParameterizedTest
  @MethodSource("plansAndFirstPaymentTimes")
  void halfPriceFirstMonthThenThreeFreeMonthsWithoutInvoicesThenTheNormalPrice(
      PlanCode plan, long monthly, long first, String firstPaymentAt) throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    if (firstPaymentAt != null) {
      offsetClock.advanceTo(OffsetDateTime.parse(firstPaymentAt).toInstant());
    }
    Owner office = office();
    StaffPrincipal principal = office.principal();

    PromotionStatus eligible = promotions.status(principal, plan);
    assertThat(eligible.state()).isEqualTo(State.ELIGIBLE);
    Offer offer = eligible.offer();
    assertThat(offer.monthlyAmountWon()).isEqualTo(monthly);
    assertThat(offer.firstPaymentAmountWon()).isEqualTo(first);
    assertThat(offer.discountAmountWon()).isEqualTo(monthly - first);
    assertThat(offer.freeMonths()).isEqualTo(3);
    assertThat(offer.freeBenefitAmountWon()).isEqualTo(monthly * 3);
    assertThat(offer.statement())
        .contains("50% 할인", String.format("%,d원", first), "3개월은 이용료를 청구하지 않고", "결제가 실행되지 않습니다");
    assertThat(eligible.schedule().confirmed()).isFalse();

    String contractId;
    if (firstPaymentAt == null) {
      JsonNode contracted =
          json(
              post(ROOT + "/contract", contractBody(offer), office.session())
                  .andExpect(status().isOk())
                  .andExpect(jsonPath("$.state").value("READY_FOR_CONSENT"))
                  .andExpect(jsonPath("$.contract.firstPaymentAmountWon").value(first))
                  .andReturn());
      contractId = contracted.get("contract").get("contractId").asString();
    } else {
      // 세션 절대 만료는 앱 시계를 따르므로 미래 시각 사례는 서비스로 직접 확정한다.
      PromotionStatus contracted =
          promotions.contract(principal, contractRequest(offer), "lpp-contract-" + plan);
      assertThat(contracted.state()).isEqualTo(State.READY_FOR_CONSENT);
      assertThat(contracted.contract().firstPaymentAmountWon()).isEqualTo(first);
      contractId = contracted.contract().contractId().toString();
    }
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();

    PromotionStatus ready = promotions.status(principal, null);
    assertThat(ready.consent().statement())
        .contains(String.format("%,d원", first), String.format("%,d원", monthly), "3개월");
    assertThat(promotions.consent(principal, consentRequest(ready), "lpp-consent-" + plan).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(promotions.consent(principal, consentRequest(ready), "lpp-consent-" + plan).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(contractId).isEqualTo(ready.contract().contractId().toString());

    directPayment.firstPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(paymentGateway.charges().getFirst().amount()).isEqualTo(first);
    Instant paidStart =
        jdbcTemplate
            .queryForObject(
                "SELECT billing_period_start FROM billing_invoice WHERE status = 'PAID'",
                Timestamp.class)
            .toInstant();
    Schedule schedule = LaunchPaidPromotionSchedule.schedule(paidStart, 3);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = ?"
                    + " AND price_version = ? AND billing_period_end = ?",
                first,
                "FLAT-" + plan + "-1-LPP50",
                Timestamp.from(schedule.paidPeriodEndsAt())))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE office_id = ?"
                    + " AND first_payment_amount_won = ? AND discount_amount_won = ?"
                    + " AND free_benefit_amount_won = ? AND paid_period_ends_at = ?"
                    + " AND free_period_ends_at = ?",
                office.officeId(),
                first,
                monthly - first,
                monthly * 3,
                Timestamp.from(schedule.paidPeriodEndsAt()),
                Timestamp.from(schedule.freePeriodEndsAt())))
        .isEqualTo(1);
    assertThat(currentPeriodEnd(office.subscriptionId())).isEqualTo(schedule.freePeriodEndsAt());
    if (firstPaymentAt != null && plan == PlanCode.PRO) {
      assertThat(schedule.paidPeriodEndsAt())
          .isEqualTo(OffsetDateTime.parse("2027-02-28T00:30:00+09:00").toInstant());
      assertThat(schedule.freePeriodEndsAt())
          .isEqualTo(OffsetDateTime.parse("2027-05-31T00:30:00+09:00").toInstant());
    }
    if (firstPaymentAt != null && plan == PlanCode.BUSINESS) {
      assertThat(schedule.freePeriodEndsAt())
          .isEqualTo(OffsetDateTime.parse("2028-02-29T09:00:00+09:00").toInstant());
    }
    PromotionStatus paid = promotions.status(principal, null);
    assertThat(paid.state()).isEqualTo(State.PAID_PERIOD);
    assertThat(paid.schedule().confirmed()).isTrue();

    offsetClock.advanceTo(schedule.paidPeriodEndsAt().plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.FREE_PERIOD);
    offsetClock.advanceTo(schedule.freePeriodEndsAt().minusSeconds(60));
    billingJob.runRenewals(offsetClock.instant());
    billingJob.runPrePaymentExpiry(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                office.subscriptionId()))
        .isEqualTo(1);

    offsetClock.advanceTo(schedule.freePeriodEndsAt().plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges().get(1).amount()).isEqualTo(monthly);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = ?"
                    + " AND price_version = ? AND billing_period_start = ?"
                    + " AND billing_period_end = ?",
                monthly,
                "FLAT-" + plan + "-1",
                Timestamp.from(schedule.freePeriodEndsAt()),
                Timestamp.from(schedule.firstNormalPeriodEndsAt())))
        .isEqualTo(1);
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.NORMAL_BILLING);
  }

  @Test
  void failedAndUnconfirmedFirstPaymentsRecordTheBenefitOnlyWithTheApproval() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);

    paymentGateway.respondWith(PaymentStatus.FAILED);
    assertBusiness(() -> directPayment.firstPayment(principal), ErrorCode.PAYMENT_FAILED);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                office.subscriptionId()))
        .isEqualTo(1);
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.READY_FOR_FIRST_PAYMENT);

    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    directPayment.firstPayment(principal);
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
    assertBusiness(() -> directPayment.firstPayment(principal), ErrorCode.PAYMENT_VERIFYING);

    String orderId = paymentGateway.charges().getLast().orderId();
    long invoiceId =
        jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class).longValue();
    paymentGateway.resolve(orderId, PaymentStatus.SUCCEEDED);
    assertThat(chargeService.reconcile(invoiceId)).isPresent();
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges()).allMatch(charge -> charge.amount() == 29500L);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE first_invoice_id = ?",
                invoiceId))
        .isEqualTo(1);
    Instant paidStart =
        jdbcTemplate
            .queryForObject(
                "SELECT billing_period_start FROM billing_invoice WHERE id = ?",
                Timestamp.class,
                invoiceId)
            .toInstant();
    assertThat(currentPeriodEnd(office.subscriptionId()))
        .isEqualTo(LaunchPaidPromotionSchedule.schedule(paidStart, 3).freePeriodEndsAt());
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.PAID_PERIOD);
  }

  @Test
  void theBenefitIsOncePerRegistrationIdentityAndTheRecordsAreImmutable() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner first = office();
    contractAndConsent(first, PlanCode.PERSONAL);
    directPayment.firstPayment(first.principal());

    PromotionStatus existing = promotions.status(first.principal(), PlanCode.PRO);
    assertThat(existing.state()).isEqualTo(State.PAID_PERIOD);
    assertThat(existing.offer()).isNull();
    assertBusiness(
        () ->
            promotions.contract(
                first.principal(),
                new ContractRequest(
                    PlanCode.PRO,
                    existing.contract().policyRevisionId(),
                    59000L,
                    29500L,
                    50,
                    3,
                    3,
                    existing.contract().termsVersion(),
                    "hash",
                    "hash",
                    true),
                null),
        ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);

    String authority = first.owner().office().getRegistrationAuthority();
    String license = first.owner().office().getRealEstateLicenseNumber();
    jdbcTemplate.update(
        "UPDATE office SET closed_at = now(), real_estate_license_number = ? WHERE id = ?",
        license + "-closed",
        first.officeId());
    var returning = staff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "UPDATE office SET registration_authority = ?, real_estate_license_number = ? WHERE id = ?",
        authority,
        license,
        returning.office().getId());
    recordVerifiedRegistration(returning, databaseNow().minusSeconds(5));
    new BillingFixtures(jdbcTemplate)
        .subscription(returning.office().getId())
        .status("PRE_PAYMENT")
        .prePaymentSince(databaseNow())
        .insert();
    PromotionStatus again = promotions.status(returning.principal(), PlanCode.PERSONAL);
    assertThat(again.state()).isEqualTo(State.NOT_AVAILABLE);
    assertThat(again.unavailableReason()).isEqualTo("ALREADY_CLAIMED");

    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_flat_rate_contract SET promotion_first_amount_won = 100"
                    + " WHERE office_id = ?",
                first.officeId()),
        "55000",
        "flat rate contract is immutable");
    assertPostgresRejects(
        () ->
            jdbcTemplate.update("UPDATE billing_launch_paid_promotion_benefit SET free_months = 0"),
        "55000",
        "benefit is immutable");
    assertPostgresRejects(
        () -> jdbcTemplate.update("DELETE FROM billing_launch_paid_promotion_claim"),
        "55000",
        "claim is durable");
  }

  @Test
  void eligibilityFollowsTheApprovedWindowCapacityPlansAndOtherBenefits() throws Exception {
    publishPrices();
    Instant now = databaseNow();
    seedPolicy(now.plus(1, ChronoUnit.HOURS), now.plus(10, ChronoUnit.DAYS), 1);
    Owner early = office();
    assertThat(promotions.status(early.principal(), PlanCode.PRO).unavailableReason())
        .isEqualTo("NOT_OPEN_YET");

    offsetClock.advanceTo(now.plus(2, ChronoUnit.HOURS));
    Owner winner = office();
    Offer offer = offerFor(winner, PlanCode.PRO);
    promotions.contract(winner.principal(), contractRequest(offer), "lpp-capacity");
    assertThat(
            promotions
                .contract(winner.principal(), contractRequest(offer), "lpp-capacity")
                .contract()
                .contractId())
        .isEqualTo(promotions.status(winner.principal(), null).contract().contractId());
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isEqualTo(1);

    Owner late = office();
    assertThat(promotions.status(late.principal(), PlanCode.PRO).unavailableReason())
        .isEqualTo("CAPACITY_REACHED");

    offsetClock.advanceTo(now.plus(11, ChronoUnit.DAYS));
    assertThat(promotions.status(late.principal(), PlanCode.PRO).unavailableReason())
        .isEqualTo("APPLICATION_CLOSED");
    assertBusiness(
        () -> promotions.contract(late.principal(), contractRequest(offer), null),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void contractTermsAreCheckedAgainstTheServerCalculationAndAnUnverifiedOfficeIsRefused()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    Offer offer = offerFor(office, PlanCode.PRO);
    assertBusiness(
        () ->
            promotions.contract(
                office.principal(),
                new ContractRequest(
                    PlanCode.PRO,
                    offer.policyRevisionId(),
                    offer.monthlyAmountWon(),
                    offer.firstPaymentAmountWon() - 1,
                    offer.discountPercent(),
                    offer.freeMonths(),
                    offer.memberLimit(),
                    offer.termsVersion(),
                    offer.termsContentHash(),
                    offer.statementHash(),
                    true),
                null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();

    var unverified = staff(OfficeMembershipRole.OWNER);
    new BillingFixtures(jdbcTemplate)
        .subscription(unverified.office().getId())
        .status("PRE_PAYMENT")
        .prePaymentSince(databaseNow())
        .insert();
    assertThat(promotions.status(unverified.principal(), PlanCode.PRO).unavailableReason())
        .isEqualTo("REGISTRATION_NOT_VERIFIED");

    // 특별 혜택 대상(제안만 된 상태 포함)은 출시 유료 프로모션과 겹치지 않는다.
    Owner special = office();
    var proposer = operator("Target proposer", OperatorRole.OPS);
    insertTarget(
        special.owner(), proposer.id(), special.owner().office().getRealEstateLicenseNumber());
    assertThat(promotions.status(special.principal(), PlanCode.PRO).unavailableReason())
        .isEqualTo("SPECIAL_TARGET");

    PromotionStatus planOnly = promotions.status(office.principal(), PlanCode.BUSINESS_MAX);
    assertThat(planOnly.state()).isEqualTo(State.ELIGIBLE);
    assertThat(planOnly.offer()).isNull();
    assertThat(planOnly.offerUnavailableReason()).isEqualTo("PLAN_NOT_ELIGIBLE");
  }

  @Test
  void switchOffKeepsTheOwnerFlowAndFirstPaymentClosedAndProductionRefusesTestCards()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    LaunchPaidPromotionService off = service(false, false);
    PromotionStatus closed = transactionTemplate.execute(tx -> off.status(principal, PlanCode.PRO));
    assertThat(closed.enabled()).isFalse();
    assertThat(closed.unavailableReason()).isEqualTo("FEATURE_OFF");
    assertBusiness(
        () ->
            transactionTemplate.execute(
                tx ->
                    off.contract(principal, contractRequest(offerFor(office, PlanCode.PRO)), null)),
        ErrorCode.FEATURE_NOT_OPEN);

    contractAndConsent(office, PlanCode.PRO);
    BillingContextService closedContext =
        new BillingContextService(
            subscriptionRepository, billingQueries, offsetClock, false, false);
    Subscription subscription =
        subscriptionRepository.findById(office.subscriptionId()).orElseThrow();
    assertBusiness(
        () -> closedContext.requirePaidRouteAvailable(subscription), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(transactionTemplate.execute(tx -> off.status(principal, null)).state())
        .isEqualTo(State.NOT_AVAILABLE);

    LaunchPaidPromotionService production = service(true, true);
    PromotionStatus refused = transactionTemplate.execute(tx -> production.status(principal, null));
    assertThat(refused.cardReady()).isFalse();
    assertThat(refused.state()).isEqualTo(State.CARD_REQUIRED);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void publicOfferShowsTheNewPromotionAndThePausedGeneralWindowIsNoLongerAdvertised()
      throws Exception {
    publishPrices();
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), databaseNow().plus(20, ChronoUnit.DAYS), null);
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_promotion_policy_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_promotion_policy_revision
              (action, effective_at, joined_from, joined_through, free_months, evidence_reference,
               proposed_at, approved_at)
          SELECT 'PAUSE', greatest(now(), effective_at + interval '1 millisecond'), joined_from,
                 joined_through, free_months, ?, now(), now()
            FROM billing_launch_promotion_policy_revision WHERE id = 1
          """,
          DIRECTIVE);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_promotion_policy_revision"
              + " ENABLE TRIGGER billing_guard_launch_promotion_policy_revision");
    }
    assertThat(generalPolicies.publishedGeneralWindow()).isNull();
    assertThat(generalPolicies.publicSummary().status())
        .isEqualTo(LaunchPromotionPolicyService.PublicStatus.PAUSED);

    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.published").value(true))
        .andExpect(jsonPath("$.plans.length()").value(3))
        .andExpect(jsonPath("$.plannedGeneralPromotion").isEmpty())
        .andExpect(jsonPath("$.launchPaidPromotion.status").value("OPEN"))
        .andExpect(jsonPath("$.launchPaidPromotion.applicationOpen").value(true))
        .andExpect(jsonPath("$.launchPaidPromotion.firstPaymentDiscountPercent").value(50))
        .andExpect(jsonPath("$.launchPaidPromotion.freeMonthsAfterFirstPayment").value(3))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[0].planCode").value("PERSONAL"))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[0].firstPaymentAmountWon").value(19500))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[1].firstPaymentAmountWon").value(29500))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[2].firstPaymentAmountWon").value(39500));
    mockMvc
        .perform(get("/api/public/launch-promotion-policy"))
        .andExpect(status().isOk())
        // 옛 일반 무료 신청 스위치(launch-promotion-enabled)가 꺼져 있으면 옛 요약은 NOT_SCHEDULED이고 새 프로모션만 싣는다.
        .andExpect(jsonPath("$.status").value("NOT_SCHEDULED"))
        .andExpect(jsonPath("$.freeCalendarMonths").doesNotExist())
        .andExpect(jsonPath("$.launchPaidPromotion.status").value("OPEN"))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[1].discountAmountWon").value(29500));

    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment,
               eligible_plan_codes, exclude_special_targets, public_visible, evidence_reference,
               proposed_at, approved_at)
          SELECT program_code, 'PAUSE', now(), application_starts_at, application_ends_at,
                 first_payment_discount_percent, free_months_after_first_payment,
                 eligible_plan_codes, exclude_special_targets, public_visible, evidence_reference,
                 now(), now()
            FROM billing_launch_paid_promotion_policy_revision
          """);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_paid_promotion_policy_revision"
              + " ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    }
    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.launchPaidPromotion").doesNotExist());
  }

  @Test
  void specialIssuancePauseBlocksOnlyNewProposalsAndOperatorsCanResumeIt() throws Exception {
    var proposer = operator("Issuance proposer", OperatorRole.OPS);
    var approver = operator("Issuance approver", OperatorRole.BILLING);
    var owner = staff(OfficeMembershipRole.OWNER);
    long existing = insertTarget(owner, proposer.id(), "LICENSE-EXISTING");
    jdbcTemplate.execute(
        "ALTER TABLE billing_promotion_issuance_revision"
            + " DISABLE TRIGGER billing_guard_promotion_issuance_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_promotion_issuance_revision
              (program_code, action, effective_at, evidence_reference, proposed_at, approved_at)
          VALUES ('SPECIAL_FREE', 'PAUSE', now(), ?, now(), now())
          """,
          DIRECTIVE);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_promotion_issuance_revision"
              + " ENABLE TRIGGER billing_guard_promotion_issuance_revision");
    }
    assertPostgresRejects(
        () -> insertTarget(owner, proposer.id(), "LICENSE-NEW"),
        "55000",
        "special launch promotion issuance is paused");
    jdbcTemplate.update(
        "UPDATE billing_launch_promotion_target SET approved_by_operator_id = ? WHERE id = ?",
        approver.id(),
        existing);

    Cookie proposerSession = sessionOf(proposer);
    Cookie approverSession = sessionOf(approver);
    stepUp(proposerSession);
    stepUp(approverSession);
    mockMvc
        .perform(get(OPS_ISSUANCE).cookie(approverSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paused").value(true));
    String body =
        """
        {"action":"RESUME","effectiveAt":"%s","evidenceReference":"RESUME-SPECIAL-1"}
        """
            .formatted(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    long id =
        json(post(OPS_ISSUANCE, body, proposerSession).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    post(OPS_ISSUANCE + "/" + id + "/approve", body, proposerSession)
        .andExpect(status().isForbidden());
    post(OPS_ISSUANCE + "/" + id + "/approve", body, approverSession).andExpect(status().isOk());
    assertThat(auditCount("SPECIAL_PROMOTION_ISSUANCE_APPROVED")).isEqualTo(1);
    insertTarget(owner, proposer.id(), "LICENSE-AFTER-RESUME");
  }

  @Test
  void operatorsReviseThePolicyOnlyThroughAnIndependentApproval() throws Exception {
    Instant start = databaseNow().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    Instant end = start.plus(25, ChronoUnit.DAYS);
    seedPolicy(start, end, null);
    var proposer = operator("Paid policy proposer", OperatorRole.OPS, OperatorRole.BILLING);
    var approver = operator("Paid policy approver", OperatorRole.BILLING);
    Cookie proposerSession = sessionOf(proposer);
    Cookie approverSession = sessionOf(approver);
    stepUp(proposerSession);
    stepUp(approverSession);
    Instant effective = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.SECONDS);
    Instant extended = end.plus(14, ChronoUnit.DAYS);
    String body = policyBody("EXTEND", effective, start, extended, "POLICY-EXTEND-1");

    long id =
        json(post(OPS_POLICIES, body, proposerSession)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andReturn())
            .get("id")
            .asLong();
    assertThat(policies.effective(effective.plusSeconds(60)).orElseThrow().applicationEndsAt())
        .isEqualTo(end);
    post(OPS_POLICIES + "/" + id + "/approve", body, proposerSession)
        .andExpect(status().isForbidden());
    post(
            OPS_POLICIES + "/" + id + "/approve",
            policyBody("EXTEND", effective, start, extended.plusSeconds(1), "POLICY-EXTEND-1"),
            approverSession)
        .andExpect(status().isConflict());
    post(OPS_POLICIES + "/" + id + "/approve", body, approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(policies.effective(effective.plusSeconds(60)).orElseThrow().applicationEndsAt())
        .isEqualTo(extended);
    mockMvc
        .perform(get(OPS_POLICIES + "/" + id + "/issuance").cookie(approverSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.claimed").value(0))
        .andExpect(jsonPath("$.discountTotalWon").value(0));
    assertThat(auditCount("LAUNCH_PAID_PROMOTION_POLICY_APPROVED")).isEqualTo(1);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_launch_paid_promotion_policy_revision"
                    + " SET first_payment_discount_percent = 10 WHERE id = ?",
                id),
        "55000",
        "only independent policy approval is allowed");
  }

  @Test
  void koreanCalendarMonthsMatchBetweenTheServiceAndTheDatabase() {
    for (String anchor :
        List.of(
            "2026-12-07T00:00:00+09:00",
            "2026-12-31T23:59:59+09:00",
            "2027-01-29T12:00:00+09:00",
            "2027-01-31T00:00:00+09:00",
            "2027-03-31T15:00:00+09:00",
            "2027-08-31T08:00:00+09:00",
            "2027-10-31T09:00:00+09:00",
            "2027-11-30T23:00:00+09:00",
            "2028-02-29T00:00:00+09:00",
            "2026-12-31T15:30:00Z")) {
      Instant at = OffsetDateTime.parse(anchor).toInstant();
      for (int free : new int[] {0, 1, 3, 12}) {
        Schedule schedule = LaunchPaidPromotionSchedule.schedule(at, free);
        Instant paidEnd =
            jdbcTemplate
                .queryForObject(
                    "SELECT ((?::timestamptz AT TIME ZONE 'Asia/Seoul') + interval '1 month')"
                        + " AT TIME ZONE 'Asia/Seoul'",
                    Timestamp.class,
                    Timestamp.from(at))
                .toInstant();
        Instant freeEnd =
            jdbcTemplate
                .queryForObject(
                    "SELECT ((?::timestamptz AT TIME ZONE 'Asia/Seoul')"
                        + " + make_interval(months => ?)) AT TIME ZONE 'Asia/Seoul'",
                    Timestamp.class,
                    Timestamp.from(at),
                    1 + free)
                .toInstant();
        assertThat(schedule.paidPeriodEndsAt()).as(anchor).isEqualTo(paidEnd);
        assertThat(schedule.freePeriodEndsAt()).as(anchor + " +" + free).isEqualTo(freeEnd);
      }
    }
  }

  private String policyBody(
      String action, Instant effective, Instant starts, Instant ends, String evidence) {
    return """
    {"programCode":"%s","action":"%s","effectiveAt":"%s","applicationStartsAt":"%s",
     "applicationEndsAt":"%s","firstPaymentDiscountPercent":50,"freeMonthsAfterFirstPayment":3,
     "eligiblePlanCodes":["PERSONAL","PRO","BUSINESS"],"capacity":null,
     "firstPaymentDeadlineAt":null,"excludeSpecialTargets":true,"publicVisible":true,
     "publicTitle":"출시 유료 혜택","publicDescription":"첫 달 반값","internalDescription":"연장 시험",
     "evidenceReference":"%s"}
    """
        .formatted(PROGRAM, action, effective, starts, ends, evidence);
  }

  private LaunchPaidPromotionService service(boolean enabled, boolean requireLiveCard) {
    return new LaunchPaidPromotionService(
        jdbcClient,
        offsetClock,
        advisoryLock,
        closureMemberships,
        termsCatalog,
        termsAgreements,
        purchaseConsents,
        billingCustomers,
        billingContext,
        gatewayRouter,
        idempotentRequests,
        objectMapper,
        policies,
        enabled,
        requireLiveCard);
  }

  private void contractAndConsent(Owner office, PlanCode plan) {
    promotions.contract(office.principal(), contractRequest(offerFor(office, plan)), null);
    PromotionStatus ready = promotions.status(office.principal(), null);
    assertThat(promotions.consent(office.principal(), consentRequest(ready), null).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
  }

  private Offer offerFor(Owner office, PlanCode plan) {
    Offer offer = promotions.status(office.principal(), plan).offer();
    assertThat(offer).isNotNull();
    return offer;
  }

  private String contractBody(Offer offer) {
    return objectMapper.writeValueAsString(contractRequest(offer));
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
        true);
  }

  private static ConsentRequest consentRequest(PromotionStatus status) {
    return new ConsentRequest(
        status.contract().contractId(),
        status.consent().termsVersion(),
        status.contract().monthlyAmountWon(),
        status.contract().firstPaymentAmountWon(),
        status.consent().statementHash(),
        true);
  }

  private long seedPolicy(Instant startsAt, Instant endsAt, Integer capacity) {
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      return jdbcTemplate.queryForObject(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment,
               eligible_plan_codes, capacity, exclude_special_targets, public_visible,
               public_title, public_description, evidence_reference, proposed_at, approved_at)
          VALUES (?, 'SCHEDULE', now() - interval '2 days', ?, ?, 50, 3,
                  ARRAY['PERSONAL', 'PRO', 'BUSINESS'], ?, true, true, '출시 유료 혜택',
                  '첫 달 반값, 이후 3개월 무료', ?, now(), now())
          RETURNING id
          """,
          Long.class,
          PROGRAM,
          Timestamp.from(startsAt),
          Timestamp.from(endsAt),
          capacity,
          DIRECTIVE);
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
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt.minusSeconds(5));
    long subscriptionId =
        new BillingFixtures(jdbcTemplate)
            .subscription(officeId)
            .status("PRE_PAYMENT")
            .prePaymentSince(joinedAt)
            .insert();
    new BillingFixtures(jdbcTemplate)
        .billingCustomerWithKey(
            officeId, "customer-key-" + officeId, billingKeyCipher.encrypt("plain-billing-key-1"));
    return new Owner(owner, memberSession(owner), officeId, subscriptionId);
  }

  private long insertTarget(TestData.Staff owner, long proposerId, String license) {
    return jdbcTemplate.queryForObject(
        """
        INSERT INTO billing_launch_promotion_target
            (policy_version, registration_authority, real_estate_license_number, offer,
             evidence_reference, proposed_by_operator_id)
        VALUES (?, ?, ?, 'OUTREACH', 'TEST-EVIDENCE', ?) RETURNING id
        """,
        Long.class,
        LaunchPromotionEnrollmentService.POLICY_VERSION,
        owner.office().getRegistrationAuthority(),
        license,
        proposerId);
  }

  private void recordVerifiedRegistration(TestData.Staff owner, Instant reviewedAt) {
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
        Timestamp.from(reviewedAt),
        owner.office().getId());
  }

  private Instant currentPeriodEnd(long subscriptionId) {
    return jdbcTemplate
        .queryForObject(
            "SELECT current_period_end FROM subscription WHERE id = ?",
            Timestamp.class,
            subscriptionId)
        .toInstant();
  }

  private Instant databaseNow() {
    return jdbcTemplate.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
  }

  private static void assertBusiness(ThrowingCallable operation, ErrorCode code) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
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

  private record Owner(TestData.Staff owner, Cookie session, long officeId, long subscriptionId) {
    StaffPrincipal principal() {
      return owner.principal();
    }
  }
}
