package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.mapper.AuthMapper;
import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AccessJudgement;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.RetentionClass;
import com.sairo.be.domain.billing.dto.WithdrawalOriginals.Source;
import com.sairo.be.domain.billing.dto.request.ConfirmedRetryRequest;
import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.dto.request.RefundRequestCreateRequest;
import com.sairo.be.domain.billing.dto.request.SubscriptionPurchaseConsentRequest;
import com.sairo.be.domain.billing.entity.BillingInvoice;
import com.sairo.be.domain.billing.entity.RefundReasonCode;
import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.repository.ApprovalsAfterCancellation;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Channel;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Decision;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Determination;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.AmountBreakdown;
import com.sairo.be.domain.billing.service.AuthSuspensionService;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingContextService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.BillingPlanService;
import com.sairo.be.domain.billing.service.CancellationService;
import com.sairo.be.domain.billing.service.ConsentChecker;
import com.sairo.be.domain.billing.service.ConsentWithdrawals;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.domain.billing.service.FlatRateContractService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionSchedule;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionSchedule.Schedule;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.Offer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.State;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.WithdrawRequest;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicyService;
import com.sairo.be.domain.billing.service.PurchaseConsentService;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.billing.service.RefundProcessingService;
import com.sairo.be.domain.billing.service.RefundProcessingService.ReviewCommand;
import com.sairo.be.domain.billing.service.RefundRequestService;
import com.sairo.be.domain.billing.service.RefundSubscriptionEndService;
import com.sairo.be.domain.billing.service.SeatPlanQuery;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService;
import com.sairo.be.domain.billing.service.WithdrawalOriginalService.Registration;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.domain.ops.dto.request.OpsOfficeReapproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.service.OfficeRevocationService;
import com.sairo.be.domain.ops.service.OperatorRegistrationReviewService;
import com.sairo.be.domain.ops.service.OpsLaunchPaidPromotionPolicyService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.IdempotentRequests;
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
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.billing.withdrawal-originals.enabled=true",
      "sairo.billing.withdrawal-originals.synthetic-schedules=true"
    })
@Import(LaunchPaidPromotionIntegrationTest.OffsetClockConfig.class)
class LaunchPaidPromotionIntegrationTest extends OpsConsoleTestBase {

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

  private static final String ROOT = "/api/subscriptions/launch-paid-promotion";
  private static final String OPS_POLICIES = "/api/ops/launch-paid-promotion-policies";
  private static final String OPS_ISSUANCE = "/api/ops/special-promotion-issuance";
  private static final String PROGRAM = LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM;
  private static final String DIRECTIVE = "REPRESENTATIVE_DIRECTIVE_20261206";

  @Autowired private OffsetClock offsetClock;
  @Autowired private CancellationService cancellationService;
  @Autowired private StepUpState stepUpState;
  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private LaunchPaidPromotionPolicyService policies;
  @Autowired private OpsLaunchPaidPromotionPolicyService promotionPolicies;
  @Autowired private LaunchPromotionPolicyService generalPolicies;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private SubscriptionCurrentService subscriptionCurrent;
  @Autowired private BillingPlanService billingPlans;
  @Autowired private PurchaseConsentService legacyConsent;
  @Autowired private BillingJobService billingJob;
  @Autowired private BillingChargeService chargeService;
  @Autowired private InvoiceIssuer invoiceIssuer;
  @MockitoSpyBean private StubPaymentGateway paymentGateway;
  @Autowired private SubscriptionRepository subscriptionRepository;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private WithdrawalOriginalService withdrawalOriginals;
  @MockitoSpyBean private AdvisoryLock advisoryLock;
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
  @Autowired private RefundRequestService refundRequests;
  @Autowired private ConsentWithdrawals consentWithdrawals;
  @Autowired private ConsentChecker consentChecker;
  @Autowired private ReconciliationAlertService reconciliationAlerts;
  @Autowired private RefundProcessingService refundProcessing;
  @Autowired private OperatorRegistrationReviewService registrations;
  @Autowired private OfficeRevocationService revocations;
  @Autowired private AuthSuspensionService suspensions;
  @Autowired private AccessContextService accessContext;
  @Autowired private SeatPlanQuery seatPlans;
  @MockitoSpyBean private RefundSubscriptionEndService subscriptionEnds;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  @DynamicPropertySource
  static void enableLaunchPaidPromotion(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-paid-promotion-enabled", () -> true);
    properties.add("sairo.billing.launch-offer-published", () -> true);
    properties.add("sairo.billing.refund-subscription-end-enabled", () -> true);
    properties.add("sairo.billing.revoked-office-settlement-enabled", () -> true);
  }

  private void setEmailVerified(Long userId, boolean verified) {
    jdbcTemplate.update(
        "UPDATE app_user SET email_verified_at = "
            + (verified ? "now()" : "NULL")
            + " WHERE id = ?",
        userId);
  }

  private BillingFixtures refundOperators;

  @BeforeEach
  void resetGateway() {
    paymentGateway.reset();
    refundOperators = new BillingFixtures(jdbcTemplate);
  }

  @AfterEach
  void restore() {
    ReflectionTestUtils.setField(subscriptionEnds, "enabled", true);
    offsetClock.reset();
    paymentGateway.reset();
  }

  static Stream<Arguments> plansAndFirstPaymentTimes() {
    return Stream.of(
        Arguments.of(PlanCode.PERSONAL, 39000L, 19500L, null),
        // 1월 31일 첫 결제: 유료 끝 2월 28일, 무료 끝 5월 31일(말일 보정)
        Arguments.of(PlanCode.PRO, 59000L, 29500L, "01-31T00:30:00+09:00"),
        // 10월 31일 첫 결제: 유료 끝 11월 30일, 무료 끝 2028년 2월 29일(윤년)
        Arguments.of(PlanCode.BUSINESS, 79000L, 39500L, "10-31T09:00:00+09:00"));
  }

  private static Instant upcoming(String monthDayAndTime) {
    Instant now = Instant.now();
    OffsetDateTime thisYear =
        OffsetDateTime.parse(now.atZone(ZoneId.of("Asia/Seoul")).getYear() + "-" + monthDayAndTime);
    return (thisYear.toInstant().isAfter(now) ? thisYear : thisYear.plusYears(1)).toInstant();
  }

  @ParameterizedTest
  @MethodSource("plansAndFirstPaymentTimes")
  void halfPriceFirstMonthThenThreeFreeMonthsWithoutInvoicesThenTheNormalPrice(
      PlanCode plan, long monthly, long first, String firstPaymentAt) throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    if (firstPaymentAt != null) {
      offsetClock.advanceTo(upcoming(firstPaymentAt));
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
    long monthlyVat = plan == PlanCode.PERSONAL ? 3545L : plan == PlanCode.PRO ? 5364L : 7182L;
    long firstVat = plan == PlanCode.PERSONAL ? 1773L : plan == PlanCode.PRO ? 2682L : 3591L;
    AmountBreakdown monthlyBreakdown =
        new AmountBreakdown(monthly - monthlyVat, monthlyVat, monthly);
    AmountBreakdown firstBreakdown = new AmountBreakdown(first - firstVat, firstVat, first);
    assertThat(offer.vatAmountWon()).isEqualTo(monthlyVat);
    assertThat(offer.firstPaymentVatAmountWon()).isEqualTo(firstVat);
    assertThat(offer.amountBreakdown()).isEqualTo(monthlyBreakdown);
    assertThat(offer.firstPaymentBreakdown()).isEqualTo(firstBreakdown);
    assertThat(offer.statement())
        .contains("50% 할인", String.format("%,d원", first), "3개월은 이용료를 청구하지 않고", "결제가 실행되지 않습니다");
    assertThat(eligible.schedule().confirmed()).isFalse();

    setEmailVerified(principal.userId(), false);
    assertBusiness(
        () -> promotions.contract(principal, contractRequest(offer), "lpp-gate-" + plan),
        ErrorCode.VERIFIED_EMAIL_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isZero();
    setEmailVerified(principal.userId(), true);

    String contractId;
    if (firstPaymentAt == null) {
      JsonNode contracted =
          json(
              post(ROOT + "/contract", contractBody(offer), office.session())
                  .andExpect(status().isOk())
                  .andExpect(jsonPath("$.state").value("READY_FOR_CONSENT"))
                  .andExpect(jsonPath("$.contract.firstPaymentAmountWon").value(first))
                  .andExpect(jsonPath("$.contract.vatAmountWon").value(monthlyVat))
                  .andExpect(
                      jsonPath("$.contract.amountBreakdown.supplyAmount")
                          .value(monthly - monthlyVat))
                  .andExpect(jsonPath("$.contract.amountBreakdown.vatAmount").value(monthlyVat))
                  .andExpect(jsonPath("$.contract.amountBreakdown.totalAmount").value(monthly))
                  .andExpect(
                      jsonPath("$.contract.firstPaymentBreakdown.supplyAmount")
                          .value(first - firstVat))
                  .andExpect(jsonPath("$.contract.firstPaymentBreakdown.vatAmount").value(firstVat))
                  .andExpect(jsonPath("$.contract.firstPaymentBreakdown.totalAmount").value(first))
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
    setEmailVerified(principal.userId(), false);
    assertBusiness(
        () -> promotions.consent(principal, consentRequest(ready), "lpp-gate-consent-" + plan),
        ErrorCode.VERIFIED_EMAIL_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    setEmailVerified(principal.userId(), true);
    assertThat(promotions.consent(principal, consentRequest(ready), "lpp-consent-" + plan).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(promotions.consent(principal, consentRequest(ready), "lpp-consent-" + plan).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    setEmailVerified(principal.userId(), false);
    assertThat(promotions.consent(principal, consentRequest(ready), "lpp-consent-" + plan).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(promotions.consent(principal, consentRequest(ready), null).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    setEmailVerified(principal.userId(), true);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(contractId).isEqualTo(ready.contract().contractId().toString());

    var current = subscriptionCurrent.current(principal);
    assertThat(current.nextChargeAmount()).isEqualTo(first);
    assertThat(current.nextChargeBreakdown()).isEqualTo(firstBreakdown);
    assertThat(current.priceVersion()).isEqualTo("FLAT-" + plan + "-1-LPP50");
    assertBusiness(() -> directPayment.firstPayment(principal, null), ErrorCode.QUOTE_SUPERSEDED);
    UUID expectedContract = UUID.fromString(contractId);
    assertBusiness(
        () ->
            directPayment.firstPayment(
                principal, new FirstPaymentRequest(expectedContract, 1, monthly)),
        ErrorCode.QUOTE_SUPERSEDED);
    assertBusiness(
        () ->
            directPayment.firstPayment(
                principal, new FirstPaymentRequest(expectedContract, 2, first)),
        ErrorCode.QUOTE_SUPERSEDED);
    assertBusiness(
        () ->
            directPayment.firstPayment(
                principal, new FirstPaymentRequest(UUID.randomUUID(), 1, first)),
        ErrorCode.QUOTE_SUPERSEDED);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();

    firstPayment(principal);
    Cookie activeSession =
        sessions.cookie(
            sessions.createMemberSession(principal, offsetClock.instant(), Instant.now()));
    mockMvc
        .perform(get("/api/subscriptions/seat-capacity").cookie(activeSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractStatus").value("ACTIVE"))
        .andExpect(jsonPath("$.planCode").value(plan.name()))
        .andExpect(jsonPath("$.occupiedSeats").value(1))
        .andExpect(jsonPath("$.memberLimit").value(offer.memberLimit()))
        .andExpect(jsonPath("$.remainingSeats").value(offer.memberLimit() - 1))
        .andExpect(jsonPath("$.monthlyAmountWon").value((int) monthly))
        .andExpect(jsonPath("$.activatedAt").isNotEmpty())
        .andExpect(jsonPath("$.expiresAt").isEmpty());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(paymentGateway.charges().getFirst().amount()).isEqualTo(first);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = ?"
                    + " AND supply_amount = ? AND vat_amount = ?",
                first,
                firstBreakdown.supplyAmount(),
                firstBreakdown.vatAmount()))
        .isEqualTo(1);
    if (firstPaymentAt == null) {
      mockMvc
          .perform(get("/api/billing/invoices").cookie(office.session()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items[0].amount").value(first))
          .andExpect(jsonPath("$.items[0].amountBreakdown.totalAmount").value(first))
          .andExpect(jsonPath("$.items[0].amountBreakdown.vatAmount").value(firstVat))
          .andExpect(jsonPath("$.items[0].amountBreakdown.supplyAmount").value(first - firstVat));
    }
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
    // 첫 결제는 시계를 옮긴 뒤 몇 초 지나 승인되므로 KST 날짜로 말일 보정을 확인한다.
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    int firstPaymentYear = schedule.paidPeriodStartsAt().atZone(seoul).getYear();
    if (firstPaymentAt != null && plan == PlanCode.PRO) {
      assertThat(schedule.paidPeriodEndsAt().atZone(seoul).toLocalDate())
          .isEqualTo(java.time.YearMonth.of(firstPaymentYear, 2).atEndOfMonth());
      assertThat(schedule.freePeriodEndsAt().atZone(seoul).toLocalDate())
          .isEqualTo(java.time.LocalDate.of(firstPaymentYear, 5, 31));
    }
    if (firstPaymentAt != null && plan == PlanCode.BUSINESS) {
      assertThat(schedule.freePeriodEndsAt().atZone(seoul).toLocalDate())
          .isEqualTo(java.time.YearMonth.of(firstPaymentYear + 1, 2).atEndOfMonth());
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

    PromotionStatus renewal = promotions.status(principal, null);
    assertThat(renewal.reconsentRequired()).isTrue();
    assertThat(renewal.schedule().renewalConsentRecorded()).isFalse();
    assertThat(renewal.consent().statement()).contains("최초 정상 월 구독료 전환 동의.");
    PromotionStatus renewed =
        promotions.consent(principal, consentRequest(renewal), "lpp-normal-renewal-" + plan);
    assertThat(renewed.schedule().renewalConsentRecorded()).isTrue();
    assertThat(paymentGateway.charges()).hasSize(1);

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
  void normalRenewalRequiresSeparateConsentOnlyWithinTheLastThirtyDays() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PERSONAL);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());

    offsetClock.advanceTo(freeEnd.minus(30, ChronoUnit.DAYS).minusSeconds(1));
    assertThat(promotions.status(principal, null).reconsentRequired()).isFalse();
    offsetClock.advanceTo(freeEnd.minus(30, ChronoUnit.DAYS));
    PromotionStatus opens = promotions.status(principal, null);
    assertThat(opens.reconsentRequired()).isTrue();
    assertThat(opens.schedule().renewalConsentRecorded()).isFalse();
    MockHttpSession cancellationSession = new MockHttpSession();
    stepUpState.grant(cancellationSession);
    cancellationService.cancel(principal, cancellationSession);
    billingJob.runLaunchRenewalNotices(offsetClock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM system_job_run WHERE office_id = ?"
                    + " AND job_name = 'billing-launch-renewal-consent-notice'",
                principal.officeId()))
        .isZero();
    cancellationService.withdraw(principal);
    billingJob.runLaunchRenewalNotices(offsetClock.instant());
    billingJob.runLaunchRenewalNotices(offsetClock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM notification WHERE office_id = ?"
                    + " AND notification_type = 'PLAN_CHANGED' AND message LIKE '%정상 월 요금%'",
                principal.officeId()))
        .isEqualTo(1);

    for (long days : List.of(14L, 7L, 1L)) {
      offsetClock.advanceTo(freeEnd.minus(days, ChronoUnit.DAYS));
      billingJob.runLaunchRenewalNotices(offsetClock.instant());
      billingJob.runLaunchRenewalNotices(offsetClock.instant());
    }
    assertThat(
            count(
                "SELECT count(*) FROM system_job_run WHERE office_id = ?"
                    + " AND job_name = 'billing-launch-renewal-consent-notice'",
                principal.officeId()))
        .isEqualTo(4);
    assertThat(paymentGateway.charges()).hasSize(1);

    offsetClock.advanceTo(freeEnd);
    assertBusiness(
        () -> promotions.consent(principal, consentRequest(opens), "lpp-expired-renewal"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    billingJob.runRenewals(offsetClock.instant());
    var ended = subscriptionCurrent.current(principal);
    assertThat(ended.status()).isEqualTo("ENDED");
    assertThat(ended.nextChargeAt()).isNull();
    assertThat(ended.nextChargeAmount()).isNull();
    assertThat(ended.outstandingAmount()).isZero();
    assertThat(ended.canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ENDED'",
                office.subscriptionId()))
        .isEqualTo(1);
  }

  @Test
  void theStatementVersionSettingDefaultsToV1AndRejectsUnknownValues() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();

    Offer defaults = promotions.status(office.principal(), PlanCode.PERSONAL).offer();
    assertThat(defaults.statementVersion()).isEqualTo("LAUNCH_PAID_PROMOTION_CONTRACT_V1");
    Offer blank =
        serviceWithStatementVersion(" ").status(office.principal(), PlanCode.PERSONAL).offer();
    assertThat(blank.statementHash()).isEqualTo(defaults.statementHash());
    assertThatThrownBy(() -> serviceWithStatementVersion("V3"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> serviceWithStatementVersion("v2"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void aV1ContractNeedsNoRefundAcknowledgementAndRecordsOneWhenGiven() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner without = office();
    Owner with = office();

    promotions.contract(
        without.principal(), contractRequest(offerFor(without, PlanCode.PERSONAL)), null);
    promotions.contract(
        with.principal(), contractRequest(offerFor(with, PlanCode.PERSONAL), true), null);

    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_PAID_PROMOTION_CONTRACT_V1'"
                    + " AND refund_terms_ack_code IS NULL AND refund_terms_acknowledged_at IS NULL",
                without.officeId()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_PAID_PROMOTION_CONTRACT_V1'"
                    + " AND refund_terms_ack_code = 'REFUND_TERMS_ACK_V1'"
                    + " AND refund_terms_acknowledged_at = confirmed_at",
                with.officeId()))
        .isEqualTo(1);
  }

  @Test
  void aV2ContractRequiresTheRefundAcknowledgementAndRecordsItImmutably() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();

    Offer v1Offer = promotions.status(principal, PlanCode.PERSONAL).offer();
    Offer offer = v2.status(principal, PlanCode.PERSONAL).offer();
    assertThat(offer.statementVersion()).isEqualTo("LAUNCH_PAID_PROMOTION_CONTRACT_V2");
    assertThat(offer.statementHash()).isNotEqualTo(v1Offer.statementHash());
    assertThat(offer.statement()).contains("지금 승인한다고 가정하면");
    assertThat(v1Offer.statement()).doesNotContain("지금 승인한다고 가정하면");
    assertThat(offer.checkItems())
        .extracting(LaunchPaidPromotionService.CheckItem::code)
        .containsExactly("CHECK_FIRST_PAYMENT_V2", "CHECK_REFUND_TERMS_V2");
    assertThat(v1Offer.checkItems()).isNull();
    assertThat(objectMapper.valueToTree(v1Offer).has("checkItems")).isFalse();

    assertBusiness(
        () -> txContract(v2, principal, contractRequest(offer), "v2-missing"),
        ErrorCode.INVALID_REQUEST);
    assertBusiness(
        () -> txContract(v2, principal, contractRequest(offer, false), "v2-false"),
        ErrorCode.INVALID_REQUEST);
    assertBusiness(
        () -> txContract(v2, principal, contractRequest(v1Offer, true), "v2-v1-hash"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isZero();

    PromotionStatus contracted = txContract(v2, principal, contractRequest(offer, true), "v2-ok");
    assertThat(contracted.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(contracted.contract().statementVersion())
        .isEqualTo("LAUNCH_PAID_PROMOTION_CONTRACT_V2");
    PromotionStatus replay = txContract(v2, principal, contractRequest(offer, true), "v2-ok");
    assertThat(replay.state()).isEqualTo(contracted.state());
    assertThat(replay.contract().contractId()).isEqualTo(contracted.contract().contractId());
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_PAID_PROMOTION_CONTRACT_V2'"
                    + " AND statement_hash = ? AND refund_terms_ack_code = 'CHECK_REFUND_TERMS_V2'"
                    + " AND refund_terms_acknowledged_at = confirmed_at"
                    + " AND primary_ack_code = 'CHECK_FIRST_PAYMENT_V2'"
                    + " AND primary_acknowledged_at = confirmed_at",
                office.officeId(),
                offer.statementHash()))
        .isEqualTo(1);

    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_flat_rate_contract SET refund_terms_ack_code = NULL"
                        + " WHERE office_id = ?",
                    office.officeId()))
        .hasMessageContaining("immutable");
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_flat_rate_contract SET primary_ack_code = NULL"
                        + " WHERE office_id = ?",
                    office.officeId()))
        .hasMessageContaining("immutable");
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "DELETE FROM billing_flat_rate_contract WHERE office_id = ?",
                    office.officeId()))
        .hasMessageContaining("immutable");

    PromotionStatus ready = v2.status(principal, null);
    assertThat(ready.consent().statementVersion()).isEqualTo("LAUNCH_PAID_PROMOTION_CONSENT_V2");
    assertThat(ready.consent().statement())
        .contains("국민카드 카드 끝 4자리 1234로")
        .contains("대표가 요청해 첫 결제 금액을 전액 환불받으면");
    assertThat(ready.consent().checkItems())
        .extracting(LaunchPaidPromotionService.CheckItem::code)
        .containsExactly("CHECK_FIRST_PAYMENT_V2", "CHECK_REFUND_TERMS_V2");
    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(ready), "v2-first-missing"),
        ErrorCode.INVALID_REQUEST);
    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(ready, false), "v2-first-false"),
        ErrorCode.INVALID_REQUEST);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    assertThat(txConsent(v2, principal, consentRequest(ready, true), "v2-first-consent").state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_PAID_PROMOTION_CONSENT_V2'"
                    + " AND statement_hash = ?"
                    + " AND refund_terms_ack_code = 'CHECK_REFUND_TERMS_V2'"
                    + " AND refund_terms_acknowledged_at = recorded_at"
                    + " AND primary_ack_code = 'CHECK_FIRST_PAYMENT_V2'"
                    + " AND primary_acknowledged_at = recorded_at",
                office.officeId(),
                ready.consent().statementHash()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_flat_rate_paid_consent SET primary_ack_code = NULL"
                        + " WHERE office_id = ?",
                    office.officeId()))
        .hasMessageContaining("immutable");
  }

  @Test
  void oneFreeMonthSurvivesV2RestartAndCannotBeConfirmedWithDifferentTerms() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS),
        Instant.parse("2029-01-01T00:00:00Z"),
        null,
        null,
        1);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    Offer offer = v2.status(principal, PlanCode.PRO).offer();
    assertThat(v2.supportsPolicyFreeMonths(1)).isTrue();
    assertThat(v2.supportsPolicyFreeMonths(3)).isTrue();
    assertThat(v2.supportsPolicyFreeMonths(0)).isFalse();
    assertThat(v2.supportsPolicyFreeMonths(2)).isFalse();
    assertThat(offer.freeMonths()).isOne();
    assertThat(offer.statement()).contains("이어지는 1개월은").doesNotContain("3개월");
    assertBusiness(
        () -> txContract(v2, principal, contractRequest(offer), "one-no-ack"),
        ErrorCode.INVALID_REQUEST);
    PromotionStatus confirmed =
        txContract(v2, principal, contractRequest(offer, true), "one-confirm");
    assertThat(confirmed.contract().freeMonths()).isOne();
    LaunchPaidPromotionService restored = serviceWithStatementVersion("V2");
    PromotionStatus ready = restored.status(principal, null);
    assertThat(ready.contract().contractId()).isEqualTo(confirmed.contract().contractId());
    assertThat(ready.consent().statementVersion()).isEqualTo("LAUNCH_PAID_PROMOTION_CONSENT_V2");
    assertThat(ready.consent().statement()).contains("이어지는 1개월은").doesNotContain("3개월");
    assertBusiness(
        () -> txConsent(restored, principal, consentRequest(ready, false), "one-no-consent"),
        ErrorCode.INVALID_REQUEST);
    assertThat(txConsent(restored, principal, consentRequest(ready, true), "one-ok").state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ? AND"
                    + " statement_hash = ?",
                office.officeId(),
                ready.consent().statementHash()))
        .isOne();
  }

  @Test
  void aV2ContractIsRefusedUpFrontForAPolicyWithoutFreeMonths() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS),
        Instant.parse("2029-01-01T00:00:00Z"),
        null,
        null,
        0);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    Offer v1Offer = promotions.status(principal, PlanCode.PERSONAL).offer();
    assertThat(v1Offer.statement()).contains("첫 유료 1개월이 끝나면 이어서");

    PromotionStatus v2Status = v2.status(principal, PlanCode.PERSONAL);
    assertThat(v2Status.offer()).isNull();
    assertThat(v2Status.offerUnavailableReason()).isEqualTo("FEATURE_NOT_OPEN");
    assertBusiness(
        () -> txContract(v2, principal, contractRequest(v1Offer, true), "v2-zero-month"),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
  }

  @Test
  void aV1ContractWithoutFreeMonthsNeverGetsAV2FirstPurchaseStatementAfterTheSwitch() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS),
        Instant.parse("2029-01-01T00:00:00Z"),
        null,
        null,
        0);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    promotions.contract(
        principal, contractRequest(offerFor(office, PlanCode.PERSONAL)), "zero-month-v1");

    PromotionStatus ready = v2.status(principal, null);
    assertThat(ready.consent().statement()).isNull();
    assertThat(ready.consent().statementHash()).isNull();
    assertBusiness(
        () ->
            txConsent(
                v2,
                principal,
                new ConsentRequest(
                    ready.contract().contractId(),
                    ready.consent().termsVersion(),
                    ready.contract().monthlyAmountWon(),
                    ready.contract().firstPaymentAmountWon(),
                    "x",
                    true,
                    true),
                "zero-month-consent"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
  }

  @Test
  void aV2FirstPurchaseConsentWithAnotherStatementHashIsRefusedWithATermsMismatch() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    txContract(
        v2,
        principal,
        contractRequest(v2.status(principal, PlanCode.PERSONAL).offer(), true),
        "mismatch-contract");
    PromotionStatus v2View = v2.status(principal, null);
    PromotionStatus v1View = promotions.status(principal, null);
    assertThat(v1View.consent().statementHash()).isNotEqualTo(v2View.consent().statementHash());

    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(v1View, true), "mismatch-v1-hash"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertBusiness(
        () ->
            txConsent(
                v2,
                principal,
                new ConsentRequest(
                    v2View.contract().contractId(),
                    v2View.consent().termsVersion(),
                    v2View.contract().monthlyAmountWon(),
                    v2View.contract().firstPaymentAmountWon(),
                    "0".repeat(64),
                    true,
                    true),
                "mismatch-garbage-hash"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    assertThat(txConsent(v2, principal, consentRequest(v2View, true), "mismatch-ok").state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
  }

  @Test
  void aV2FirstPurchaseConsentWithoutAnIssuerNameUsesTheRegisteredCardWording() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    txContract(
        v2,
        principal,
        contractRequest(v2.status(principal, PlanCode.PERSONAL).offer(), true),
        "no-issuer-contract");
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_issuer = NULL WHERE office_id = ?", office.officeId());

    PromotionStatus ready = v2.status(principal, null);
    assertThat(ready.consent().statement()).contains("등록된 카드 끝 4자리 1234로");
    assertThat(txConsent(v2, principal, consentRequest(ready, true), "no-issuer-consent").state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_PAID_PROMOTION_CONSENT_V2'"
                    + " AND position('등록된 카드 끝 4자리 1234로' IN statement_text) > 0"
                    + " AND statement_hash = ?",
                office.officeId(),
                ready.consent().statementHash()))
        .isEqualTo(1);
  }

  @Test
  void aV2FirstPurchaseConsentNamesOnlyTheIssuerWhenEveryLastDigitIsMasked() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    txContract(
        v2, principal, contractRequest(v2.status(principal, PlanCode.PERSONAL).offer(), true), "k");
    PromotionStatus described = v2.status(principal, null);
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = NULL WHERE office_id = ?", office.officeId());

    PromotionStatus withoutLast4 = v2.status(principal, null);
    assertThat(withoutLast4.consent().statement())
        .contains("첫 결제를 직접 승인하면 국민카드 카드로 19,500원")
        .doesNotContain("끝 4자리");
    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(described, true), "v2-other-card-text"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    txConsent(v2, principal, consentRequest(withoutLast4, true), "v2-no-last4");
    firstPayment(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(19_500L, c -> c.amount());
  }

  @Test
  void aCardWhoseLastDigitsAreMaskedIsNeverDescribedByThemInANewConsent() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    txContract(
        v2, principal, contractRequest(v2.status(principal, PlanCode.PERSONAL).offer(), true), "k");
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = '159*' WHERE office_id = ?", office.officeId());

    PromotionStatus ready = v2.status(principal, null);
    assertThat(ready.consent().statement())
        .contains("첫 결제를 직접 승인하면 국민카드 카드로 19,500원")
        .doesNotContain("159")
        .doesNotContain("끝 4자리");
    assertThat(txConsent(v2, principal, consentRequest(ready, true), "masked").state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT statement_text FROM billing_flat_rate_paid_consent WHERE office_id = ?",
                String.class,
                office.officeId()))
        .isEqualTo(ready.consent().statement());
  }

  @Test
  void aPromotionConsentGivenEarlierStillPaysAndRenewsWhenTheStoredDigitsAreMasked() {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    txContract(
        v2, principal, contractRequest(v2.status(principal, PlanCode.PERSONAL).offer(), true), "k");
    txConsent(v2, principal, consentRequest(v2.status(principal, null), true), "first");
    String storedFirst =
        "SELECT statement_text || statement_hash FROM billing_flat_rate_paid_consent"
            + " WHERE office_id = ? AND statement_version = 'LAUNCH_PAID_PROMOTION_CONSENT_V2'";
    String given = jdbcTemplate.queryForObject(storedFirst, String.class, office.officeId());
    assertThat(given).contains("국민카드 카드 끝 4자리 1234로");
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = '159*' WHERE office_id = ?", office.officeId());

    assertThat(v2.status(principal, null).state()).isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    firstPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = v2.status(principal, null);
    assertThat(renewal.consent().statement())
        .contains("결제 수단은 등록한 카드(국민카드)입니다.")
        .doesNotContain("159")
        .doesNotContain("끝 4자리");
    txConsent(v2, principal, consentRequest(renewal, true), "renewal");

    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(v2.status(principal, null).state()).isEqualTo(State.NORMAL_BILLING);
    assertThat(jdbcTemplate.queryForObject(storedFirst, String.class, office.officeId()))
        .isEqualTo(given);
  }

  @Test
  void aRequestBodyWithoutTheFieldIsAcceptedByTheDefaultV1Server() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    Offer offer = offerFor(office, PlanCode.PERSONAL);

    JsonNode body = objectMapper.readTree(contractBody(offer));
    assertThat(body.has("refundTermsAcknowledged")).isFalse();
    post(ROOT + "/contract", contractBody(offer), office.session())
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.contract.statementVersion").value("LAUNCH_PAID_PROMOTION_CONTRACT_V1"));
  }

  @Test
  void aV2RenewalConsentRequiresTheRefundAcknowledgementAndSatisfiesTheChargeGate()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PERSONAL);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));

    PromotionStatus v1View = promotions.status(principal, null);
    PromotionStatus renewal = v2.status(principal, null);
    assertThat(renewal.consent().statementVersion()).isEqualTo("LAUNCH_RENEWAL_CONSENT_V2");
    assertThat(renewal.consent().statement()).startsWith("최초 정상 월 구독료 전환 동의.");
    assertThat(renewal.consent().checkItems())
        .extracting(LaunchPaidPromotionService.CheckItem::code)
        .containsExactly("CHECK_CONVERSION_V2", "CHECK_REFUND_TERMS_V2");
    assertThat(v1View.consent().checkItems()).isNull();
    assertThat(renewal.consent().statementHash()).isNotEqualTo(v1View.consent().statementHash());
    assertThat(v1View.consent().statementVersion()).isEqualTo("FLAT_RATE_PAID_RECONSENT_V1");

    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(renewal), "v2-renew-missing"),
        ErrorCode.INVALID_REQUEST);
    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(renewal, false), "v2-renew-false"),
        ErrorCode.INVALID_REQUEST);
    assertBusiness(
        () -> txConsent(v2, principal, consentRequest(v1View, true), "v2-renew-v1-hash"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE statement_version"
                    + " = 'LAUNCH_RENEWAL_CONSENT_V2'"))
        .isZero();

    PromotionStatus renewed =
        txConsent(v2, principal, consentRequest(renewal, true), "v2-renew-ok");
    assertThat(renewed.schedule().renewalConsentRecorded()).isTrue();
    assertThat(txConsent(v2, principal, consentRequest(renewal, true), "v2-renew-ok").state())
        .isEqualTo(renewed.state());
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ?"
                    + " AND statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'"
                    + " AND statement_hash = ? AND refund_terms_ack_code = 'CHECK_REFUND_TERMS_V2'"
                    + " AND refund_terms_acknowledged_at = recorded_at"
                    + " AND primary_ack_code = 'CHECK_CONVERSION_V2'"
                    + " AND primary_acknowledged_at = recorded_at",
                office.officeId(),
                renewal.consent().statementHash()))
        .isEqualTo(1);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_flat_rate_paid_consent SET refund_terms_acknowledged_at = now()"
                        + " WHERE office_id = ?",
                    office.officeId()))
        .hasMessageContaining("immutable");
    assertThat(paymentGateway.charges()).hasSize(1);

    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.NORMAL_BILLING);
  }

  @Test
  void aWithdrawnRenewalOnAReplacementCardDoesNotSuppressNoticesOrStartPastDue() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PERSONAL);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());

    offsetClock.advanceTo(freeEnd.minus(30, ChronoUnit.DAYS));
    ConsentRequest original = consentRequest(promotions.status(principal, null));
    promotions.consent(principal, original, "lpp-original-card");
    assertThat(subscriptionCurrent.current(principal).nextChargeAt().toInstant())
        .isEqualTo(freeEnd);

    offsetClock.advanceTo(freeEnd.minus(14, ChronoUnit.DAYS));
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = ?, billing_key_encrypted = ?"
            + " WHERE office_id = ?",
        Timestamp.from(offsetClock.instant()),
        billingKeyCipher.encrypt("synthetic-replacement-key"),
        principal.officeId());
    PromotionStatus replaced = promotions.status(principal, null);
    assertThat(replaced.reconsentRequired()).isTrue();
    assertThat(replaced.schedule().renewalConsentRecorded()).isFalse();
    assertBusiness(
        () -> promotions.consent(principal, original, "lpp-stale-card"),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    PromotionStatus renewed =
        promotions.consent(principal, consentRequest(replaced), "lpp-replacement-card");
    assertThat(renewed.schedule().renewalConsentRecorded()).isTrue();

    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    transactionTemplate.executeWithoutResult(
        tx ->
            consentWithdrawals.record(
                subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                offsetClock.instant()));
    PromotionStatus withdrawn = promotions.status(principal, null);
    assertThat(withdrawn.reconsentRequired()).isTrue();
    assertThat(withdrawn.schedule().renewalConsentRecorded()).isFalse();
    assertThat(subscriptionCurrent.current(principal).nextChargeAt()).isNull();
    billingJob.runLaunchRenewalNotices(offsetClock.instant());
    billingJob.runLaunchRenewalNotices(offsetClock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM system_job_run WHERE office_id = ?"
                    + " AND job_name = 'billing-launch-renewal-consent-notice'",
                principal.officeId()))
        .isEqualTo(1);

    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void aConversionConsentWithdrawnAfterItsInvoiceFailedIsNotChargedOnALaterGeneralReconsent()
      throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(offsetClock.instant());
    Long invoiceId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE subscription_id = ? AND status = 'FAILED'",
            Long.class,
            office.subscriptionId());
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isTrue();

    offsetClock.advanceTo(freeEnd.plusSeconds(60));
    withdrawPurchaseConsent(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(90));
    PromotionStatus general = promotions.status(principal, null);
    assertThat(general.consent().statement()).contains("철회된 구독 구매 동의를 다시 받습니다");
    promotions.consent(principal, consentRequest(general), "lpp-general-after-withdrawal");

    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> chargeService.charge(invoiceId), ErrorCode.CONSENT_TERMS_MISMATCH);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @Test
  void aGeneralReconsentBeforeTheRenewalJobKeepsTheConversionConsentAndChargesTheNormalPrice()
      throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = consentToTheNormalPrice(office);
    long conversionConsent = latestPurchaseConsent(office);
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", freeEnd.plusSeconds(5), false);

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    PromotionStatus general = promotions.status(principal, null);
    assertThat(general.reconsentRequired()).isFalse();
    assertShowsTheStoredConsent(general, conversionConsent);
    promotions.consent(principal, consentRequest(general), "lpp-stored-before-renewal");
    assertThat(latestPurchaseConsent(office)).isEqualTo(conversionConsent);
    PromotionStatus kept =
        promotions.consent(
            principal,
            reconsentToThePublishedTerms(office, general, "1.2"),
            "lpp-general-before-renewal");
    assertThat(kept.schedule().renewalConsentRecorded()).isTrue();
    assertThat(kept.reconsentRequired()).isFalse();
    assertThat(latestPurchaseConsent(office)).isEqualTo(conversionConsent);
    assertShowsTheStoredConsent(kept, conversionConsent);
    assertShowsTheStoredConsent(promotions.status(principal, null), conversionConsent);
    assertThat(subscriptionCurrent.current(principal).nextChargeAt().toInstant())
        .isEqualTo(freeEnd);

    offsetClock.advanceTo(freeEnd.plusSeconds(40));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE subscription_id = ? AND status = 'PAID'"
                    + " AND billing_period_start = ? AND purchase_consent_id = ?",
                office.subscriptionId(),
                Timestamp.from(freeEnd),
                conversionConsent))
        .isEqualTo(1);

    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.3", freeEnd.plusSeconds(50), true);
    offsetClock.advanceTo(freeEnd.plusSeconds(60));
    PromotionStatus settled = promotions.status(principal, null);
    assertThat(settled.reconsentRequired()).isTrue();
    assertThat(settled.consent().termsVersion()).isEqualTo("1.3");
    PromotionStatus renewed =
        promotions.consent(principal, consentRequest(settled), "lpp-general-after-renewal");
    assertThat(latestPurchaseConsent(office)).isGreaterThan(conversionConsent);
    assertShowsTheStoredConsent(renewed, latestPurchaseConsent(office));
    offsetClock.advanceTo(currentPeriodEnd(office.subscriptionId()).plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(3);
  }

  @Test
  void aTermsRevisionThatRequiresReconsentNeverChargesOnTheEarlierConversionConsent()
      throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = consentToTheNormalPrice(office);
    long conversionConsent = latestPurchaseConsent(office);
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", freeEnd.plusSeconds(5), true);

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    PromotionStatus general = promotions.status(principal, null);
    assertThat(general.reconsentRequired()).isTrue();
    promotions.consent(principal, consentRequest(general), "lpp-general-required");
    assertThat(latestPurchaseConsent(office)).isGreaterThan(conversionConsent);

    offsetClock.advanceTo(freeEnd.plusSeconds(40));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
  }

  @Test
  void aReconsentAfterTheRenewalFailedForNewTermsNeverPaysAndEndsAfterThirtyDays()
      throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = consentToTheNormalPrice(office);
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", freeEnd.plusSeconds(5), true);

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    PromotionStatus general = promotions.status(principal, null);
    assertThat(general.reconsentRequired()).isTrue();
    promotions.consent(principal, consentRequest(general), "lpp-general-after-past-due");

    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    offsetClock.advanceTo(freeEnd.plus(8, ChronoUnit.DAYS).plusSeconds(60));
    billingJob.runDelinquency(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_RESTRICTED");
    offsetClock.advanceTo(freeEnd.plus(30, ChronoUnit.DAYS).plusSeconds(60));
    billingJob.runDelinquency(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theFirstNormalPriceFollowsTheVerifiedApprovalDay(boolean withdrawn) throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    offsetClock.advanceTo(OffsetDateTime.parse("2027-12-30T23:59:00+09:00").toInstant());
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(principal);
    long first = count("SELECT id FROM billing_invoice");
    Instant approved = OffsetDateTime.parse("2027-12-31T00:01:00+09:00").toInstant();
    offsetClock.advanceTo(approved.plus(5, ChronoUnit.MINUTES));
    paymentGateway.resolve(
        paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile(first)).isPresent();
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    Instant freeEnd = OffsetDateTime.parse("2028-04-30T00:01:00+09:00").toInstant();
    assertThat(currentPeriodEnd(office.subscriptionId())).isEqualTo(freeEnd);

    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = v2.status(principal, null);
    assertThat(renewal.consent().statement()).contains("매월 31일(그 날짜가 없는 달은 그달 말일)에");
    txConsent(v2, principal, consentRequest(renewal, true), "lpp-approval-day");
    long conversionConsent = latestPurchaseConsent(office);
    if (withdrawn) {
      offsetClock.advanceTo(freeEnd.minus(1, ChronoUnit.DAYS));
      withdrawPurchaseConsent(office);
    }
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());

    assertThat(subscriptionStatus(office.subscriptionId()))
        .isEqualTo(withdrawn ? "ENDED" : "ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(withdrawn ? 1 : 2);
    assertThat(
            count(
                """
                SELECT count(*) FROM billing_invoice renewed
                  JOIN subscription s ON s.id = renewed.subscription_id
                 WHERE renewed.id <> ? AND renewed.status = 'PAID'
                   AND renewed.service_period_end IS NULL AND renewed.purchase_consent_id = ?
                   AND renewed.billing_period_start = ? AND renewed.billing_period_end = ?
                   AND s.cycle_anchor_at = ? AND s.current_period_end = renewed.billing_period_end
                """,
                first,
                conversionConsent,
                Timestamp.from(freeEnd),
                Timestamp.from(OffsetDateTime.parse("2028-05-31T00:01:00+09:00").toInstant()),
                Timestamp.from(approved)))
        .isEqualTo(withdrawn ? 0 : 1);
  }

  @Test
  void theConversionConsentNamesTheDayTheMonthEndSubscriptionIsActuallyRenewedOn()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    offsetClock.advanceTo(OffsetDateTime.parse("2027-12-31T09:00:00+09:00").toInstant());
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    assertThat(freeEnd.atZone(seoul).toLocalDate()).isEqualTo(java.time.LocalDate.of(2028, 4, 30));

    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = v2.status(principal, null);
    assertThat(renewal.consent().statement()).contains("매월 31일(그 날짜가 없는 달은 그달 말일)에");
    txConsent(v2, principal, consentRequest(renewal, true), "lpp-month-end");
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());

    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(currentPeriodEnd(office.subscriptionId()).atZone(seoul).toLocalDate())
        .isEqualTo(java.time.LocalDate.of(2028, 5, 31));
  }

  @Test
  void aContractClosedByRefundShowsTheSeatLimitTheDatabaseStillEnforces() throws Exception {
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.FIRST_PAYMENT_FULL_REFUND);
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");

    SeatPlanQuery.Capacity closed = seatPlans.capacity(office.officeId());
    assertThat(closed.contractStatus()).isEqualTo("EXPIRED");
    assertThat(closed.planCode()).isEqualTo("PRO");
    assertThat(closed.memberLimit()).isEqualTo(3);
    assertThat(closed.remainingSeats()).isEqualTo(2);

    approveDeputy(office.officeId());
    approveDeputy(office.officeId());
    assertThat(seatPlans.capacity(office.officeId()).remainingSeats()).isZero();
    assertPostgresRejects(
        () -> approveDeputy(office.officeId()), "23P50", "office seat capacity exceeded");
  }

  private void approveDeputy(long officeId) {
    jdbcTemplate.update(
        """
        INSERT INTO office_membership
          (office_id, user_id, role, status, request_source, employment_report_confirmed,
           training_confirmed, approved_at)
        VALUES (?, ?, 'DEPUTY', 'APPROVED', 'REQUEST', true, true, now())
        """,
        officeId,
        appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()).getId());
  }

  private void assertShowsTheStoredConsent(PromotionStatus shown, long purchaseConsentId) {
    Map<String, Object> stored =
        jdbcTemplate.queryForMap(
            "SELECT ta.terms_version, c.statement_version, c.statement_text, c.statement_hash"
                + " FROM billing_flat_rate_paid_consent c"
                + " JOIN terms_agreement ta ON ta.id = c.terms_agreement_id"
                + " WHERE c.purchase_consent_id = ?",
            purchaseConsentId);
    assertThat(shown.consent().consented()).isTrue();
    assertThat(shown.consent().termsVersion()).isEqualTo(stored.get("terms_version"));
    assertThat(shown.consent().statementVersion()).isEqualTo(stored.get("statement_version"));
    assertThat(shown.consent().statement()).isEqualTo(stored.get("statement_text"));
    assertThat(shown.consent().statementHash()).isEqualTo(stored.get("statement_hash"));
  }

  @Test
  void aWithdrawalSavedBeforeTheScheduledSendStopsIt() throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    AtomicBoolean withdrawn = beforeTheFinalCheck(office, () -> withdrawPurchaseConsent(office));

    billingJob.runRenewals(offsetClock.instant());

    assertThat(withdrawn).isTrue();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(lastAttempt(office)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(invoiceStatusFrom(office, freeEnd)).isEqualTo("CANCELLED");
    billingJob.runAll(offsetClock.instant().plus(Duration.ofMinutes(20)));
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(heldOrders()).isZero();
  }

  @Test
  void aCancellationSavedBeforeTheOwnerRetryIsSentStopsIt() throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = pastDueAfterTheFirstNormalPrice(office);
    AtomicBoolean cancelled = beforeTheFinalCheck(office, () -> cancelNow(office));

    assertBusiness(
        () -> directPayment.retryPayment(office.principal()), ErrorCode.INVALID_TRANSITION);

    assertThat(cancelled).isTrue();
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(lastAttempt(office)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(invoiceStatusFrom(office, freeEnd)).isEqualTo("CANCELLED");
    assertThat(heldOrders()).isZero();
  }

  @Test
  void aCancellationSavedBeforeTheFirstDiscountedPaymentIsSentStopsIt() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    AtomicBoolean cancelled = beforeTheFinalCheck(office, () -> cancelNow(office));

    assertBusiness(() -> firstPayment(office.principal()), ErrorCode.INVALID_TRANSITION);

    assertThat(cancelled).isTrue();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(lastAttempt(office)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(heldOrders()).isZero();
  }

  @Test
  void aCardDeletedBeforeTheSendIsNotCharged() throws Exception {
    Owner office = paidOffice();
    pastDueAfterTheFirstNormalPrice(office);
    AtomicBoolean deleted =
        beforeTheFinalCheck(
            office,
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_customer SET billing_key_encrypted = ? WHERE office_id = ?",
                    billingKeyCipher.encrypt("synthetic-other-key"),
                    office.officeId()));

    assertBusiness(
        () -> directPayment.retryPayment(office.principal()), ErrorCode.PAYMENT_METHOD_REQUIRED);

    assertThat(deleted).isTrue();
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    directPayment.retryPayment(office.principal());
    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(paymentGateway.charges().getLast().billingKey()).isEqualTo("synthetic-other-key");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
  }

  @Test
  void aWithdrawalAfterTheSendBeganWaitsForNothingAndStopsTheNextRenewal() throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    paymentGateway.delayCharges(4_000);
    CompletableFuture<Void> paying =
        CompletableFuture.runAsync(() -> billingJob.runRenewals(offsetClock.instant()));
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (paymentGateway.charges().size() < 2 && !paying.isDone()) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      Thread.sleep(20);
    }

    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("SET LOCAL lock_timeout = '2s'");
          advisoryLock.lockForTransaction("billing:subscription:" + office.subscriptionId());
          advisoryLock.lockForTransaction("billing:customer:" + office.officeId());
          consentWithdrawals.record(
              subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
              offsetClock.instant());
        });

    assertThat(paying).isNotDone();
    paying.join();
    paymentGateway.delayCharges(0);
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(invoiceStatusFrom(office, freeEnd)).isEqualTo("PAID");
    offsetClock.advanceTo(currentPeriodEnd(office.subscriptionId()).plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
  }

  @Test
  void anInvoiceIssuedBeforeTheTermsRequiredReconsentIsNeverSentOnTheEarlierConsent()
      throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(5));
    issueTheNormalPrice(office, freeEnd);
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", freeEnd.plusSeconds(10), true);

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    billingJob.runRenewals(offsetClock.instant());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    PromotionStatus general = promotions.status(principal, null);
    promotions.consent(principal, consentRequest(general), "lpp-general-after-issue");
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void theRetryIsOfferedOnlyWhenTheServerWouldAcceptItAfterTheTermsChange() throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = pastDueAfterTheFirstNormalPrice(office);
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isTrue();
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", freeEnd.plusSeconds(50), true);

    offsetClock.advanceTo(freeEnd.plusSeconds(60));
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    PromotionStatus general = promotions.status(principal, null);
    promotions.consent(principal, consentRequest(general), "lpp-general-after-failure");
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @Test
  void aCardRegisteredWhileTheInvoiceIsBeingIssuedIsNotChargedOnTheEarlierConsent()
      throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(5));
    transactionTemplate.executeWithoutResult(
        tx -> {
          replaceCard(office);
          CompletableFuture.runAsync(() -> issueTheNormalPrice(office, freeEnd)).join();
        });

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    billingJob.runRenewals(offsetClock.instant());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(invoiceStatusFrom(office, freeEnd)).isEqualTo("CANCELLED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
  }

  @Test
  void aCardRegisteredAfterTheInvoiceWasIssuedIsStillCharged() throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(5));
    issueTheNormalPrice(office, freeEnd);
    offsetClock.advanceTo(freeEnd.plusSeconds(10));
    replaceCard(office);

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    billingJob.runRenewals(offsetClock.instant());

    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges().getLast().billingKey())
        .isEqualTo("synthetic-replacement-key");
    assertThat(invoiceStatusFrom(office, freeEnd)).isEqualTo("PAID");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aReturningOfficeIsChargedOnlyWhenTheNewBillingDayIsTheAgreedOne(boolean declinedFirst)
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    offsetClock.advanceTo(upcoming("12-31T09:00:00+09:00"));
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    txConsent(v2, principal, consentRequest(v2.status(principal, null), true), "lpp-returning");
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(offsetClock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    offsetClock.advanceTo(freeEnd.plus(30, ChronoUnit.DAYS).plusSeconds(60));
    billingJob.runDelinquency(offsetClock.instant());
    billingJob.runDelinquency(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");

    ZoneId seoul = ZoneId.of("Asia/Seoul");
    assertThat(offsetClock.instant().atZone(seoul).getDayOfMonth()).isEqualTo(30);
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).hasSize(2);

    offsetClock.advanceTo(freeEnd.plus(31, ChronoUnit.DAYS).plusSeconds(60));
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isTrue();
    if (declinedFirst) {
      paymentGateway.respondWith(PaymentStatus.FAILED);
      assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_FAILED);
      paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
      assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isTrue();
      offsetClock.advanceTo(freeEnd.plus(32, ChronoUnit.DAYS).plusSeconds(60));
      assertThat(offsetClock.instant().atZone(seoul).getDayOfMonth()).isEqualTo(1);
      assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
      assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);
      assertThat(paymentGateway.charges()).hasSize(3);
      return;
    }
    directPayment.retryPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(3);
    offsetClock.advanceTo(currentPeriodEnd(office.subscriptionId()).plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(4);
    assertThat(currentPeriodEnd(office.subscriptionId()).atZone(seoul).getDayOfMonth())
        .isEqualTo(31);
  }

  private Owner agreedToTheNormalPriceAfterPayingOn(String firstPaidAt) throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2030-01-01T00:00:00Z"), null);
    publishPrices();
    offsetClock.advanceTo(Instant.parse(firstPaidAt));
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(principal);
    offsetClock.advanceTo(currentPeriodEnd(office.subscriptionId()).minus(7, ChronoUnit.DAYS));
    txConsent(v2, principal, consentRequest(v2.status(principal, null), true), "lpp-agreed-day");
    return office;
  }

  private Instant endedAfterTheFirstNormalPriceFailed(Owner office) {
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(offsetClock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    offsetClock.advanceTo(freeEnd.plus(30, ChronoUnit.DAYS).plusSeconds(60));
    billingJob.runDelinquency(offsetClock.instant());
    billingJob.runDelinquency(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    return freeEnd;
  }

  private void assertRestartedOnceAndRenewedOn(
      Owner office, Instant restartedAt, String periodEnd, String nextPeriodEnd) {
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    int charged = paymentGateway.charges().size();
    Instant paidThrough = currentPeriodEnd(office.subscriptionId());
    assertThat(paidThrough.atZone(seoul).toLocalDate()).isEqualTo(periodEnd);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID'"
                    + " AND billing_period_start >= ? AND billing_period_end = ?",
                Timestamp.from(restartedAt),
                Timestamp.from(paidThrough)))
        .isEqualTo(1);
    offsetClock.advanceTo(paidThrough.minusSeconds(60));
    billingJob.runAll(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(charged);
    offsetClock.advanceTo(paidThrough.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(charged + 1);
    assertThat(currentPeriodEnd(office.subscriptionId()).atZone(seoul).toLocalDate())
        .isEqualTo(nextPeriodEnd);
  }

  @Test
  void anOfficeThatAgreedToThe31stReturnsOnTheLastDayOfAShorterMonthAndKeepsIts31st()
      throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn("2028-01-31T09:00:00+09:00");
    StaffPrincipal principal = office.principal();
    Instant freeEnd = endedAfterTheFirstNormalPriceFailed(office);
    assertThat(freeEnd.truncatedTo(ChronoUnit.MINUTES))
        .isEqualTo(Instant.parse("2028-05-31T09:00:00+09:00"));
    int charged = paymentGateway.charges().size();

    offsetClock.advanceTo(Instant.parse("2028-07-01T09:00:00+09:00"));
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).hasSize(charged);

    Instant restartedAt = Instant.parse("2028-06-30T10:00:00+09:00");
    offsetClock.advanceTo(restartedAt);
    var shown = subscriptionCurrent.current(principal);
    assertThat(shown.canRetryPayment()).isTrue();
    directPayment.retryPayment(principal);

    assertThat(paymentGateway.charges()).hasSize(charged + 1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    assertThat(shown.retryPeriod().endsAt().toInstant().atZone(seoul).toLocalDate())
        .isEqualTo("2028-07-31");
    assertRestartedOnceAndRenewedOn(office, restartedAt, "2028-07-31", "2028-08-31");
  }

  @ParameterizedTest
  @CsvSource({
    "2027-09-30,2028-02-28,2028-02-29,2028-03-30,2028-04-30",
    "2028-09-29,2029-02-27,2029-02-28,2029-03-29,2029-04-29"
  })
  void anUnpaidOfficeWithoutAnInvoiceRestartsOnTheLastDayOfFebruaryAndKeepsItsAgreedDay(
      String firstPaidAt, String dayBefore, String lastDay, String periodEnd, String nextPeriodEnd)
      throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn(firstPaidAt + "T09:00:00+09:00");
    StaffPrincipal principal = office.principal();
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    transactionTemplate.executeWithoutResult(
        tx -> {
          Subscription subscription =
              subscriptionRepository.findById(office.subscriptionId()).orElseThrow();
          subscription.startPastDue(freeEnd);
          subscriptionRepository.save(subscription);
        });

    offsetClock.advanceTo(Instant.parse(dayBefore + "T00:10:00+09:00"));
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).hasSize(1);

    Instant restartedAt = Instant.parse(lastDay + "T00:10:00+09:00");
    offsetClock.advanceTo(restartedAt);
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    directPayment.retryPayment(principal);

    assertThat(paymentGateway.charges()).hasSize(2);
    assertRestartedOnceAndRenewedOn(office, restartedAt, periodEnd, nextPeriodEnd);
  }

  @Test
  void anEndedOfficeThatReturnsOnTheNextAgreedDayPaysForAWholeNewPeriod() throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn("2027-08-31T09:00:00+09:00");
    StaffPrincipal principal = office.principal();
    endedAfterTheFirstNormalPriceFailed(office);
    offsetClock.advanceTo(Instant.parse("2028-01-31T09:10:00+09:00"));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_FAILED);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    int charged = paymentGateway.charges().size();

    Instant restartedAt = Instant.parse("2028-02-29T08:00:00+09:00");
    offsetClock.advanceTo(restartedAt);

    var shown = subscriptionCurrent.current(principal);
    assertThat(shown.canRetryPayment()).isTrue();
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    assertThat(shown.retryPeriod().endsAt().toInstant().atZone(seoul).toLocalDate())
        .isEqualTo("2028-03-31");
    directPayment.retryPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(charged + 1);
    assertRestartedOnceAndRenewedOn(office, restartedAt, "2028-03-31", "2028-04-30");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anExpiredRestartInvoiceIsReplacedOnTheNextAgreedDayUnlessItsOrderIsUnknown(boolean unknown)
      throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn("2028-09-28T09:00:00+09:00");
    StaffPrincipal principal = office.principal();
    endedAfterTheFirstNormalPriceFailed(office);
    offsetClock.advanceTo(Instant.parse("2029-02-28T08:00:00+09:00"));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_FAILED);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    long expired = count("SELECT max(id) FROM billing_invoice");
    int charged = paymentGateway.charges().size();
    Instant restartedAt = Instant.parse("2029-03-28T10:00:00+09:00");
    offsetClock.advanceTo(restartedAt);
    if (unknown) {
      jdbcTemplate.update(
          "UPDATE billing_charge_attempt SET failure_reason = 'UNKNOWN_ERROR'"
              + " WHERE invoice_id = ?",
          expired);

      assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
      assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_VERIFYING);
      assertBusiness(
          () ->
              directPayment.confirmedRetry(
                  principal,
                  new ConfirmedRetryRequest(expired, 39_000, LocalDate.parse("2029-03-28"))),
          ErrorCode.PAYMENT_VERIFYING);

      assertThat(count("SELECT max(id) FROM billing_invoice")).isEqualTo(expired);
      assertThat(paymentGateway.charges()).hasSize(charged);
      return;
    }

    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isTrue();
    directPayment.retryPayment(principal);

    assertThat(paymentGateway.charges()).hasSize(charged + 1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE id = ? AND status = 'CANCELLED'",
                expired))
        .isEqualTo(1);
    assertRestartedOnceAndRenewedOn(office, restartedAt, "2029-04-28", "2029-05-28");
  }

  @Test
  void aRestartThatReachesTheNextDayRightBeforeTheRequestIsNotSent() throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn("2028-01-31T09:00:00+09:00");
    StaffPrincipal principal = office.principal();
    endedAfterTheFirstNormalPriceFailed(office);
    int charged = paymentGateway.charges().size();
    Instant midnight = Instant.parse("2028-07-01T00:00:00+09:00");
    offsetClock.advanceTo(midnight.minusSeconds(5));
    doAnswer(
            call -> {
              offsetClock.advanceTo(midnight.plusMillis(1));
              return call.callRealMethod();
            })
        .doCallRealMethod()
        .when(paymentGateway)
        .charge(any(), any());

    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);

    assertThat(paymentGateway.charges()).hasSize(charged);
    assertThat(lastAttempt(office)).isEqualTo("FAILED " + FailureCategories.NOT_SENT);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(paymentGateway.charges()).hasSize(charged);
  }

  @Test
  void anUnpaidInvoiceFromAnotherDayIsIssuedAgainOnlyOnANewConsentAndAfterItsOrderIsKnown()
      throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn("2027-08-31T09:00:00+09:00");
    StaffPrincipal principal = office.principal();
    offsetClock.advanceTo(currentPeriodEnd(office.subscriptionId()).plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    Instant unpaidFrom = currentPeriodEnd(office.subscriptionId());
    Map<String, Object> card = removeCard(office);
    offsetClock.advanceTo(unpaidFrom.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    Instant declinedAt = unpaidFrom.plus(2, ChronoUnit.DAYS);
    offsetClock.advanceTo(declinedAt);
    restoreCard(office, card, declinedAt);
    long agreed = latestPurchaseConsent(office);
    long invoice =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO billing_invoice
                (office_id, invoice_kind, subscription_id, billing_period_start, billing_period_end,
                 amount, member_count_snapshot, unit_price_snapshot, vat_included_amount,
                 price_version, consent_version, consent_amount_limit, consented_at,
                 purchase_consent_id, status, due_at, supply_amount, vat_amount,
                 vat_rate_bp_snapshot, supplier_info_version)
            SELECT office_id, invoice_kind, subscription_id, ?, ?, amount, member_count_snapshot,
                   unit_price_snapshot, vat_included_amount, price_version, consent_version,
                   consent_amount_limit, consented_at, purchase_consent_id, 'FAILED', ?,
                   supply_amount, vat_amount, vat_rate_bp_snapshot, supplier_info_version
              FROM billing_invoice
             WHERE purchase_consent_id = ? AND status = 'PAID'
            RETURNING id
            """,
            Long.class,
            Timestamp.from(declinedAt),
            Timestamp.from(BillingPeriods.boundary(declinedAt, 1)),
            Timestamp.from(declinedAt),
            agreed);
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, idempotency_key, pg_order_id, attempted_at, result,"
            + " resolved_at, failure_reason) VALUES ('TEST', 'sairo-stub',"
            + " 'sairo-stub-credential', ?, 1, ?, ?, ?, 'FAILED', ?, 'UNKNOWN_ERROR')",
        invoice,
        "idem-" + invoice,
        "ORDER-" + invoice,
        Timestamp.from(declinedAt),
        Timestamp.from(declinedAt));
    int charged = paymentGateway.charges().size();
    offsetClock.advanceTo(declinedAt.plus(1, ChronoUnit.HOURS));

    assertThat(promotions.status(principal, null).reconsentRequired()).isFalse();
    assertThatThrownBy(() -> directPayment.retryPayment(principal))
        .isInstanceOf(BusinessException.class);
    assertThat(paymentGateway.charges()).hasSize(charged);

    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET failure_reason = 'REJECT_CARD_PAYMENT'"
            + " WHERE invoice_id = ?",
        invoice);
    var before = subscriptionCurrent.current(principal);
    assertThat(before.canRetryPayment()).isFalse();
    assertThat(before.readiness().hasValidConsent()).isFalse();
    assertThat(before.readiness().retryBlockedReason())
        .isEqualTo(InvoiceIssuer.RetryBlockedReason.NEW_CONSENT_REQUIRED);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.CONSENT_TERMS_MISMATCH);
    PromotionStatus asked = promotions.status(principal, null);
    assertThat(asked.reconsentRequired()).isTrue();
    promotions.consent(principal, consentRequest(asked), "lpp-replaces-the-invoice");
    long renewed = latestPurchaseConsent(office);
    assertThat(renewed).isGreaterThan(agreed);
    billingJob.runRetries(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(charged);

    var shown = subscriptionCurrent.current(principal);
    assertThat(shown.canRetryPayment()).isTrue();
    assertThat(shown.latestInvoice().invoiceId()).isEqualTo(invoice);
    directPayment.confirmedRetry(
        principal,
        new ConfirmedRetryRequest(
            invoice, shown.retryPeriod().amount(), shown.retryPeriod().startsAt().toLocalDate()));

    assertThat(paymentGateway.charges()).hasSize(charged + 1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE id = ? AND status = 'CANCELLED'"
                    + " AND purchase_consent_id = ? AND billing_period_start = ?",
                invoice,
                agreed,
                Timestamp.from(declinedAt)))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE id > ? AND status = 'PAID'"
                    + " AND purchase_consent_id = ?",
                invoice,
                renewed))
        .isEqualTo(1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @CsvSource({
    "2027-08-31T09:00:00+09:00,31",
    "2027-08-30T09:00:00+09:00,30",
    "2027-08-29T09:00:00+09:00,29",
    "2027-08-28T09:00:00+09:00,28"
  })
  void theLastDayStandsInForTheAgreedDayOnlyInAMonthWithoutIt(String firstPaidAt, int agreedDay)
      throws Exception {
    Owner office = agreedToTheNormalPriceAfterPayingOn(firstPaidAt);
    long consentId = latestPurchaseConsent(office);
    assertThat(billingQueries.agreedBillingDay(consentId)).contains(agreedDay);
    for (String month : List.of("2028-02", "2028-06", "2028-07", "2029-02")) {
      java.time.YearMonth yearMonth = java.time.YearMonth.parse(month);
      for (int day = 1; day <= yearMonth.lengthOfMonth(); day++) {
        Instant anchor =
            yearMonth.atDay(day).atTime(0, 30).atZone(ZoneId.of("Asia/Seoul")).toInstant();
        assertThat(billingQueries.consentNamesAnotherBillingDay(consentId, anchor))
            .as(month + "-" + day)
            .isEqualTo(day != Math.min(agreedDay, yearMonth.lengthOfMonth()));
      }
    }
  }

  @Test
  void aCardRegisteredBetweenTheConsentCheckAndTheInvoiceIsNotCharged() throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(5));
    CompletableFuture<Void> issuing =
        transactionTemplate.execute(
            tx -> {
              advisoryLock.lockForTransaction("billing:customer:" + office.officeId());
              CompletableFuture<Void> started =
                  CompletableFuture.runAsync(() -> tryIssuingTheNormalPrice(office, freeEnd));
              awaitDoneOrWaiting(started);
              offsetClock.advanceTo(freeEnd.plusSeconds(15));
              replaceCard(office);
              return started;
            });
    issuing.join();

    offsetClock.advanceTo(freeEnd.plusSeconds(20));
    billingJob.runRenewals(offsetClock.instant());

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
  }

  private void awaitDoneOrWaiting(CompletableFuture<Void> running) {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!running.isDone()
        && count("SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted")
            == 0) {
      assertThat(System.nanoTime()).isLessThan(deadline);
    }
  }

  @Test
  void termsThatTakeEffectAfterTheFinalCheckStopTheSend() throws Exception {
    Owner office = paidOffice();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    Instant effectiveAt = freeEnd.plusSeconds(45);
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", effectiveAt, true);
    AtomicBoolean passed = new AtomicBoolean();
    doAnswer(
            call -> {
              if (count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'PROCESSING'")
                      == 1
                  && passed.compareAndSet(false, true)) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        offsetClock.advanceTo(effectiveAt.plusMillis(1));
                      }
                    });
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockForTransaction("billing:customer:" + office.officeId());

    billingJob.runRenewals(offsetClock.instant());

    assertThat(passed).isTrue();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(lastAttempt(office)).isEqualTo("FAILED NOT_SENT_BY_FINAL_CHECK");
    assertThat(invoiceStatusFrom(office, freeEnd)).isEqualTo("UNBILLED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    assertThat(heldOrders()).isZero();
  }

  @Test
  void aRefusalThatIsResolvedBeforeTheJobLooksAgainIsChargedOnTheNextRun() throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    Instant periodEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(periodEnd.plusSeconds(30));
    AtomicBoolean withdrawn = new AtomicBoolean();
    AtomicBoolean agreedAgain = new AtomicBoolean();
    doAnswer(
            call -> {
              if (count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'PROCESSING'")
                      == 1
                  && withdrawn.compareAndSet(false, true)) {
                CompletableFuture.runAsync(() -> withdrawPurchaseConsent(office)).join();
              }
              if (count(
                          "SELECT count(*) FROM billing_charge_attempt"
                              + " WHERE failure_reason = 'NOT_SENT_BY_FINAL_CHECK'")
                      == 1
                  && agreedAgain.compareAndSet(false, true)) {
                CompletableFuture.runAsync(
                        () ->
                            promotions.consent(
                                principal,
                                consentRequest(promotions.status(principal, null)),
                                "lpp-agreed-again"))
                    .join();
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockForTransaction("billing:subscription:" + office.subscriptionId());

    billingJob.runRenewals(offsetClock.instant());

    assertThat(withdrawn).isTrue();
    assertThat(agreedAgain).isTrue();
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(invoiceStatusFrom(office, periodEnd)).isEqualTo("UNBILLED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM system_job_run WHERE job_name = 'billing-renewal'"
                    + " ORDER BY id DESC LIMIT 1",
                String.class))
        .isEqualTo("FAILED");

    billingJob.runRenewals(offsetClock.instant());

    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(invoiceStatusFrom(office, periodEnd)).isEqualTo("PAID");
    assertThat(currentPeriodEnd(office.subscriptionId())).isAfter(periodEnd);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theOfferReadAfterATermsRevisionIsAcceptedAsItWasShown(boolean reconsentRequired)
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Instant effectiveAt = databaseNow().minusSeconds(20);
    new BillingFixtures(jdbcTemplate).purchaseTermsRevision("1.2", effectiveAt, reconsentRequired);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT p.plan_code, 2, p.member_limit, p.displayed_monthly_amount_won, true, 1000,
               t.terms_code, t.terms_version, t.content_hash, t.effective_at, 'QA-PRICE-NEXT'
          FROM billing_flat_rate_price_version p
          CROSS JOIN terms_catalog t
         WHERE p.revision = 1 AND t.terms_code = 'SUBSCRIPTION_PURCHASE'
           AND t.terms_version = '1.2'
        """);
    Owner office = office();

    Offer offer = offerFor(office, PlanCode.PRO);
    assertThat(offer.termsVersion()).isEqualTo("1.2");
    PromotionStatus contracted =
        promotions.contract(office.principal(), contractRequest(offer), null);

    assertThat(contracted.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(contracted.consent().termsVersion()).isEqualTo("1.2");
    PromotionStatus agreed =
        promotions.consent(office.principal(), consentRequest(contracted), null);
    assertThat(agreed.state()).isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    firstPayment(office.principal());
    assertThat(paymentGateway.charges()).singleElement().returns(29_500L, c -> c.amount());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theFirstPaymentConsentReadAfterATermsRevisionIsAcceptedAsItWasShown(
      boolean reconsentRequired) throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    txContract(
        v2,
        principal,
        contractRequest(v2.status(principal, PlanCode.PRO).offer(), true),
        "lpp-first-contract");
    txConsent(v2, principal, consentRequest(v2.status(principal, null), true), "lpp-first-given");
    long given = latestPurchaseConsent(office);
    offsetClock.advanceTo(databaseNow().plus(1, ChronoUnit.DAYS));
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("1.2", offsetClock.instant().minusSeconds(20), reconsentRequired);

    PromotionStatus shown = v2.status(principal, null);
    PromotionStatus answered =
        txConsent(v2, principal, consentRequest(shown, true), "lpp-first-as-shown");

    if (reconsentRequired) {
      assertThat(shown.state()).isEqualTo(State.READY_FOR_CONSENT);
      assertThat(shown.consent().termsVersion()).isEqualTo("1.2");
      assertThat(latestPurchaseConsent(office)).isGreaterThan(given);
    } else {
      assertThat(shown.state()).isEqualTo(State.READY_FOR_FIRST_PAYMENT);
      assertShowsTheStoredConsent(shown, given);
      assertThat(latestPurchaseConsent(office)).isEqualTo(given);
    }
    assertThat(answered.state()).isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertShowsTheStoredConsent(answered, latestPurchaseConsent(office));
    firstPayment(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(29_500L, c -> c.amount());
  }

  @Test
  void aReplacedCardAsksForANewFirstPaymentConsentWithThePublishedTerms() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    long given = latestPurchaseConsent(office);
    offsetClock.advanceTo(databaseNow().plusSeconds(60));
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("1.2", offsetClock.instant().minusSeconds(20), false);
    replaceCard(office);
    offsetClock.advanceTo(databaseNow().plusSeconds(90));

    PromotionStatus shown = promotions.status(principal, null);
    assertThat(shown.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(shown.consent().termsVersion()).isEqualTo("1.2");
    promotions.consent(principal, consentRequest(shown), "lpp-first-other-card");

    assertThat(latestPurchaseConsent(office)).isGreaterThan(given);
    firstPayment(principal);
    assertThat(paymentGateway.charges().getLast().billingKey())
        .isEqualTo("synthetic-replacement-key");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theConversionConsentReadAfterATermsRevisionIsAcceptedAsItWasShown(boolean reconsentRequired)
      throws Exception {
    Owner office = paidOffice();
    StaffPrincipal principal = office.principal();
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("1.2", freeEnd.minus(8, ChronoUnit.DAYS), reconsentRequired);
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));

    PromotionStatus shown = promotions.status(principal, null);
    assertThat(shown.reconsentRequired()).isTrue();
    assertThat(shown.consent().termsVersion()).isEqualTo("1.2");
    PromotionStatus agreed =
        promotions.consent(principal, consentRequest(shown), "lpp-conversion-as-shown");
    long conversionConsent = latestPurchaseConsent(office);
    assertShowsTheStoredConsent(agreed, conversionConsent);
    promotions.consent(principal, consentRequest(agreed), "lpp-conversion-again");
    assertThat(latestPurchaseConsent(office)).isEqualTo(conversionConsent);

    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  private ConsentRequest reconsentToThePublishedTerms(
      Owner office, PromotionStatus status, String termsVersion) {
    Object target = AopTestUtils.getUltimateTargetObject(promotions);
    Optional<?> contract =
        ReflectionTestUtils.invokeMethod(target, "storedContract", office.officeId());
    String statement =
        ReflectionTestUtils.invokeMethod(
            target, "consentStatement", contract.orElseThrow(), termsVersion, true);
    return new ConsentRequest(
        status.contract().contractId(),
        termsVersion,
        status.contract().monthlyAmountWon(),
        status.contract().firstPaymentAmountWon(),
        ReflectionTestUtils.invokeMethod(FlatRateContractService.class, "sha256", statement),
        true,
        null,
        status.consent().cardRegisteredAt());
  }

  @Test
  void payingWithoutAnInvoiceOnAnotherDayAsksForANewConsentAndIsNotOfferedOnTheScreen()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    offsetClock.advanceTo(upcoming("12-31T09:00:00+09:00"));
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    txConsent(v2, principal, consentRequest(v2.status(principal, null), true), "lpp-new-cycle");
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    Instant unpaidFrom = currentPeriodEnd(office.subscriptionId());
    Map<String, Object> card = removeCard(office);
    offsetClock.advanceTo(unpaidFrom.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    offsetClock.advanceTo(unpaidFrom.plus(5, ChronoUnit.DAYS));
    restoreCard(office, card, offsetClock.instant());

    var before = subscriptionCurrent.current(principal);
    assertThat(before.canRetryPayment()).isFalse();
    assertThat(before.retryPeriod()).isNull();
    assertThat(before.readiness().hasValidConsent()).isFalse();
    assertThat(before.readiness().retryBlockedReason())
        .isEqualTo(InvoiceIssuer.RetryBlockedReason.NEW_CONSENT_REQUIRED);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    PromotionStatus asked = promotions.status(principal, null);
    assertThat(asked.reconsentRequired()).isTrue();
    long agreed = latestPurchaseConsent(office);
    promotions.consent(principal, consentRequest(asked), "lpp-new-cycle-agreed");
    assertThat(latestPurchaseConsent(office)).isGreaterThan(agreed);

    var shown = subscriptionCurrent.current(principal);
    assertThat(shown.canRetryPayment()).isFalse();
    assertThat(shown.retryPeriod()).isNull();
    assertThat(shown.readiness().retryBlockedReason()).isNull();
    Instant paidAt = offsetClock.instant();
    directPayment.retryPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(3);
    Instant paidThrough = currentPeriodEnd(office.subscriptionId());
    ZoneId seoul = ZoneId.of("Asia/Seoul");
    assertThat(paidThrough.atZone(seoul).toLocalDate())
        .isEqualTo(BillingPeriods.boundary(paidAt, 1).atZone(seoul).toLocalDate());
    offsetClock.advanceTo(paidThrough.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(4);
    assertThat(currentPeriodEnd(office.subscriptionId()))
        .isEqualTo(BillingPeriods.boundary(paidThrough, 1));
  }

  @Test
  void anUnpaidFirstNormalPriceWithoutAnInvoiceIsRefusedWithAReasonOnAnotherDay() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    offsetClock.advanceTo(upcoming("01-15T09:00:00+09:00"));
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    txConsent(v2, principal, consentRequest(v2.status(principal, null), true), "lpp-other-day");
    Map<String, Object> card = removeCard(office);
    transactionTemplate.executeWithoutResult(
        tx -> {
          Subscription subscription =
              subscriptionRepository.findById(office.subscriptionId()).orElseThrow();
          subscription.startPastDue(freeEnd);
          subscriptionRepository.save(subscription);
        });
    restoreCard(office, card, ((Timestamp) card.get("billing_key_registered_at")).toInstant());

    offsetClock.advanceTo(freeEnd.plusSeconds(60));
    var sameDay = subscriptionCurrent.current(principal);
    assertThat(sameDay.canRetryPayment()).isFalse();
    assertThat(sameDay.readiness().retryBlockedReason()).isNull();

    offsetClock.advanceTo(freeEnd.plus(1, ChronoUnit.DAYS));
    var nextDay = subscriptionCurrent.current(principal);
    assertThat(nextDay.canRetryPayment()).isFalse();
    assertThat(nextDay.retryPeriod()).isNull();
    assertThat(nextDay.readiness().retryBlockedReason())
        .isEqualTo(InvoiceIssuer.RetryBlockedReason.BILLING_DAY_CHANGED);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).hasSize(1);

    withdrawPurchaseConsent(office);
    assertThat(subscriptionCurrent.current(principal).readiness().retryBlockedReason())
        .isEqualTo(InvoiceIssuer.RetryBlockedReason.CONSENT_NOT_RENEWABLE);
  }

  private Map<String, Object> removeCard(Owner office) {
    Map<String, Object> card =
        jdbcTemplate.queryForMap(
            "SELECT billing_key_encrypted, billing_key_pg_environment,"
                + " billing_key_pg_credential_ref, billing_key_pg_merchant_id,"
                + " billing_key_registered_at"
                + " FROM billing_customer WHERE office_id = ?",
            office.officeId());
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = NULL,"
            + " billing_key_pg_environment = 'UNKNOWN', billing_key_pg_credential_ref = NULL,"
            + " billing_key_pg_merchant_id = NULL WHERE office_id = ?",
        office.officeId());
    return card;
  }

  private void restoreCard(Owner office, Map<String, Object> card, Instant registeredAt) {
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = ?, billing_key_pg_environment = ?,"
            + " billing_key_pg_credential_ref = ?, billing_key_pg_merchant_id = ?,"
            + " billing_key_registered_at = ? WHERE office_id = ?",
        card.get("billing_key_encrypted"),
        card.get("billing_key_pg_environment"),
        card.get("billing_key_pg_credential_ref"),
        card.get("billing_key_pg_merchant_id"),
        Timestamp.from(registeredAt),
        office.officeId());
  }

  private AtomicBoolean beforeTheFinalCheck(Owner office, Runnable action) {
    AtomicBoolean acted = new AtomicBoolean();
    doAnswer(
            call -> {
              if (count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'PROCESSING'")
                      == 1
                  && acted.compareAndSet(false, true)) {
                CompletableFuture.runAsync(action).join();
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockForTransaction("billing:subscription:" + office.subscriptionId());
    return acted;
  }

  private Instant pastDueAfterTheFirstNormalPrice(Owner office) {
    Instant freeEnd = consentToTheNormalPrice(office);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(offsetClock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PAST_DUE_GRACE");
    return freeEnd;
  }

  private void cancelNow(Owner office) {
    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    cancellationService.cancel(office.principal(), session);
  }

  private void issueTheNormalPrice(Owner office, Instant freeEnd) {
    Optional<BillingInvoice> issued = tryIssuingTheNormalPrice(office, freeEnd);
    assertThat(issued).isPresent();
  }

  private Optional<BillingInvoice> tryIssuingTheNormalPrice(Owner office, Instant freeEnd) {
    return transactionTemplate.execute(
        tx ->
            invoiceIssuer.issue(
                subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                freeEnd,
                BillingPeriods.boundary(freeEnd, 1),
                freeEnd));
  }

  private void replaceCard(Owner office) {
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = ?, billing_key_encrypted = ?"
            + " WHERE office_id = ?",
        Timestamp.from(offsetClock.instant()),
        billingKeyCipher.encrypt("synthetic-replacement-key"),
        office.officeId());
  }

  private String lastAttempt(Owner office) {
    return jdbcTemplate.queryForObject(
        "SELECT concat_ws(' ', a.result, a.failure_reason) FROM billing_charge_attempt a"
            + " JOIN billing_invoice i ON i.id = a.invoice_id WHERE i.subscription_id = ?"
            + " ORDER BY a.id DESC LIMIT 1",
        String.class,
        office.subscriptionId());
  }

  private String invoiceStatusFrom(Owner office, Instant periodStart) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE subscription_id = ? AND billing_period_start = ?",
        String.class,
        office.subscriptionId(),
        Timestamp.from(periodStart));
  }

  private long heldOrders() {
    return count(
            "SELECT count(*) FROM billing_charge_attempt"
                + " WHERE result IN ('PROCESSING', 'VERIFYING')")
        + count("SELECT count(*) FROM billing_reconciliation_entry");
  }

  private Instant consentToTheNormalPrice(Owner office) {
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = promotions.status(office.principal(), null);
    promotions.consent(office.principal(), consentRequest(renewal), "lpp-to-normal-price");
    return freeEnd;
  }

  private long latestPurchaseConsent(Owner office) {
    return count(
        "SELECT max(id) FROM subscription_purchase_consent WHERE subscription_id = ?",
        office.subscriptionId());
  }

  private void withdrawPurchaseConsent(Owner office) {
    transactionTemplate.executeWithoutResult(
        tx ->
            consentWithdrawals.record(
                subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                offsetClock.instant()));
  }

  @Test
  void cancellationAtTheFirstNormalRenewalWithdrawsConsentAndRemovesTheRetry() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PERSONAL);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = promotions.status(principal, null);
    promotions.consent(principal, consentRequest(renewal), "lpp-renew-then-cancel");

    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    cancellationService.cancel(principal, session);
    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());

    var ended = subscriptionCurrent.current(principal);
    assertThat(ended.status()).isEqualTo("ENDED");
    assertThat(ended.readiness().hasValidConsent()).isFalse();
    assertThat(ended.canRetryPayment()).isFalse();
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void anAuthorizedNormalInvoiceCanBeRetriedWithAReplacementCard() throws Exception {
    retryAfterCardReplacement(false);
  }

  @Test
  void confirmedRetryMatchesTheIssuedInvoiceAndRejectsReplay() throws Exception {
    retryAfterCardReplacement(true);
  }

  private void retryAfterCardReplacement(boolean throughApi) throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    contractAndConsent(office, PlanCode.PERSONAL);
    firstPayment(principal);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(freeEnd.minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = promotions.status(principal, null);
    promotions.consent(principal, consentRequest(renewal), "lpp-renew-then-replace-card");

    offsetClock.advanceTo(freeEnd.plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(offsetClock.instant());
    Long invoiceId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE subscription_id = ? AND status = 'FAILED'",
            Long.class,
            office.subscriptionId());
    assertThat(invoiceId).isNotNull();
    assertThat(paymentGateway.charges()).hasSize(2);

    offsetClock.advanceTo(freeEnd.plusSeconds(60));
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = ?, billing_key_encrypted = ?"
            + " WHERE office_id = ?",
        Timestamp.from(offsetClock.instant()),
        billingKeyCipher.encrypt("synthetic-replacement-key"),
        principal.officeId());
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'DEPUTY' WHERE id = ?", principal.membershipId());
    assertBusiness(() -> chargeService.charge(invoiceId), ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(paymentGateway.charges()).hasSize(2);
    jdbcTemplate.update(
        "UPDATE office_membership SET role = 'OWNER' WHERE id = ?", principal.membershipId());

    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    if (throughApi) {
      Cookie activeSession =
          sessions.cookie(
              sessions.createMemberSession(principal, offsetClock.instant(), Instant.now()));
      var current = subscriptionCurrent.current(principal);
      assertThat(current.canRetryPayment()).isTrue();
      assertThat(current.latestInvoice().invoiceId()).isEqualTo(invoiceId);
      assertThat(current.latestInvoice().status()).isEqualTo("FAILED");
      assertThat(current.outstandingAmount()).isEqualTo(39000);
      String endpoint = "/api/subscriptions/retry-payment/confirmed";
      String body = "{\"invoiceId\":%d,\"amount\":%d}";
      post(endpoint, body.formatted(invoiceId, 39001), activeSession)
          .andExpect(status().isConflict());
      assertThat(paymentGateway.charges()).hasSize(2);
      post(endpoint, body.formatted(invoiceId, 39000), activeSession).andExpect(status().isOk());
      assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
      post(endpoint, body.formatted(invoiceId, 39000), activeSession)
          .andExpect(status().isConflict());
    } else {
      chargeService.charge(invoiceId);
    }

    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39000);
    assertThat(paymentGateway.charges().getLast().billingKey())
        .isEqualTo("synthetic-replacement-key");
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE id = ? AND status = 'PAID'", invoiceId))
        .isEqualTo(1);
  }

  @Test
  void anUnapprovedSpecialTargetPaysTheDiscountedFirstMonthOnceTheExclusionIsLifted()
      throws Exception {
    long policy =
        seedPolicy(
            databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    insertTarget(
        office.owner(),
        operator("Target proposer", OperatorRole.OPS).id(),
        office.owner().office().getRealEstateLicenseNumber());
    assertThat(promotions.status(principal, PlanCode.PRO).unavailableReason())
        .isEqualTo("SPECIAL_TARGET");

    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment,
               eligible_plan_codes, capacity, first_payment_deadline_at, exclude_special_targets,
               public_visible, public_title, public_description, evidence_reference, proposed_at,
               approved_at)
          SELECT program_code, 'REVISE', now(), application_starts_at, application_ends_at,
                 first_payment_discount_percent, free_months_after_first_payment,
                 eligible_plan_codes, capacity, first_payment_deadline_at, false, public_visible,
                 public_title, public_description, evidence_reference, now(), now()
            FROM billing_launch_paid_promotion_policy_revision
           WHERE id = ?
          """,
          policy);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_paid_promotion_policy_revision"
              + " ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    }

    assertThat(promotions.status(principal, PlanCode.PRO).state()).isEqualTo(State.ELIGIBLE);
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(paymentGateway.charges().getFirst().amount()).isEqualTo(29500L);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                office.subscriptionId()))
        .isEqualTo(1);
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
    assertBusiness(() -> firstPayment(principal), ErrorCode.PAYMENT_FAILED);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                office.subscriptionId()))
        .isEqualTo(1);
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.READY_FOR_FIRST_PAYMENT);

    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(principal);
    assertThat(promotions.status(principal, null).state()).isEqualTo(State.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
    assertBusiness(() -> firstPayment(principal), ErrorCode.PAYMENT_VERIFYING);

    String orderId = paymentGateway.charges().getLast().orderId();
    long invoiceId =
        jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class).longValue();
    paymentGateway.resolve(orderId, PaymentStatus.SUCCEEDED);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    assertThat(chargeService.reconcile(invoiceId)).isPresent();
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges()).allMatch(charge -> charge.amount() == 29500L);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE first_invoice_id"
                    + " = ?",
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
  void anEarlyApprovalResolvedAfterOneDayStillStopsRenewal() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(office.principal());
    long invoice = jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
    Instant approved = offsetClock.instant().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
    offsetClock.advanceTo(approved.plus(25, ChronoUnit.HOURS));
    paymentGateway.resolve(
        paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile(invoice)).isPresent();
    assertThat(billingQueries.renewalStoppedByLateFirstPayment(office.subscriptionId())).isTrue();
    Instant end = LaunchPaidPromotionSchedule.schedule(approved, 3).freePeriodEndsAt();
    assertThat(currentPeriodEnd(office.subscriptionId())).isEqualTo(end);
    offsetClock.advanceTo(end.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isOne();
  }

  @Test
  void aCancellationAfterGatewayApprovalButBeforeResolutionRemainsInReconciliation()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(office.principal());
    long invoice = jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
    Instant approved = offsetClock.instant().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS);
    offsetClock.advanceTo(approved.plusSeconds(60));
    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    cancellationService.cancel(office.principal(), session);
    offsetClock.advanceTo(approved.plus(1, ChronoUnit.HOURS));
    paymentGateway.resolve(
        paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile(invoice)).isPresent();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
    assertThat(new ApprovalsAfterCancellation(jdbcClient).unsettled(offsetClock.instant()))
        .singleElement()
        .satisfies(
            approval -> {
              assertThat(approval.invoiceId()).isEqualTo(invoice);
              assertThat(approval.confirmedAt()).isAfter(approved);
              assertThat(approval.refundStatus()).isEqualTo("RECEIVED");
            });
    assertThat(paymentGateway.cancels()).isEmpty();
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void delayedApprovalUsesTheGatewayClockWithoutChangingTheIssuedInvoice() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(office.principal());
    var order = paymentGateway.charges().getLast();
    long invoice = jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
    Instant issued =
        jdbcTemplate
            .queryForObject("SELECT billing_period_start FROM billing_invoice", Timestamp.class)
            .toInstant();
    Instant approved = issued.plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    offsetClock.advanceTo(approved.plus(4, ChronoUnit.HOURS));
    paymentGateway.resolve(order.orderId(), PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile(invoice)).isPresent();
    assertThat(chargeService.reconcile(invoice)).isEmpty();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                """
                SELECT count(*) FROM billing_invoice i JOIN billing_launch_paid_promotion_benefit b
                  ON b.first_invoice_id=i.id AND b.office_id=i.office_id
                  JOIN subscription s ON s.id=b.subscription_id
                 WHERE i.id=? AND i.billing_period_start=? AND i.paid_at=?
                   AND b.paid_period_starts_at=i.paid_at AND s.current_period_start=i.paid_at
                   AND s.cycle_anchor_at=i.paid_at AND s.current_period_end=b.free_period_ends_at
                """,
                invoice,
                Timestamp.from(issued),
                Timestamp.from(approved)))
        .isOne();
    assertThat(currentPeriodEnd(office.subscriptionId()))
        .isEqualTo(LaunchPaidPromotionSchedule.schedule(approved, 3).freePeriodEndsAt());
  }

  @Test
  void theBenefitIsOncePerRegistrationIdentityAndTheRecordsAreImmutable() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner first = office();
    contractAndConsent(first, PlanCode.PERSONAL);
    firstPayment(first.principal());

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
                    true,
                    null),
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

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {1, 3})
  void confirmationBlockedByPolicyWriterMustRespectTheExclusiveDeadline(int freeMonths)
      throws Exception {
    Instant start = databaseNow().minus(1, ChronoUnit.DAYS);
    Instant end = start.plus(2, ChronoUnit.DAYS);
    seedPolicy(start, end, null, null, freeMonths);
    publishPrices();
    var service = serviceWithStatementVersion("V2");
    var principal = office().principal();
    var request = contractRequest(service.status(principal, PlanCode.PRO).offer(), true);
    try (ExecutorService worker = Executors.newSingleThreadExecutor()) {
      Future<?> confirmation =
          transactionTemplate.execute(
              tx -> {
                advisoryLock.lockForTransaction(
                    "billing:launch-paid-promotion:" + policies.program());
                var pending =
                    worker.submit(
                        () ->
                            assertBusiness(
                                () -> txContract(service, principal, request, "window-crossing"),
                                ErrorCode.INVALID_TRANSITION));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Boolean.TRUE.equals(
                    jdbcTemplate.queryForObject(
                        "SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT"
                            + " granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))",
                        Boolean.class))) {
                  if (pending.isDone() || System.nanoTime() >= until) {
                    throw new AssertionError("confirmation did not queue behind the program lock");
                  }
                  java.util.concurrent.locks.LockSupport.parkNanos(
                      TimeUnit.MILLISECONDS.toNanos(20));
                }
                offsetClock.advanceTo(end);
                return pending;
              });
      confirmation.get(30, TimeUnit.SECONDS);
    }
    assertThat(count("SELECT count(*) FROM billing_flat_rate_quote")).isZero();
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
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
                    true,
                    null),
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
  void testOfficeListOpensTheFlowOnlyForListedOfficesWhileTheSwitchStaysOff() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner listed = office();
    Owner other = office();
    LaunchPaidPromotionService off = service(false, false, List.of(listed.principal().officeId()));

    PromotionStatus open =
        transactionTemplate.execute(tx -> off.status(listed.principal(), PlanCode.PRO));
    assertThat(open.enabled()).isTrue();
    assertThat(open.state()).isEqualTo(State.ELIGIBLE);
    assertThat(open.offer()).isNotNull();

    PromotionStatus closed =
        transactionTemplate.execute(tx -> off.status(other.principal(), PlanCode.PRO));
    assertThat(closed.enabled()).isFalse();
    assertThat(closed.state()).isEqualTo(State.NOT_AVAILABLE);
    assertThat(closed.unavailableReason()).isEqualTo("FEATURE_OFF");
    assertBusiness(
        () ->
            transactionTemplate.execute(
                tx ->
                    off.contract(
                        other.principal(), contractRequest(offerFor(other, PlanCode.PRO)), null)),
        ErrorCode.FEATURE_NOT_OPEN);

    PromotionStatus contracted =
        transactionTemplate.execute(
            tx ->
                off.contract(
                    listed.principal(), contractRequest(offerFor(listed, PlanCode.PRO)), null));
    assertThat(contracted.contract()).isNotNull();
    PromotionStatus ready = transactionTemplate.execute(tx -> off.status(listed.principal(), null));
    transactionTemplate.execute(tx -> off.consent(listed.principal(), consentRequest(ready), null));

    Subscription listedSubscription =
        subscriptionRepository.findById(listed.subscriptionId()).orElseThrow();
    BillingContextService closedContext =
        new BillingContextService(
            subscriptionRepository, billingQueries, offsetClock, false, false);
    assertBusiness(
        () -> closedContext.requirePaidRouteAvailable(listedSubscription),
        ErrorCode.FEATURE_NOT_OPEN);
    BillingContextService listedContext =
        new BillingContextService(
            subscriptionRepository,
            billingQueries,
            offsetClock,
            false,
            false,
            List.of(listed.principal().officeId()));
    org.assertj.core.api.Assertions.assertThatCode(
            () -> listedContext.requirePaidRouteAvailable(listedSubscription))
        .doesNotThrowAnyException();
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
        .andExpect(jsonPath("$.limitedIntroduction.active").value(false))
        .andExpect(jsonPath("$.launchPaidPromotion.firstPaymentDiscountPercent").value(50))
        .andExpect(jsonPath("$.launchPaidPromotion.freeMonthsAfterFirstPayment").value(3))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[0].planCode").value("PERSONAL"))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[0].firstPaymentAmountWon").value(19500))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[1].firstPaymentAmountWon").value(29500))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[2].firstPaymentAmountWon").value(39500))
        .andExpect(jsonPath("$.plans[0].amountBreakdown.vatAmount").value(3545))
        .andExpect(jsonPath("$.plans[1].amountBreakdown.vatAmount").value(5364))
        .andExpect(jsonPath("$.plans[2].amountBreakdown.vatAmount").value(7182))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[0].monthlyAmountWon").value(39000))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[0].amountBreakdown.supplyAmount").value(35455))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[0].firstPaymentBreakdown.vatAmount").value(1773))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[0].firstPaymentBreakdown.supplyAmount")
                .value(17727))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[1].amountBreakdown.vatAmount").value(5364))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[1].firstPaymentBreakdown.vatAmount").value(2682))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[1].firstPaymentBreakdown.supplyAmount")
                .value(26818))
        .andExpect(jsonPath("$.launchPaidPromotion.plans[2].amountBreakdown.vatAmount").value(7182))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[2].firstPaymentBreakdown.vatAmount").value(3591))
        .andExpect(
            jsonPath("$.launchPaidPromotion.plans[2].firstPaymentBreakdown.totalAmount")
                .value(39500));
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
  void scheduleOneMonthAfterThePreviousDeadlineWithoutAlteringExistingClaims() throws Exception {
    Instant start = databaseNow().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    Instant boundary = start.plus(3, ChronoUnit.DAYS);
    seedPolicy(start, boundary, null);
    publishPrices();
    Owner existing = office();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    StaffPrincipal principal = existing.principal();
    Offer offer = v2.status(principal, PlanCode.PRO).offer();
    PromotionStatus saved = txContract(v2, principal, contractRequest(offer, true), "old-contract");
    var proposer = operator("Policy proposer", OperatorRole.OPS, OperatorRole.BILLING);
    var approver = operator("Policy approver", OperatorRole.BILLING);
    Cookie p = sessionOf(proposer);
    Cookie a = sessionOf(approver);
    stepUp(p);
    stepUp(a);
    Instant end = boundary.plus(31, ChronoUnit.DAYS);
    String body =
        policyBody("SCHEDULE", boundary, boundary, end, "POLICY-NEW-1")
            .replace("\"freeMonthsAfterFirstPayment\":3", "\"freeMonthsAfterFirstPayment\":1");
    long id =
        json(post(OPS_POLICIES, body, p).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    assertThat(policies.snapshot(boundary).status())
        .isEqualTo(LaunchPaidPromotionPolicyService.Status.CLOSED);
    post(OPS_POLICIES + "/" + id + "/approve", body, a).andExpect(status().isOk());
    assertThat(policies.snapshot(boundary.minusNanos(1000)).revision().freeMonths()).isEqualTo(3);
    assertThat(policies.snapshot(boundary).revision().freeMonths()).isOne();
    assertThat(policies.snapshot(end).status())
        .isEqualTo(LaunchPaidPromotionPolicyService.Status.CLOSED);
    assertThat(v2.status(principal, null).contract()).isEqualTo(saved.contract());
    assertThat(v2.status(principal, null).consent().statement()).contains("이어지는 3개월은");
  }

  @ParameterizedTest
  @MethodSource("plansAndFirstPaymentTimes")
  void pausingApplicationsPreservesBothV2ContractsAndAnUnresolvedCharge(
      PlanCode plan, long monthly, long first, String unusedPaymentTime) throws Exception {
    Instant start = databaseNow().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    Instant boundary = start.plus(2, ChronoUnit.DAYS);
    Instant end = boundary.plus(31, ChronoUnit.DAYS);
    Instant pause = boundary.plus(1, ChronoUnit.HOURS);
    seedPolicy(start, boundary, null);
    publishPrices();
    Owner prior = office();
    Owner recent = office();
    Owner pending = office();
    LaunchPaidPromotionService v2 = serviceWithStatementVersion("V2");
    Offer earlier = v2.status(prior.principal(), plan).offer();
    PromotionStatus old =
        txContract(v2, prior.principal(), contractRequest(earlier, true), "three-month");
    assertThat(old.contract().freeMonths()).isEqualTo(3);
    Offer stale = v2.status(pending.principal(), plan).offer();

    Cookie proposer =
        sessionOf(operator("Schedule proposer", OperatorRole.OPS, OperatorRole.BILLING));
    Cookie approver = sessionOf(operator("Schedule approver", OperatorRole.BILLING));
    stepUp(proposer);
    stepUp(approver);
    for (String action : List.of("SCHEDULE", "PAUSE")) {
      String body =
          policyBody(
                  action,
                  action.equals("SCHEDULE") ? boundary : pause,
                  boundary,
                  end,
                  "TEST-REVISION-" + action)
              .replace("\"freeMonthsAfterFirstPayment\":3", "\"freeMonthsAfterFirstPayment\":1");
      long id =
          json(post(OPS_POLICIES, body, proposer).andExpect(status().isCreated()).andReturn())
              .get("id")
              .asLong();
      post(OPS_POLICIES + "/" + id + "/approve", body, approver).andExpect(status().isOk());
    }
    offsetClock.advanceTo(boundary.plusSeconds(5));
    assertBusiness(
        () -> txContract(v2, pending.principal(), contractRequest(stale, true), "stale-quote"),
        ErrorCode.INVALID_TRANSITION);
    Offer one = v2.status(recent.principal(), plan).offer();
    assertThat(one.freeMonths()).isOne();
    assertThat(one.freeBenefitAmountWon()).isEqualTo(monthly);
    assertThat(one.firstPaymentBreakdown().totalAmount()).isEqualTo(first);
    PromotionStatus current =
        txContract(v2, recent.principal(), contractRequest(one, true), "one-month");
    txConsent(v2, recent.principal(), consentRequest(current, true), "first-consent");
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(recent.principal());
    String order = paymentGateway.charges().getLast().orderId();
    long invoice =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE subscription_id = ?",
            Long.class,
            recent.subscriptionId());
    Offer beforePause = v2.status(pending.principal(), plan).offer();

    offsetClock.advanceTo(pause.plusSeconds(5));
    LaunchPaidPromotionService restored = serviceWithStatementVersion("V2");
    assertThat(restored.status(pending.principal(), plan).unavailableReason()).isEqualTo("PAUSED");
    assertBusiness(
        () -> txContract(restored, pending.principal(), contractRequest(beforePause, true), "late"),
        ErrorCode.INVALID_TRANSITION);
    assertThat(restored.status(recent.principal(), null).state())
        .isEqualTo(State.PAYMENT_VERIFYING);
    assertBusiness(() -> firstPayment(recent.principal()), ErrorCode.PAYMENT_VERIFYING);
    assertThat(paymentGateway.charges()).hasSize(1);
    Instant approved = pause.minusSeconds(1);
    paymentGateway.resolve(order, PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile(invoice)).isPresent();
    assertThat(chargeService.reconcile(invoice)).isEmpty();
    assertThat(
            count(
                """
                SELECT count(*) FROM billing_invoice i
                  JOIN billing_launch_paid_promotion_benefit b ON b.first_invoice_id = i.id
                 WHERE i.id = ? AND i.paid_at = ? AND i.billing_period_start < i.paid_at
                   AND b.paid_period_starts_at = i.paid_at
                   AND b.paid_period_ends_at = i.service_period_end
                   AND b.free_months = 1
                """,
                invoice,
                Timestamp.from(approved)))
        .isOne();
    assertThat(restored.status(recent.principal(), null).contract()).isEqualTo(current.contract());
    assertThat(restored.status(recent.principal(), null).state()).isEqualTo(State.PAID_PERIOD);
    PromotionStatus preserved = restored.status(prior.principal(), null);
    assertThat(preserved.contract()).isEqualTo(old.contract());
    txConsent(restored, prior.principal(), consentRequest(preserved, true), "earlier-consent");
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    firstPayment(prior.principal());
    assertThat(paymentGateway.charges()).hasSize(2).allMatch(c -> c.amount() == first);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(2);
    for (Owner o : List.of(prior, recent)) {
      int months = o == prior ? 3 : 1;
      assertThat(
              count(
                  "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE office_id = ?"
                      + " AND first_payment_amount_won = ? AND free_benefit_amount_won = ?",
                  o.officeId(),
                  first,
                  monthly * months))
          .isOne();
      Instant paidStart =
          jdbcTemplate
              .queryForObject(
                  "SELECT billing_period_start FROM billing_invoice WHERE subscription_id = ?",
                  Timestamp.class,
                  o.subscriptionId())
              .toInstant();
      if (o == recent) {
        assertThat(paidStart).isBefore(approved);
        paidStart = approved;
      }
      assertThat(currentPeriodEnd(o.subscriptionId()))
          .isEqualTo(LaunchPaidPromotionSchedule.schedule(paidStart, months).freePeriodEndsAt());
    }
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
    String detail = OPS_POLICIES + "/" + id;
    Cookie opsReader = sessionOf(operator("Policy reader", OperatorRole.OPS));
    Cookie supportReader = sessionOf(operator("Support reader", OperatorRole.SUPPORT));
    for (Cookie reader : List.of(opsReader, approverSession)) {
      mockMvc
          .perform(get(detail).cookie(reader))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.id").value(id))
          .andExpect(jsonPath("$.programCode").value(PROGRAM))
          .andExpect(jsonPath("$.action").value("EXTEND"))
          .andExpect(jsonPath("$.status").value("APPROVED"))
          .andExpect(jsonPath("$.approvedByOperatorId").value(approver.id()))
          .andExpect(jsonPath("$.evidenceReference").value("POLICY-EXTEND-1"));
    }
    assertError(mockMvc.perform(get(detail)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get(detail).cookie(supportReader)), ErrorCode.FORBIDDEN);
    String issuance = detail + "/issuance";
    assertError(mockMvc.perform(get(issuance)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get(issuance).cookie(supportReader)), ErrorCode.FORBIDDEN);
    mockMvc.perform(get(issuance).cookie(opsReader)).andExpect(status().isOk());
    mockMvc
        .perform(get(issuance).cookie(approverSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.claimed").value(0))
        .andExpect(jsonPath("$.discountTotalWon").value(0));
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isZero();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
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
  void theActiveRepresentativeDecidesOwnRevisionsAloneWhileOrdinaryOperatorsCannot()
      throws Exception {
    Instant start = databaseNow().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    Instant end = start.plus(25, ChronoUnit.DAYS);
    seedPolicy(start, end, null);
    var ceo =
        operator(
            "Representative", OperatorRole.REPRESENTATIVE, OperatorRole.OPS, OperatorRole.BILLING);
    var ordinary = operator("Ordinary operator", OperatorRole.OPS, OperatorRole.BILLING);
    Cookie ceoSession = sessionOf(ceo);
    Cookie ordinarySession = sessionOf(ordinary);
    stepUp(ceoSession);
    stepUp(ordinarySession);

    Instant effective = Instant.now().plusSeconds(5).truncatedTo(ChronoUnit.SECONDS);
    Instant extended = end.plus(14, ChronoUnit.DAYS);
    String extend = policyBody("EXTEND", effective, start, extended, "POLICY-REPRESENTATIVE-1");
    long policyId =
        json(post(OPS_POLICIES, extend, ceoSession).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    post(OPS_POLICIES + "/" + policyId + "/approve", extend, ceoSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.approvedByOperatorId").value(ceo.id()));
    assertThat(policies.effective(effective.plusSeconds(60)).orElseThrow().applicationEndsAt())
        .isEqualTo(extended);

    String pause =
        """
        {"action":"PAUSE","effectiveAt":"%s","evidenceReference":"PAUSE-REPRESENTATIVE-1"}
        """
            .formatted(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    long issuanceId =
        json(post(OPS_ISSUANCE, pause, ceoSession).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    post(OPS_ISSUANCE + "/" + issuanceId + "/approve", pause, ceoSession)
        .andExpect(status().isOk());
    mockMvc
        .perform(get(OPS_ISSUANCE).cookie(ceoSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.paused").value(true));

    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                    + " AND operator_account_id = ? AND target_type ="
                    + " 'LAUNCH_PAID_PROMOTION_POLICY' AND target_id = ? AND detail LIKE"
                    + " 'action=LAUNCH_PAID_PROMOTION_POLICY_APPROVED%'",
                ceo.id(), policyId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                    + " AND operator_account_id = ? AND target_type = 'PROMOTION_ISSUANCE_REVISION'"
                    + " AND target_id = ?"
                    + " AND detail LIKE 'action=SPECIAL_PROMOTION_ISSUANCE_APPROVED%'",
                ceo.id(), issuanceId))
        .isEqualTo(1);
    assertThat(auditCount("LAUNCH_PAID_PROMOTION_POLICY_APPROVED")).isEqualTo(1);
    assertThat(auditCount("SPECIAL_PROMOTION_ISSUANCE_APPROVED")).isEqualTo(1);

    Instant later = effective.plusSeconds(5);
    String extendAgain =
        policyBody("EXTEND", later, start, extended.plus(7, ChronoUnit.DAYS), "POLICY-ORDINARY-1");
    long ordinaryPolicy =
        json(post(OPS_POLICIES, extendAgain, ordinarySession)
                .andExpect(status().isCreated())
                .andReturn())
            .get("id")
            .asLong();
    assertError(
        post(OPS_POLICIES + "/" + ordinaryPolicy + "/approve", extendAgain, ordinarySession),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    String resume =
        """
        {"action":"RESUME","effectiveAt":"%s","evidenceReference":"RESUME-ORDINARY-1"}
        """
            .formatted(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    long ordinaryIssuance =
        json(post(OPS_ISSUANCE, resume, ordinarySession)
                .andExpect(status().isCreated())
                .andReturn())
            .get("id")
            .asLong();
    assertError(
        post(OPS_ISSUANCE + "/" + ordinaryIssuance + "/approve", resume, ordinarySession),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_launch_paid_promotion_policy_revision"
                    + " SET approved_by_operator_id = ? WHERE id = ?",
                ordinary.id(),
                ordinaryPolicy),
        "55000",
        "only independent policy approval is allowed");
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_promotion_issuance_revision"
                    + " SET approved_by_operator_id = ? WHERE id = ?",
                ordinary.id(),
                ordinaryIssuance),
        "55000",
        "only independent issuance approval is allowed");
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_policy_revision"
                    + " WHERE id = ? AND approved_at IS NULL",
                ordinaryPolicy))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_promotion_issuance_revision"
                    + " WHERE id = ? AND approved_at IS NULL",
                ordinaryIssuance))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type = 'REPRESENTATIVE_DECISION'"
                    + " AND operator_account_id = ?",
                ordinary.id()))
        .isZero();
    assertThat(auditCount("REPRESENTATIVE_DECISION")).isEqualTo(2);
    assertThat(auditCount("LAUNCH_PAID_PROMOTION_POLICY_APPROVED")).isEqualTo(1);
    assertThat(auditCount("SPECIAL_PROMOTION_ISSUANCE_APPROVED")).isEqualTo(1);
  }

  @Test
  void ownerWithdrawsAnUnpaidContractOnceAndTheCapacityAndLegacyRouteReopen() throws Exception {
    seedPolicy(databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), 1);
    publishPrices();
    Owner first = office();
    contractAndConsent(first, PlanCode.PRO);
    UUID contractId = promotions.status(first.principal(), null).contract().contractId();
    Owner waiting = office();
    String capacity = "/api/subscriptions/seat-capacity";
    mockMvc
        .perform(get(capacity).cookie(first.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractStatus").value("ACTIVE"))
        .andExpect(jsonPath("$.remainingSeats").value(2));
    mockMvc
        .perform(get(capacity).cookie(waiting.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractStatus").value("LEGACY"))
        .andExpect(jsonPath("$.monthlyAmountWon").isEmpty());
    assertThat(promotions.status(waiting.principal(), PlanCode.PRO).unavailableReason())
        .isEqualTo("CAPACITY_REACHED");

    assertBusiness(
        () -> promotions.withdraw(first.principal(), new WithdrawRequest(contractId, false), null),
        ErrorCode.INVALID_REQUEST);
    assertBusiness(
        () ->
            promotions.withdraw(
                first.principal(), new WithdrawRequest(UUID.randomUUID(), true), null),
        ErrorCode.RESOURCE_NOT_FOUND);

    PromotionStatus withdrawn =
        promotions.withdraw(first.principal(), new WithdrawRequest(contractId, true), "lpp-wd");
    assertThat(withdrawn.state()).isEqualTo(State.NOT_AVAILABLE);
    assertThat(withdrawn.unavailableReason()).isEqualTo("WITHDRAWN");
    assertThat(withdrawn.contract().withdrawnAt()).isNotNull();
    mockMvc
        .perform(get(capacity).cookie(first.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractStatus").value("LEGACY"))
        .andExpect(jsonPath("$.planCode").isEmpty());
    assertThat(
            promotions
                .withdraw(first.principal(), new WithdrawRequest(contractId, true), "lpp-wd")
                .unavailableReason())
        .isEqualTo("WITHDRAWN");
    assertThat(
            promotions
                .withdraw(first.principal(), new WithdrawRequest(contractId, true), "lpp-wd-2")
                .unavailableReason())
        .isEqualTo("WITHDRAWN");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_withdrawal")).isEqualTo(1);

    // 철회한 계약은 정원과 기존 구매 동의에서 빠지고, 사무소는 기존 결제 경로로 돌아간다.
    assertThat(promotions.status(waiting.principal(), PlanCode.PRO).state())
        .isEqualTo(State.ELIGIBLE);
    assertThat(billingQueries.hasFlatRateContract(first.officeId())).isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT agreed FROM subscription_purchase_consent WHERE subscription_id = ?"
                    + " ORDER BY id DESC LIMIT 1",
                Boolean.class,
                first.subscriptionId()))
        .isFalse();
    PromotionStatus afterWithdrawal = promotions.status(first.principal(), PlanCode.PRO);
    assertThat(afterWithdrawal.offer()).isNull();
    assertBusiness(
        () -> promotions.consent(first.principal(), consentRequest(afterWithdrawal), null),
        ErrorCode.INVALID_TRANSITION);
    assertThatThrownBy(() -> firstPayment(first.principal())).isInstanceOf(BusinessException.class);
    assertThat(paymentGateway.charges()).isEmpty();
    assertPostgresRejects(
        () -> jdbcTemplate.update("DELETE FROM billing_launch_paid_promotion_withdrawal"),
        "55000",
        "withdrawal is durable");

    // 첫 할인 결제가 승인된 계약은 철회할 수 없다.
    contractAndConsent(waiting, PlanCode.PRO);
    firstPayment(waiting.principal());
    UUID paid = promotions.status(waiting.principal(), null).contract().contractId();
    assertBusiness(
        () -> promotions.withdraw(waiting.principal(), new WithdrawRequest(paid, true), null),
        ErrorCode.INVALID_TRANSITION);
    var operator = operator("Paid withdrawal", OperatorRole.BILLING);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_launch_paid_promotion_withdrawal
                    (contract_id, office_id, reason, withdrawn_by_operator_id, note)
                VALUES (?, ?, 'OPERATOR_DECISION', ?, '결제 뒤 철회 시도')
                """,
                paid,
                waiting.officeId(),
                operator.id()),
        "23514",
        "withdrawal requires an unpaid contract");
  }

  @Test
  void aRevisionCannotShortenTheContractedDeadlineAndAnExpiredContractCanStillBeWithdrawn()
      throws Exception {
    publishPrices();
    Instant now = databaseNow().truncatedTo(ChronoUnit.SECONDS);
    Instant deadline = now.plus(5, ChronoUnit.DAYS);
    long scheduled =
        seedPolicy(now.minus(1, ChronoUnit.DAYS), now.plus(2, ChronoUnit.DAYS), null, deadline);
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    UUID contractId = promotions.status(office.principal(), null).contract().contractId();
    assertThat(
            promotions
                .status(office.principal(), null)
                .contract()
                .firstPaymentDeadlineAt()
                .toInstant())
        .isEqualTo(deadline);

    // 승인된 개정이 신청 기간과 첫 결제 기한을 이미 지난 시각으로 줄여도 확정 계약의 기한은 그대로다.
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment,
               eligible_plan_codes, capacity, first_payment_deadline_at, exclude_special_targets,
               public_visible, evidence_reference, proposed_at, approved_at)
          SELECT program_code, 'REVISE', now(), application_starts_at,
                 now() - interval '1 minute', first_payment_discount_percent,
                 free_months_after_first_payment, eligible_plan_codes, capacity,
                 now() - interval '1 minute', exclude_special_targets, public_visible,
                 evidence_reference, now(), now()
            FROM billing_launch_paid_promotion_policy_revision
           WHERE id = ?
          """,
          scheduled);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_paid_promotion_policy_revision"
              + " ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    }
    assertThat(
            jdbcTemplate
                .queryForObject(
                    "SELECT billing_launch_paid_promotion_first_payment_deadline(?)",
                    Timestamp.class,
                    contractId)
                .toInstant())
        .isEqualTo(deadline);
    assertThat(promotions.status(office.principal(), null).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);

    // 계약 기한까지 지나면 첫 결제는 닫히지만, 대표가 철회해 기존 결제 경로로 돌아갈 수 있다.
    jdbcTemplate.execute("ALTER TABLE billing_flat_rate_contract DISABLE TRIGGER USER");
    try {
      jdbcTemplate.update(
          "UPDATE billing_flat_rate_contract"
              + " SET promotion_first_payment_deadline_at = now() - interval '1 minute'"
              + " WHERE id = ?",
          contractId);
    } finally {
      jdbcTemplate.execute("ALTER TABLE billing_flat_rate_contract ENABLE TRIGGER USER");
    }
    PromotionStatus closed = promotions.status(office.principal(), null);
    assertThat(closed.unavailableReason()).isEqualTo("FIRST_PAYMENT_CLOSED");
    assertThat(
            promotions
                .withdraw(office.principal(), new WithdrawRequest(contractId, true), null)
                .unavailableReason())
        .isEqualTo("WITHDRAWN");
    assertThat(billingQueries.hasFlatRateContract(office.officeId())).isFalse();
  }

  @Test
  void operatorsWithdrawOnlyWithTheBillingRoleAStepUpAndANote() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PERSONAL);
    UUID contractId = promotions.status(office.principal(), null).contract().contractId();
    var opsOnly = operator("Withdraw ops", OperatorRole.OPS);
    var billing = operator("Withdraw billing", OperatorRole.BILLING);
    Cookie opsSession = sessionOf(opsOnly);
    stepUp(opsSession);
    Cookie billingSession = sessionOf(billing);
    String path = OPS_POLICIES + "/contracts/" + contractId + "/withdraw";
    String body = "{\"note\":\"대표 요청으로 첫 결제 전 철회\"}";

    post(path, body, opsSession).andExpect(status().isForbidden());
    assertError(post(path, body, billingSession), ErrorCode.STEP_UP_REQUIRED);
    stepUp(billingSession);
    post(path, "{\"note\":\" \"}", billingSession).andExpect(status().isBadRequest());
    post(OPS_POLICIES + "/contracts/" + UUID.randomUUID() + "/withdraw", body, billingSession)
        .andExpect(status().isNotFound());
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_withdrawal")).isZero();
    assertThat(consentChecker.findValid(office.subscriptionId(), 1L)).isPresent();
    long agreementsBefore = count("SELECT count(*) FROM terms_agreement");
    long consentsBefore = count("SELECT count(*) FROM subscription_purchase_consent");

    post(path, body, billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.officeId").value(office.officeId()))
        .andExpect(jsonPath("$.newlyWithdrawn").value(true));
    // 운영자 철회는 고객 명의의 약관·구매 동의 기록을 만들지 않는다. 철회 기록만으로 그 구매 동의가 다른 경로에서 무효가 된다.
    assertThat(count("SELECT count(*) FROM terms_agreement")).isEqualTo(agreementsBefore);
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent"))
        .isEqualTo(consentsBefore);
    assertThat(consentChecker.findValid(office.subscriptionId(), 1L)).isEmpty();
    assertThat(
            billingQueries.isConsentOfWithdrawnContract(
                purchaseConsents
                    .findFirstBySubscriptionIdOrderByIdDesc(office.subscriptionId())
                    .orElseThrow()
                    .getId()))
        .isTrue();
    post(path, body, billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.newlyWithdrawn").value(false));
    assertThat(auditCount("LAUNCH_PAID_PROMOTION_CONTRACT_WITHDRAWN")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_withdrawal"
                    + " WHERE reason = 'OPERATOR_DECISION' AND withdrawn_by_operator_id = ?",
                billing.id()))
        .isEqualTo(1);
    assertThat(promotions.status(office.principal(), null).unavailableReason())
        .isEqualTo("WITHDRAWN");

    // 정책 제안은 OPS 역할만, 그리고 단계 인증이 있어야 한다.
    Instant start = databaseNow().minus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String policy =
        policyBody(
            "EXTEND",
            Instant.now().plusSeconds(60).truncatedTo(ChronoUnit.SECONDS),
            start,
            start.plus(40, ChronoUnit.DAYS),
            "POLICY-ROLE-1");
    post(OPS_POLICIES, policy, billingSession).andExpect(status().isForbidden());
    var freshOps = operator("Fresh ops", OperatorRole.OPS);
    assertError(post(OPS_POLICIES, policy, sessionOf(freshOps)), ErrorCode.STEP_UP_REQUIRED);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_policy_revision"
                    + " WHERE evidence_reference = 'POLICY-ROLE-1'"))
        .isZero();
  }

  @Test
  void anApprovedExtensionMovesTheContractDeadlineAndARevisionCannotLowerItAgain()
      throws Exception {
    publishPrices();
    Instant now = databaseNow().truncatedTo(ChronoUnit.SECONDS);
    Instant start = now.minus(1, ChronoUnit.DAYS);
    Instant end = now.plus(10, ChronoUnit.DAYS);
    Instant contracted = now.plus(20, ChronoUnit.DAYS);
    seedPolicy(start, end, null, contracted);
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    UUID contractId = promotions.status(office.principal(), null).contract().contractId();
    assertThat(contractDeadline(contractId)).isEqualTo(contracted);

    var proposer = operator("Deadline proposer", OperatorRole.OPS);
    var approver = operator("Deadline approver", OperatorRole.BILLING);
    Cookie proposerSession = sessionOf(proposer);
    Cookie approverSession = sessionOf(approver);
    stepUp(proposerSession);
    stepUp(approverSession);

    // 제안과 독립 승인을 거친 연장은 확정 계약의 실제 첫 결제 기한을 늘린다.
    Instant extended = now.plus(40, ChronoUnit.DAYS);
    String extend =
        policyBody(
            "EXTEND", now.minus(1, ChronoUnit.HOURS), start, end, "POLICY-DEADLINE-1", extended);
    long extendId =
        json(post(OPS_POLICIES, extend, proposerSession)
                .andExpect(status().isCreated())
                .andReturn())
            .get("id")
            .asLong();
    post(OPS_POLICIES + "/" + extendId + "/approve", extend, approverSession)
        .andExpect(status().isOk());
    assertThat(contractDeadline(contractId)).isEqualTo(extended);
    assertThat(
            promotions
                .status(office.principal(), null)
                .contract()
                .firstPaymentDeadlineAt()
                .toInstant())
        .isEqualTo(extended);

    // 개정은 계약이 본 연장 기한보다 이르게 내릴 수 없다.
    String lower =
        policyBody(
            "REVISE",
            now.minus(2, ChronoUnit.HOURS),
            start,
            end,
            "POLICY-DEADLINE-2",
            now.plus(30, ChronoUnit.DAYS));
    long lowerId =
        json(post(OPS_POLICIES, lower, proposerSession).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    assertError(
        post(OPS_POLICIES + "/" + lowerId + "/approve", lower, approverSession),
        ErrorCode.INVALID_TRANSITION);
    assertThat(contractDeadline(contractId)).isEqualTo(extended);

    // 기한을 유지하거나 늘리는 개정은 승인된다.
    Instant later = extended.plus(1, ChronoUnit.DAYS);
    String keep =
        policyBody(
            "REVISE", now.minus(3, ChronoUnit.HOURS), start, end, "POLICY-DEADLINE-3", later);
    long keepId =
        json(post(OPS_POLICIES, keep, proposerSession).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    post(OPS_POLICIES + "/" + keepId + "/approve", keep, approverSession)
        .andExpect(status().isOk());
    assertThat(contractDeadline(contractId)).isEqualTo(later);
  }

  @Test
  void aPaymentInFlightBlocksWithdrawalAndOnlyTheOfficeOwnerCanWithdraw() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    UUID contractId = promotions.status(office.principal(), null).contract().contractId();
    String body = objectMapper.writeValueAsString(new WithdrawRequest(contractId, true));

    TestData.Staff agent =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaffIn(
                office.owner().office(),
                appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()),
                OfficeMembershipRole.AGENT);
    post(ROOT + "/withdraw", body, memberSession(agent)).andExpect(status().isForbidden());
    Owner stranger = office();
    post(ROOT + "/withdraw", body, stranger.session()).andExpect(status().is4xxClientError());
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_withdrawal")).isZero();

    // 첫 결제 결과를 확인하는 중이면 대표도 운영자도 철회할 수 없다.
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(office.principal());
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE office_id = ? AND status = 'VERIFYING'",
                office.officeId()))
        .isEqualTo(1);
    assertBusiness(
        () -> promotions.withdraw(office.principal(), new WithdrawRequest(contractId, true), null),
        ErrorCode.PAYMENT_VERIFYING);
    var billing = operator("In-flight withdrawal", OperatorRole.BILLING);
    assertBusiness(
        () -> promotions.withdrawByOperator(contractId, billing.id(), "결제 확인 중 철회 시도"),
        ErrorCode.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_withdrawal")).isZero();
  }

  @Test
  void aWithdrawnOfficeHeldPastThirtyDaysEndsWhenTheJobRunsAndKeepsItsReturnPeriod()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), databaseNow().plus(20, ChronoUnit.DAYS), null);
    publishPrices();
    Owner office = office(databaseNow().minus(40, ChronoUnit.DAYS));
    contractAndConsent(office, PlanCode.PRO);
    UUID contractId = promotions.status(office.principal(), null).contract().contractId();
    billingJob.runPrePaymentExpiry(Instant.now());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("PRE_PAYMENT");

    promotions.withdraw(office.principal(), new WithdrawRequest(contractId, true), null);
    Instant runAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    billingJob.runPrePaymentExpiry(runAt);

    // 30일 시점으로 소급하지 않고 실행 시각에 끝내므로 반환 기간(종료 뒤 30일)이 남는다.
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    Instant endedAt =
        jdbcTemplate
            .queryForObject(
                "SELECT ended_at FROM subscription WHERE id = ?",
                Timestamp.class,
                office.subscriptionId())
            .toInstant();
    assertThat(endedAt).isEqualTo(runAt);
    assertThat(endedAt.plus(30, ChronoUnit.DAYS)).isAfter(Instant.now());
  }

  @Test
  void prePaymentOfficesStayWhileThePromotionCanStillBeAppliedForOrPaid() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), databaseNow().plus(20, ChronoUnit.DAYS), null);
    publishPrices();
    Instant longAgo = databaseNow().minus(40, ChronoUnit.DAYS);
    Owner applicable = office(longAgo);
    Owner contracted = office(longAgo);
    contractAndConsent(contracted, PlanCode.PRO);
    var unverified = staff(OfficeMembershipRole.OWNER);
    long unverifiedSubscription =
        new BillingFixtures(jdbcTemplate)
            .subscription(unverified.office().getId())
            .status("PRE_PAYMENT")
            .prePaymentSince(longAgo)
            .insert();

    billingJob.runPrePaymentExpiry(Instant.now());

    assertThat(subscriptionStatus(applicable.subscriptionId())).isEqualTo("PRE_PAYMENT");
    assertThat(subscriptionStatus(contracted.subscriptionId())).isEqualTo("PRE_PAYMENT");
    assertThat(subscriptionStatus(unverifiedSubscription)).isEqualTo("ENDED");
  }

  @Test
  void concurrentContractRequestsForOneOfficeConfirmASingleContract() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    Offer offer = offerFor(office, PlanCode.PRO);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<PromotionStatus>> results =
          Stream.of("lpp-race-1", "lpp-race-2")
              .map(
                  key ->
                      pool.submit(
                          () -> {
                            start.await();
                            return promotions.contract(
                                office.principal(), contractRequest(offer), key);
                          }))
              .toList();
      start.countDown();
      for (Future<PromotionStatus> result : results) {
        try {
          assertThat(result.get(30, TimeUnit.SECONDS).state()).isEqualTo(State.READY_FOR_CONSENT);
        } catch (ExecutionException e) {
          assertThat(e.getCause()).isInstanceOf(BusinessException.class);
        }
      }
    } finally {
      pool.shutdownNow();
    }
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isEqualTo(1);
  }

  @Test
  void concurrentFirstPaymentAndRenewalAfterCancellationDoNotSendExtraCharges() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PERSONAL);
    var terms = billingQueries.findFlatRateTerms(office.officeId()).orElseThrow();
    FirstPaymentRequest confirmation =
        new FirstPaymentRequest(terms.contractId(), terms.priceRevision(), 19_500L);

    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<Boolean>> requests =
          java.util.stream.IntStream.range(0, 2)
              .mapToObj(
                  index ->
                      pool.submit(
                          () -> {
                            start.await();
                            try {
                              directPayment.firstPayment(office.principal(), confirmation);
                              return true;
                            } catch (BusinessException e) {
                              assertThat(e.getErrorCode())
                                  .isIn(ErrorCode.PAYMENT_VERIFYING, ErrorCode.INVALID_TRANSITION);
                              return false;
                            }
                          }))
              .toList();
      start.countDown();
      int acknowledged = 0;
      for (Future<Boolean> request : requests) {
        if (request.get(30, TimeUnit.SECONDS)) {
          acknowledged++;
        }
      }
      assertThat(acknowledged).isPositive();
    }
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE subscription_id = ?",
                office.subscriptionId()))
        .isEqualTo(1L);

    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    var cancellation = cancellationService.cancel(office.principal(), session);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(subscriptionCurrent.current(office.principal()).nextChargeAt()).isNull();

    offsetClock.advanceTo(cancellation.effectiveAt().toInstant().plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE subscription_id = ?",
                office.subscriptionId()))
        .isEqualTo(1L);
  }

  @Test
  void aDiscountedFirstPaymentIsRefundedFromTheAmountActuallyPaid() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(office.principal());
    long invoiceId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE status = 'PAID'", Long.class);

    refundRequests.create(
        office.principal(),
        new RefundRequestCreateRequest(invoiceId, RefundReasonCode.INCORRECT_CHARGE, null, null));

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT refund_amount FROM refund_request WHERE invoice_id = ?",
                Long.class,
                invoiceId))
        .isEqualTo(29500L);
  }

  @Test
  void aPromotionPaymentApprovedAfterTheCancellationStartsNoBenefitAndIsReceivedForAFullRefund()
      throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    firstPayment(office.principal());
    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    cancellationService.cancel(office.principal(), session);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");

    paymentGateway.resolve(paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    billingJob.runReconciliation();

    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
    long refundId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM refund_request WHERE office_id = ? AND reason_code = 'LATE_APPROVAL'"
                + " AND status = 'RECEIVED' AND refund_amount = 29500",
            Long.class,
            office.officeId());
    assertThat(paymentGateway.cancels()).isEmpty();
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE office_id = ?",
                String.class,
                office.officeId()))
        .isEqualTo("FULLY_REFUNDED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");

    var issuance =
        promotionPolicies.issuance(
            operator("Late approval issuance", OperatorRole.BILLING).id(),
            count("SELECT id FROM billing_launch_paid_promotion_policy_revision"));
    assertThat(issuance.claimed()).isEqualTo(1);
    assertThat(issuance.firstPaid()).isZero();
    assertThat(issuance.awaitingFirstPayment()).isZero();
    UUID contractId = promotions.status(office.principal(), null).contract().contractId();
    assertThatThrownBy(
            () ->
                promotions.withdraw(
                    office.principal(), new WithdrawRequest(contractId, true), null))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVALID_TRANSITION);
              assertThat(e.getDetails())
                  .containsEntry("reason", "FIRST_PAYMENT_APPROVED_AFTER_END");
            });
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_withdrawal")).isZero();
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE paid_at IS NOT NULL"))
        .isEqualTo(1);
  }

  private Owner paidOffice() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    firstPayment(office.principal());
    return office;
  }

  private long firstInvoiceId(Owner office) {
    return jdbcTemplate.queryForObject(
        "SELECT id FROM billing_invoice WHERE office_id = ? AND status IN ('PAID',"
            + " 'PARTIALLY_REFUNDED', 'FULLY_REFUNDED')",
        Long.class,
        office.officeId());
  }

  private long requestRefund(Owner office, long invoiceId, RefundReasonCode reason) {
    return refundRequests
        .create(office.principal(), new RefundRequestCreateRequest(invoiceId, reason, null, null))
        .body()
        .refundId();
  }

  private void approveRefund(long refundId, Long eventId, Long amount) {
    refundProcessing.review(
        refundId,
        refundOperators.creatorOperator(),
        new ReviewCommand(true, null, eventId, amount));
  }

  private long recordWithdrawalEvidence(
      long refundId, Decision decision, long unprovided, long provided) {
    long preparer = refundOperators.approverOperator();
    long reviewer = refundOperators.creatorOperator();
    var repository = new LegalWithdrawalRepository(jdbcClient);
    transactionTemplate.executeWithoutResult(
        status -> {
          var refund = refundProcessing.lockLegalWithdrawalForReview(refundId);
          Instant receivedAt = refund.getRequestedAt();
          Instant written = receivedAt.minus(1, ChronoUnit.DAYS);
          var effective = com.sairo.be.global.support.TimeRules.displayDate(written);
          repository.assign(refundId, preparer, receivedAt);
          var receipt =
              withdrawalOriginals.attach(
                  refund,
                  preparer,
                  new Registration(
                      Source.WRITTEN_EXTRACT,
                      written,
                      "Synthetic receipt extract",
                      RetentionClass.TRANSACTION,
                      null,
                      null,
                      true));
          var analysis =
              withdrawalOriginals.attach(
                  refund,
                  preparer,
                  new Registration(
                      Source.SERVICE_AMOUNT_SNAPSHOT,
                      receivedAt,
                      "Synthetic service calculation",
                      RetentionClass.TRANSACTION,
                      null,
                      null,
                      true));
          var calendar =
              withdrawalOriginals.attach(
                  refund,
                  preparer,
                  new Registration(
                      Source.APPROVED_CALENDAR_VERSION,
                      written,
                      "Synthetic calendar version",
                      RetentionClass.TRANSACTION,
                      null,
                      null,
                      true));
          var determination =
              new Determination(
                  Channel.WRITTEN,
                  effective,
                  receipt.id(),
                  decision,
                  analysis.id(),
                  effective.plusDays(5),
                  calendar.id(),
                  provided,
                  unprovided);
          repository.record(refundId, preparer, receivedAt, determination);
          withdrawalOriginals.recordReview(
              refundId,
              repository.latest(refundId).orElseThrow(),
              reviewer,
              java.util.List.of(receipt.digest(), analysis.digest(), calendar.digest()));
        });
    return preparer;
  }

  private void executeRefund(long refundId) {
    refundProcessing.execute(refundId, new BillingFixtures(jdbcTemplate).creatorOperator());
  }

  private long closures(Owner office) {
    return count(
        "SELECT count(*) FROM billing_launch_paid_promotion_refund_closure WHERE office_id = ?",
        office.officeId());
  }

  private long endNotices(Owner office) {
    return count(
        "SELECT count(*) FROM notification WHERE office_id = ? AND message LIKE"
            + " '%전액 환불되어 구독이 종료%'",
        office.officeId());
  }

  private String refundStatus(long refundId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM refund_request WHERE id = ?", String.class, refundId);
  }

  private void insertCancellation(Owner office, String requestedAt, String effectiveAt) {
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, now() + CAST(? AS interval),"
            + " now() + CAST(? AS interval), ?)",
        office.subscriptionId(),
        requestedAt,
        effectiveAt,
        office.owner().membership().getId());
  }

  @ParameterizedTest
  @EnumSource(
      value = RefundReasonCode.class,
      names = {"WITHDRAWAL_REQUEST", "LEGAL_WITHDRAWAL", "FIRST_PAYMENT_FULL_REFUND"})
  void aFullRefundOfTheFirstPaymentRequestedByTheOwnerEndsTheSubscriptionAndClosesTheBenefit(
      RefundReasonCode reason) throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);

    long refundId = requestRefund(office, invoiceId, reason);
    if (reason == RefundReasonCode.LEGAL_WITHDRAWAL) {
      long invoiceAmount = count("SELECT amount FROM billing_invoice WHERE id = ?", invoiceId);
      recordWithdrawalEvidence(refundId, Decision.FULL, invoiceAmount, 0);
    }
    approveRefund(refundId, null, null);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(office)).isZero();
    executeRefund(refundId);

    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("FULLY_REFUNDED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT ended_at IS NOT NULL FROM subscription WHERE id = ?",
                Boolean.class,
                office.subscriptionId()))
        .isTrue();
    assertThat(closures(office)).isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reason_code FROM billing_launch_paid_promotion_refund_closure"
                    + " WHERE office_id = ?",
                String.class,
                office.officeId()))
        .isEqualTo("REFUND_FULL_FIRST_PAYMENT");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT basis FROM billing_launch_paid_promotion_refund_closure"
                    + " WHERE office_id = ?",
                String.class,
                office.officeId()))
        .isEqualTo("OWNER_REFUND_REQUEST");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT billing_launch_paid_promotion_open(?)", Boolean.class, office.officeId()))
        .isFalse();
    assertThat(endNotices(office)).isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT clock_timestamp() < ended_at + interval '30 days' FROM subscription"
                    + " WHERE id = ?",
                Boolean.class,
                office.subscriptionId()))
        .isTrue();
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE office_id = ? AND status IN"
                    + " ('UNBILLED', 'FAILED', 'PROCESSING', 'VERIFYING')",
                office.officeId()))
        .isZero();
  }

  @Test
  void aSubscriptionEndedByAFullRefundIsNotShownAsUnpaid() throws Exception {
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.FIRST_PAYMENT_FULL_REFUND);
    approveRefund(refundId, null, null);
    executeRefund(refundId);

    mockMvc
        .perform(get("/api/auth/context").cookie(office.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").value("SUBSCRIPTION_ENDED"));
    assertEndedWithoutAnythingToPay(office);
  }

  @Test
  void aSubscriptionEndedByItsCancellationIsNotShownAsUnpaid() throws Exception {
    Owner office = paidOffice();
    MockHttpSession session = new MockHttpSession();
    stepUpState.grant(session);
    var cancellation = cancellationService.cancel(office.principal(), session);
    offsetClock.advanceTo(cancellation.effectiveAt().toInstant().plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());

    assertEndedWithoutAnythingToPay(office);
  }

  private void assertEndedWithoutAnythingToPay(Owner office) {
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(billingQueries.outstandingAmount(office.officeId())).isZero();
    Long userId = office.owner().user().getId();
    AccessJudgement judged = accessContext.judge(userId);
    for (Object response :
        List.of(
            AuthMapper.toAccessCondition(userId, judged),
            AuthMapper.toAuthContext(userId, judged, null, false, false))) {
      JsonNode body = objectMapper.valueToTree(response);
      assertThat(body.path("accessCondition").asString()).isEqualTo("PAYMENT_OVERDUE");
      assertThat(body.path("overdueReason").asString()).isEqualTo("SUBSCRIPTION_ENDED");
      assertThat(body.path("returnPeriodEndsAt").asString()).isNotBlank();
    }
  }

  @Test
  void aPartialRefundKeepsTheSubscriptionAndTheBenefit() throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);

    long refundId = requestRefund(office, invoiceId, RefundReasonCode.SERVICE_FAILURE);
    approveRefund(refundId, 1L, 1000L);
    executeRefund(refundId);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("PARTIALLY_REFUNDED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(office)).isZero();
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 1, 864_000})
  void refundingTheTimeLeftAfterARevocationKeepsThePromotionSubscriptionAndItsBenefit(
      long secondsAfterPayment) throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);
    Instant freeEnd = currentPeriodEnd(office.subscriptionId());
    registrations.revokeOffice(
        refundOperators.creatorOperator(), office.officeId(), new OpsOfficeRevokeRequest("test"));
    jdbcTemplate.update(
        "UPDATE office_registration SET revoked_at = (SELECT billing_period_start FROM"
            + " billing_invoice WHERE id = ?) + make_interval(secs => ?)"
            + " WHERE resulting_office_id = ?",
        invoiceId,
        (double) secondsAfterPayment,
        office.officeId());

    suspensions.settleRevokedOffices();
    suspensions.settleRevokedOffices();

    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(count("SELECT count(*) FROM refund_request WHERE office_id = ?", office.officeId()))
        .isEqualTo(1);
    long refundId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM refund_request WHERE invoice_id = ? AND reason_code ="
                + " 'AUTH_SUSPENSION'",
            Long.class,
            invoiceId);
    assertThat(refundStatus(refundId)).isEqualTo("RECEIVED");
    assertThat(paymentGateway.cancels()).isEmpty();

    approveRefund(refundId, office.officeId(), null);
    executeRefund(refundId);
    subscriptionEnds.sweep();

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo(secondsAfterPayment == 0 ? "FULLY_REFUNDED" : "PARTIALLY_REFUNDED");
    assertThat(closures(office)).isZero();
    assertThat(endNotices(office)).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(currentPeriodEnd(office.subscriptionId())).isEqualTo(freeEnd);

    var reapproved =
        revocations.reapprove(
            refundOperators.creatorOperator(),
            office.officeId(),
            new OpsOfficeReapproveRequest("test"));
    assertThat(reapproved.subscriptionResumed()).isFalse();
    assertThat(reapproved.subscriptionStatus()).isEqualTo("ACTIVE");
    assertThat(currentPeriodEnd(office.subscriptionId())).isEqualTo(freeEnd);
  }

  @Test
  void anApprovedOrUnconfirmedRefundDoesNotEndTheSubscription() throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);

    long refundId = requestRefund(office, invoiceId, RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");

    paymentGateway.respondToCancelWith(PaymentStatus.VERIFYING);
    executeRefund(refundId);
    assertThat(refundStatus(refundId)).isNotEqualTo("COMPLETED");
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(office)).isZero();
  }

  @Test
  void theSweepClosesAnAlreadyCompletedRefundOnceAndRepeatsAreNoOps() throws Exception {
    doNothing().when(subscriptionEnds).afterRefundCompleted(anyLong());
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");

    assertThat(subscriptionEnds.sweep()).isEqualTo(1);
    Timestamp endedAt =
        jdbcTemplate.queryForObject(
            "SELECT ended_at FROM subscription WHERE id = ?",
            Timestamp.class,
            office.subscriptionId());
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT ended_at FROM subscription WHERE id = ?",
                Timestamp.class,
                office.subscriptionId()))
        .isEqualTo(endedAt);
    assertThat(closures(office)).isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM system_job_run WHERE job_name ="
                    + " 'billing-refund-subscription-end' AND status = 'SUCCESS'"))
        .isEqualTo(1L);
    assertThat(endNotices(office)).isEqualTo(1L);
  }

  @Test
  void theEndingRunsOnlyAfterTheRefundTransactionHasGivenItsConnectionBack() throws Exception {
    List<Boolean> inTransaction = new java.util.ArrayList<>();
    doAnswer(
            invocation -> {
              inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
              return invocation.callRealMethod();
            })
        .when(subscriptionEnds)
        .endForInvoice(anyLong(), anyBoolean());
    Owner office = paidOffice();
    refundFirstPaymentInFull(office);

    assertThat(inTransaction).containsExactly(false);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(closures(office)).isEqualTo(1L);
  }

  @Test
  void anEndingThatFailsRightAfterTheRefundIsClosedByTheSweep() throws Exception {
    doThrow(new IllegalStateException("connection"))
        .doCallRealMethod()
        .when(subscriptionEnds)
        .endForInvoice(anyLong(), anyBoolean());
    Owner office = paidOffice();
    long refundId = refundFirstPaymentInFull(office);
    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");

    assertThat(subscriptionEnds.sweep()).isEqualTo(1);

    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(closures(office)).isEqualTo(1L);
    assertThat(endNotices(office)).isEqualTo(1L);
  }

  @Test
  void aSweepInterruptedByAStoppedServerIsRunAgainOnceItIsStale() throws Exception {
    doNothing().when(subscriptionEnds).afterRefundCompleted(anyLong());
    Owner office = paidOffice();
    refundFirstPaymentInFull(office);
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, office_id, idempotency_key, status, started_at)"
            + " SELECT 'billing-refund-subscription-end', office_id,"
            + " 'refund-subscription-end:' || contract_id, 'RUNNING', now()"
            + " FROM billing_launch_paid_promotion_benefit WHERE subscription_id = ?",
        office.subscriptionId());

    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = started_at - interval '400 days'"
            + " WHERE job_name = 'billing-refund-subscription-end'");

    assertThat(subscriptionEnds.sweep()).isEqualTo(1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(closures(office)).isEqualTo(1L);
  }

  private long refundFirstPaymentInFull(Owner office) throws Exception {
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    return refundId;
  }

  @Test
  void concurrentInlineAndSweepEndingsProduceTheSameSingleResult() throws Exception {
    doNothing().when(subscriptionEnds).afterRefundCompleted(anyLong());
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);
    long refundId = requestRefund(office, invoiceId, RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    executeRefund(refundId);

    ExecutorService pool = Executors.newFixedThreadPool(6);
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<Object>> results = new java.util.ArrayList<>();
      for (int i = 0; i < 6; i++) {
        boolean inline = i % 2 == 0;
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return inline
                      ? (Object) subscriptionEnds.endForInvoice(invoiceId, false)
                      : (Object) subscriptionEnds.sweep();
                }));
      }
      start.countDown();
      for (Future<Object> result : results) {
        result.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    assertThat(closures(office)).isEqualTo(1L);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(endNotices(office)).isEqualTo(1L);
  }

  @Test
  void withTheSwitchOffACompletedFullRefundLeavesTheSubscriptionAsItWas() throws Exception {
    ReflectionTestUtils.setField(subscriptionEnds, "enabled", false);
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    executeRefund(refundId);

    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(office)).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM system_job_run WHERE job_name ="
                    + " 'billing-refund-subscription-end'"))
        .isZero();
  }

  @Test
  void anyBookedCancellationLeavesTheSubscriptionAndTheCancellationAsItWas() throws Exception {
    Owner pending = paidOffice();
    insertCancellation(pending, "0 seconds", "20 days");
    long refundId =
        requestRefund(pending, firstInvoiceId(pending), RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    assertThat(subscriptionStatus(pending.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(pending)).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM subscription_cancellation WHERE subscription_id = ? AND"
                    + " revoked_at IS NULL",
                pending.subscriptionId()))
        .isEqualTo(1L);

    Owner effective = office();
    contractAndConsent(effective, PlanCode.PRO);
    firstPayment(effective.principal());
    insertCancellation(effective, "-2 days", "-1 minute");
    long second =
        requestRefund(effective, firstInvoiceId(effective), RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(second, null, null);
    executeRefund(second);
    assertThat(subscriptionStatus(effective.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(effective)).isZero();
    assertThat(subscriptionEnds.sweep()).isZero();
  }

  @Test
  void partialRefundsThatAddUpToTheWholeInvoiceDoNotEndTheSubscription() throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);
    long first = requestRefund(office, invoiceId, RefundReasonCode.SERVICE_FAILURE);
    approveRefund(first, 1L, 1000L);
    executeRefund(first);
    long rest = requestRefund(office, invoiceId, RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(rest, null, null);
    executeRefund(rest);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("FULLY_REFUNDED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(closures(office)).isZero();
  }

  @Test
  void aRefundClosedByTheOperatorWithoutAGatewayConfirmationDoesNotEndTheSubscription()
      throws Exception {
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.WITHDRAWAL_REQUEST);
    approveRefund(refundId, null, null);
    paymentGateway.respondToCancelWith(PaymentStatus.FAILED);
    executeRefund(refundId);
    assertThat(refundStatus(refundId)).isEqualTo("FAILED");

    refundProcessing.resolveManually(
        refundId, new BillingFixtures(jdbcTemplate).creatorOperator(), "REF-1");

    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE office_id = ? AND id = ?",
                String.class,
                office.officeId(),
                firstInvoiceId(office)))
        .isEqualTo("FULLY_REFUNDED");
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(office)).isZero();
  }

  @Test
  void theOperatorCannotTypeAPartialAmountForTheNewCustomerReasons() throws Exception {
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.LEGAL_WITHDRAWAL);

    assertThatThrownBy(() -> approveRefund(refundId, null, 1000L))
        .isInstanceOf(BusinessException.class);
    assertThat(refundStatus(refundId)).isNotEqualTo("APPROVED");
  }

  @Test
  void aVerifiedUnprovidedShareNeedsIndependentApprovalAndDoesNotEndTheFirstSubscription()
      throws Exception {
    Owner office = paidOffice();
    long invoice = firstInvoiceId(office);
    long refund = requestRefund(office, invoice, RefundReasonCode.LEGAL_WITHDRAWAL);
    long paid = count("SELECT amount FROM billing_invoice WHERE id = ?", invoice);
    long unprovided = paid / 2;
    assertThatThrownBy(() -> approveRefund(refund, null, null))
        .isInstanceOf(BusinessException.class);
    long preparer =
        recordWithdrawalEvidence(
            refund, Decision.DIVISIBLE_UNPROVIDED, unprovided, paid - unprovided);
    assertThatThrownBy(
            () ->
                refundProcessing.review(
                    refund, preparer, new ReviewCommand(true, null, null, null)))
        .isInstanceOf(BusinessException.class);
    approveRefund(refund, null, null);
    assertThat(count("SELECT refund_amount FROM refund_request WHERE id = ?", refund))
        .isEqualTo(unprovided);
    executeRefund(refund);
    assertThat(refundStatus(refund)).isEqualTo("COMPLETED");
    assertThat(
            count(
                "SELECT count(*) FROM refund_request WHERE id = ? AND pg_refund_id IS NOT NULL",
                refund))
        .isEqualTo(1);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(closures(office)).isZero();
  }

  @Test
  void anOfficeClosedByRefundShowsAnEndedPromotionAndNoLongerCountsAsAFlatRateContract()
      throws Exception {
    Owner office = paidOffice();
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.FIRST_PAYMENT_FULL_REFUND);
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");

    PromotionStatus status = promotions.status(office.principal(), null);

    assertThat(status.state()).isEqualTo(State.NOT_AVAILABLE);
    assertThat(status.unavailableReason()).isEqualTo("CLOSED_BY_REFUND");
    assertThat(status.reconsentRequired()).isFalse();
    assertThat(billingQueries.hasFlatRateContract(office.officeId())).isFalse();
    assertThat(billingQueries.findFlatRateTerms(office.officeId())).isEmpty();
    assertThat(billingQueries.hasFlatRatePaidConsent(office.officeId())).isFalse();
    assertThat(billingQueries.flatRateChargeOpen(office.officeId())).isFalse();

    var principal = office.principal();
    var current = subscriptionCurrent.current(principal);
    assertThat(current.isInReturnPeriod()).isTrue();
    assertThat(current.returnPeriodEndsAt()).isNotNull();
    assertThat(current.canRetryPayment()).isFalse();
    assertThat(current.readiness().legacyPurchaseConsentAvailable()).isFalse();
    assertThat(current.readiness().hasValidConsent()).isFalse();
    assertThat(current.priceVersion()).isNull();
    assertThat(current.nextChargeAmount()).isNull();
    long consents = count("SELECT count(*) FROM subscription_purchase_consent");
    int charges = paymentGateway.charges().size();
    assertBusiness(() -> billingPlans.plans(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertBusiness(() -> legacyConsent.preview(principal, null, null), ErrorCode.FEATURE_NOT_OPEN);
    OffsetDateTime start = offsetClock.instant().atOffset(ZoneOffset.UTC);
    var request =
        new SubscriptionPurchaseConsentRequest(
            "1.1",
            SubscriptionPlan.SOLO,
            1,
            "STANDARD",
            null,
            39900L,
            39900L,
            start,
            start.plusMonths(1),
            start,
            true);
    assertBusiness(
        () -> legacyConsent.record(principal, request, "refund-closed-legacy"),
        ErrorCode.FEATURE_NOT_OPEN);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent")).isEqualTo(consents);
    assertThat(billingQueries.countInvoices(office.subscriptionId())).isEqualTo(1);
    assertThat(paymentGateway.charges()).hasSize(charges);
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
  }

  @ParameterizedTest
  @EnumSource(
      value = RefundReasonCode.class,
      names = {"INCORRECT_CHARGE", "DUPLICATE_CHARGE"})
  void aFullRefundThatCorrectsAChargeKeepsTheSubscriptionAndTheDatabaseRefusesToCloseIt(
      RefundReasonCode reason) throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);
    UUID contract =
        jdbcTemplate.queryForObject(
            "SELECT contract_id FROM billing_launch_paid_promotion_benefit WHERE office_id = ?",
            UUID.class,
            office.officeId());
    long refundId = requestRefund(office, invoiceId, reason);
    approveRefund(refundId, null, null);
    executeRefund(refundId);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("FULLY_REFUNDED");
    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ACTIVE");
    assertThat(subscriptionEnds.sweep()).isZero();
    assertThat(closures(office)).isZero();
    for (String basis : List.of("OWNER_REFUND_REQUEST", "INTERNAL_TEST_OFFICE")) {
      assertPostgresRejects(
          () ->
              jdbcTemplate.update(
                  "INSERT INTO billing_launch_paid_promotion_refund_closure (contract_id,"
                      + " office_id, subscription_id, first_invoice_id, refund_request_id,"
                      + " reason_code, basis) VALUES (?, ?, ?, ?, ?, 'REFUND_FULL_FIRST_PAYMENT',"
                      + " ?)",
                  contract,
                  office.officeId(),
                  office.subscriptionId(),
                  invoiceId,
                  refundId,
                  basis),
          "23514",
          basis.equals("OWNER_REFUND_REQUEST") ? "single full withdrawal refund" : "internal test");
    }
  }

  @Test
  void aFullRefundOnAnInternalTestOfficeClosesTheSubscriptionWhateverTheReasonWas()
      throws Exception {
    Owner office = paidOffice();
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'CLASSIFY', ?, '시험')",
        office.officeId(),
        new BillingFixtures(jdbcTemplate).creatorOperator());
    long refundId =
        requestRefund(office, firstInvoiceId(office), RefundReasonCode.INCORRECT_CHARGE);
    approveRefund(refundId, null, null);
    executeRefund(refundId);

    assertThat(subscriptionStatus(office.subscriptionId())).isEqualTo("ENDED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT basis FROM billing_launch_paid_promotion_refund_closure"
                    + " WHERE office_id = ?",
                String.class,
                office.officeId()))
        .isEqualTo("INTERNAL_TEST_OFFICE");
    assertThat(endNotices(office)).isEqualTo(1L);
  }

  @Test
  void theRefundReasonListOffersTheSevenCustomerChoices() throws Exception {
    Owner office = office();
    mockMvc
        .perform(get("/api/refund-request-reasons").cookie(office.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reasons.length()").value(7))
        .andExpect(jsonPath("$.reasons[0].code").value("WITHDRAWAL_REQUEST"))
        .andExpect(jsonPath("$.reasons[1].code").value("LEGAL_WITHDRAWAL"))
        .andExpect(jsonPath("$.reasons[2].code").value("FIRST_PAYMENT_FULL_REFUND"));
  }

  @Test
  void theClosureRecordIsDurableAndOnlyAcceptsAFullyRefundedFirstPayment() throws Exception {
    Owner office = paidOffice();
    long invoiceId = firstInvoiceId(office);
    UUID contract =
        jdbcTemplate.queryForObject(
            "SELECT contract_id FROM billing_launch_paid_promotion_benefit WHERE office_id = ?",
            UUID.class,
            office.officeId());
    long refundId = requestRefund(office, invoiceId, RefundReasonCode.WITHDRAWAL_REQUEST);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "INSERT INTO billing_launch_paid_promotion_refund_closure (contract_id, office_id,"
                    + " subscription_id, first_invoice_id, refund_request_id, reason_code, basis)"
                    + " VALUES (?, ?, ?, ?, ?, 'REFUND_FULL_FIRST_PAYMENT',"
                    + " 'OWNER_REFUND_REQUEST')",
                contract,
                office.officeId(),
                office.subscriptionId(),
                invoiceId,
                refundId),
        "23514",
        "fully refunded first payment");
    approveRefund(refundId, null, null);
    executeRefund(refundId);
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE billing_launch_paid_promotion_refund_closure SET closed_at = now()"),
        "55000",
        "durable");
    assertPostgresRejects(
        () -> jdbcTemplate.update("DELETE FROM billing_launch_paid_promotion_refund_closure"),
        "55000",
        "durable");
  }

  @Test
  void aCardWithUnknownProvenanceIsNeverReadyAndIsNotCharged() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    // 출처 기록 전에 등록된 옛 키를 재현한다. 새 키는 DB가 출처 없이 저장하지 못하게 막는다.
    jdbcTemplate.execute("ALTER TABLE billing_customer DISABLE TRIGGER USER");
    try {
      jdbcTemplate.update(
          "UPDATE billing_customer SET billing_key_pg_environment = 'UNKNOWN',"
              + " billing_key_pg_merchant_id = NULL, billing_key_pg_credential_ref = NULL"
              + " WHERE office_id = ?",
          office.officeId());
    } finally {
      jdbcTemplate.execute("ALTER TABLE billing_customer ENABLE TRIGGER USER");
    }

    PromotionStatus status = promotions.status(office.principal(), null);
    assertThat(status.cardReady()).isFalse();
    assertThat(status.state()).isEqualTo(State.CARD_REQUIRED);
    LaunchPaidPromotionService production = service(true, true);
    PromotionStatus productionStatus =
        transactionTemplate.execute(tx -> production.status(office.principal(), null));
    assertThat(productionStatus.state()).isEqualTo(State.CARD_REQUIRED);
    assertThatThrownBy(() -> firstPayment(office.principal()))
        .isInstanceOf(BusinessException.class);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void anUnrecordedBenefitAfterApprovalIsAlertedAndReprocessedByReconciliation() throws Exception {
    seedPolicy(
        databaseNow().minus(1, ChronoUnit.DAYS), Instant.parse("2029-01-01T00:00:00Z"), null);
    publishPrices();
    Owner office = office();
    contractAndConsent(office, PlanCode.PRO);
    jdbcTemplate.execute(
        """
        CREATE FUNCTION test_fail_launch_paid_benefit() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'test benefit failure';
        END;
        $$
        """);
    long invoiceId;
    try {
      jdbcTemplate.execute(
          "CREATE TRIGGER test_fail_launch_paid_benefit BEFORE INSERT ON"
              + " billing_launch_paid_promotion_benefit FOR EACH ROW EXECUTE FUNCTION"
              + " test_fail_launch_paid_benefit()");
      assertThatThrownBy(() -> firstPayment(office.principal())).isNotNull();
      invoiceId = jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
      assertThat(paymentGateway.charges()).hasSize(1);
      assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
      assertThat(
              count(
                  "SELECT count(*) FROM billing_invoice WHERE id = ? AND status = 'PROCESSING'",
                  invoiceId))
          .isEqualTo(1);
      assertThat(
              count(
                  "SELECT count(*) FROM billing_launch_paid_promotion_benefit_failure"
                      + " WHERE invoice_id = ? AND office_id = ?",
                  invoiceId,
                  office.officeId()))
          .isEqualTo(1);
      reconciliationAlerts.scan(Instant.now());
      assertThat(
              count(
                  "SELECT count(*) FROM incident_log WHERE title = ? AND status = 'DETECTED'",
                  "[대사경보] LAUNCH_PAID_BENEFIT_UNRECORDED:invoice:" + invoiceId))
          .isEqualTo(1);
    } finally {
      jdbcTemplate.execute(
          "DROP TRIGGER IF EXISTS test_fail_launch_paid_benefit"
              + " ON billing_launch_paid_promotion_benefit");
      jdbcTemplate.execute("DROP FUNCTION IF EXISTS test_fail_launch_paid_benefit()");
    }

    // 원인이 사라지면 기존 처리 중 복구와 결제 결과 확인이 같은 승인을 다시 반영해 혜택을 기록한다.
    assertThat(chargeService.recoverStaleProcessing(Instant.now().plus(16, ChronoUnit.MINUTES)))
        .isEqualTo(1);
    paymentGateway.resolve(paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '5 minutes'");
    assertThat(chargeService.reconcile(invoiceId)).isPresent();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE first_invoice_id"
                    + " = ?",
                invoiceId))
        .isEqualTo(1);
    assertThat(promotions.status(office.principal(), null).state()).isEqualTo(State.PAID_PERIOD);
    reconciliationAlerts.scan(Instant.now());
    assertThat(
            count(
                "SELECT count(*) FROM incident_log WHERE title = ? AND status = 'RECOVERED'",
                "[대사경보] LAUNCH_PAID_BENEFIT_UNRECORDED:invoice:" + invoiceId))
        .isEqualTo(1);

    // 무료 기간과 겹치는 구독 청구서는 DB가 거부한다.
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_invoice
                    (office_id, invoice_kind, subscription_id, billing_period_start,
                     billing_period_end, amount, member_count_snapshot, unit_price_snapshot,
                     vat_included_amount, price_version, consent_version, consent_amount_limit,
                     consented_at, purchase_consent_id, status, due_at, supply_amount,
                     vat_amount, vat_rate_bp_snapshot, supplier_info_version)
                SELECT office_id, invoice_kind, subscription_id, billing_period_end,
                       billing_period_end + interval '1 month', amount, member_count_snapshot,
                       unit_price_snapshot, vat_included_amount, price_version, consent_version,
                       consent_amount_limit, consented_at, purchase_consent_id, 'UNBILLED',
                       billing_period_end, supply_amount, vat_amount, vat_rate_bp_snapshot,
                       supplier_info_version
                  FROM billing_invoice WHERE id = ?
                """,
                invoiceId),
        "23514",
        "free period cannot be invoiced");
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
    return policyBody(action, effective, starts, ends, evidence, null);
  }

  private String policyBody(
      String action,
      Instant effective,
      Instant starts,
      Instant ends,
      String evidence,
      Instant firstPaymentDeadline) {
    return """
    {"programCode":"%s","action":"%s","effectiveAt":"%s","applicationStartsAt":"%s",
     "applicationEndsAt":"%s","firstPaymentDiscountPercent":50,"freeMonthsAfterFirstPayment":3,
     "eligiblePlanCodes":["PERSONAL","PRO","BUSINESS"],"capacity":null,
     "firstPaymentDeadlineAt":%s,"excludeSpecialTargets":true,"publicVisible":true,
     "publicTitle":"출시 유료 혜택","publicDescription":"첫 달 반값","internalDescription":"연장 시험",
     "evidenceReference":"%s"}
    """
        .formatted(
            PROGRAM,
            action,
            effective,
            starts,
            ends,
            firstPaymentDeadline == null ? "null" : "\"" + firstPaymentDeadline + "\"",
            evidence);
  }

  private Instant contractDeadline(UUID contractId) {
    return jdbcTemplate
        .queryForObject(
            "SELECT billing_launch_paid_promotion_first_payment_deadline(?)",
            Timestamp.class,
            contractId)
        .toInstant();
  }

  private LaunchPaidPromotionService service(boolean enabled, boolean requireLiveCard) {
    return service(enabled, requireLiveCard, List.of());
  }

  private PromotionStatus txContract(
      LaunchPaidPromotionService target,
      StaffPrincipal principal,
      ContractRequest request,
      String key) {
    return transactionTemplate.execute(tx -> target.contract(principal, request, key));
  }

  private PromotionStatus txConsent(
      LaunchPaidPromotionService target,
      StaffPrincipal principal,
      ConsentRequest request,
      String key) {
    return transactionTemplate.execute(tx -> target.consent(principal, request, key));
  }

  private LaunchPaidPromotionService serviceWithStatementVersion(String statementVersion) {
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
        consentWithdrawals,
        true,
        false,
        List.of(),
        statementVersion,
        true);
  }

  private LaunchPaidPromotionService service(
      boolean enabled, boolean requireLiveCard, List<Long> testOfficeIds) {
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
        consentWithdrawals,
        enabled,
        requireLiveCard,
        testOfficeIds);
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
    return contractRequest(offer, null);
  }

  private static ContractRequest contractRequest(Offer offer, Boolean refundTermsAcknowledged) {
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
        refundTermsAcknowledged);
  }

  private static ConsentRequest consentRequest(PromotionStatus status) {
    return consentRequest(status, null);
  }

  private static ConsentRequest consentRequest(
      PromotionStatus status, Boolean refundTermsAcknowledged) {
    return new ConsentRequest(
        status.contract().contractId(),
        status.consent().termsVersion(),
        status.contract().monthlyAmountWon(),
        status.contract().firstPaymentAmountWon(),
        status.consent().statementHash(),
        true,
        refundTermsAcknowledged,
        status.consent().cardRegisteredAt());
  }

  private long seedPolicy(Instant startsAt, Instant endsAt, Integer capacity) {
    return seedPolicy(startsAt, endsAt, capacity, null);
  }

  private long seedPolicy(
      Instant startsAt, Instant endsAt, Integer capacity, Instant firstPaymentDeadlineAt) {
    return seedPolicy(startsAt, endsAt, capacity, firstPaymentDeadlineAt, 3);
  }

  private long seedPolicy(
      Instant startsAt,
      Instant endsAt,
      Integer capacity,
      Instant firstPaymentDeadlineAt,
      int freeMonths) {
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision"
            + " DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      return jdbcTemplate.queryForObject(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment,
               eligible_plan_codes, capacity, first_payment_deadline_at, exclude_special_targets,
               public_visible, public_title, public_description, evidence_reference, proposed_at,
               approved_at)
          VALUES (?, 'SCHEDULE', now() - interval '2 days', ?, ?, 50, ?,
                  ARRAY['PERSONAL', 'PRO', 'BUSINESS'], ?, ?, true, true, '출시 유료 혜택',
                  '첫 달 반값, 이후 3개월 무료', ?, now(), now())
          RETURNING id
          """,
          Long.class,
          PROGRAM,
          Timestamp.from(startsAt),
          Timestamp.from(endsAt),
          freeMonths,
          capacity,
          firstPaymentDeadlineAt == null ? null : Timestamp.from(firstPaymentDeadlineAt),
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
    return office(databaseNow());
  }

  private Owner office(Instant prePaymentSince) {
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    recordVerifiedRegistration(owner, databaseNow().minusSeconds(5));
    long subscriptionId =
        new BillingFixtures(jdbcTemplate)
            .subscription(officeId)
            .status("PRE_PAYMENT")
            .prePaymentSince(prePaymentSince)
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

  private String subscriptionStatus(long subscriptionId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, subscriptionId);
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
