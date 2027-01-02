package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.OfficeWriteRestrictionJudge;
import com.sairo.be.domain.billing.dto.request.ConfirmedRetryRequest;
import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.dto.request.RefundRequestCreateRequest;
import com.sairo.be.domain.billing.dto.response.SubscriptionCurrentResponse.ReapprovalRestart;
import com.sairo.be.domain.billing.entity.RefundReasonCode;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.AuthSuspensionService;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingContextService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingReconciliationService;
import com.sairo.be.domain.billing.service.ConsentWithdrawals;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.domain.billing.service.FlatRateContractService;
import com.sairo.be.domain.billing.service.FlatRateContractService.ConfirmRequest;
import com.sairo.be.domain.billing.service.FlatRateContractService.Contract;
import com.sairo.be.domain.billing.service.FlatRateContractService.ContractStatus;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.Conversion;
import com.sairo.be.domain.billing.service.FlatRateQuoteService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.AcceptRequest;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.Quote;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.QuoteRequest;
import com.sairo.be.domain.billing.service.GeneralFirstPaidAccess.GeneralFirstPaid;
import com.sairo.be.domain.billing.service.GeneralFirstPaidAccess.NextAction;
import com.sairo.be.domain.billing.service.GeneralFirstPaidAccess.Reason;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.Acknowledgement;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionSchedule;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.WithdrawRequest;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.LaunchPromotionPolicy;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.PlanNoticeJobService;
import com.sairo.be.domain.billing.service.PriceScheduleActivationService;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.billing.service.RefundProcessingService;
import com.sairo.be.domain.billing.service.RefundProcessingService.ReviewCommand;
import com.sairo.be.domain.billing.service.RefundRequestService;
import com.sairo.be.domain.billing.service.RefundSubscriptionEndService;
import com.sairo.be.domain.billing.service.ResubscriptionAccess;
import com.sairo.be.domain.billing.service.SubscriptionAllocationService;
import com.sairo.be.domain.billing.service.SubscriptionAllocationService.VerificationFacts;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.ReconciliationResolveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeReapproveRequest;
import com.sairo.be.domain.ops.dto.request.OpsOfficeRevokeRequest;
import com.sairo.be.domain.ops.service.OfficeRevocationService;
import com.sairo.be.domain.ops.service.OpsBillingService;
import com.sairo.be.domain.ops.service.OpsLaunchPromotionTargetService;
import com.sairo.be.domain.ops.service.OpsTrialPriceService;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PaymentSendLock;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
@Import(StandardPriceFirstPaymentIntegrationTest.OffsetClockConfig.class)
class StandardPriceFirstPaymentIntegrationTest extends OpsConsoleTestBase {

  private static final String CONTRACT = "/api/subscriptions/flat-rate-contract";
  private static final String UNRESOLVED_ENTRY_IDS =
      "SELECT id FROM billing_reconciliation_entry WHERE status IN ('PG_ONLY', 'VERIFYING')"
          + " AND resolved_at IS NULL";
  private static final String UNRESOLVED_ENTRIES =
      "SELECT count(*) FROM (" + UNRESOLVED_ENTRY_IDS + ") unresolved";
  private static final Instant CUTOFF = Instant.parse("2027-01-01T00:00:00+09:00");
  private static final Instant JANUARY_OFFER = Instant.parse("2027-01-04T00:00:00+09:00");
  private static final Instant FEBRUARY = Instant.parse("2027-02-01T00:00:00+09:00");
  private static final Instant JOINED_AT = Instant.parse("2026-12-30T10:00:00+09:00");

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
  }

  static final class BoundaryClock extends Clock {
    private final OffsetClock running = new OffsetClock();
    private volatile Instant pinned;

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
      Instant fixed = pinned;
      return fixed == null ? running.instant() : fixed;
    }

    void pin(Instant target) {
      pinned = target;
    }

    void runFrom(Instant target) {
      running.advanceTo(target);
      pinned = null;
    }
  }

  @TestConfiguration
  static class OffsetClockConfig {
    @Bean
    @Primary
    BoundaryClock boundaryClock() {
      return new BoundaryClock();
    }
  }

  @Autowired private BoundaryClock clock;
  @Autowired private FlatRateQuoteService quotes;
  @Autowired private FlatRateContractService contracts;
  @Autowired private FlatRatePaidConversionService conversions;
  @Autowired private LaunchPaidPromotionService promotions;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private ResubscriptionAccess resubscriptions;
  @Autowired private BillingChargeService chargeService;
  @Autowired private BillingJobService billingJob;
  @Autowired private PlanNoticeJobService planNotices;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private SubscriptionRepository subscriptionRepository;
  @Autowired private ConsentWithdrawals consentWithdrawals;
  @Autowired private SubscriptionCurrentService subscriptionCurrent;
  @Autowired private SubscriptionAllocationService allocations;
  @Autowired private PriceScheduleActivationService trialActivation;
  @Autowired private OpsTrialPriceService trialEvents;
  @Autowired private OperatorStepUpState operatorStepUp;
  @Autowired private Environment environment;
  @Autowired private ObjectMapper objectMapper;
  @Autowired private LaunchPromotionEnrollmentService enrollments;
  @Autowired private OpsLaunchPromotionTargetService targets;
  @Autowired private JdbcClient jdbcClient;
  @MockitoSpyBean private StubPaymentGateway paymentGateway;
  @Autowired private PaymentSendLock paymentSendLock;
  @MockitoSpyBean private AdvisoryLock advisoryLock;
  @Autowired private BillingReconciliationService reconciliation;
  @Autowired private ReconciliationAlertService reconciliationAlerts;
  @Autowired private SystemJobRunService jobRuns;
  @Autowired private PaymentGatewayRouter paymentGatewayRouter;
  @Autowired private OpsBillingService opsBilling;
  @Autowired private AuthSuspensionService suspensions;
  @Autowired private BillingContextService billingContext;
  @Autowired private OfficeRevocationService revocations;
  @Autowired private RefundRequestService refundRequests;
  @Autowired private RefundProcessingService refundProcessing;
  @Autowired private RefundSubscriptionEndService refundEnds;
  @Autowired private LiveChargingGuard guard;
  @Autowired private AccessContextService accessContext;
  @Autowired private OfficeWriteRestrictionJudge writeRestriction;
  @Autowired private TransactionTemplate transactionTemplate;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  private final List<CompletableFuture<Void>> holders = new CopyOnWriteArrayList<>();
  private final Object[] originalGuard = new Object[4];
  private Object originalConversionEnabled;
  private long operatorId;

  @DynamicPropertySource
  static void publishOffer(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-offer-published", () -> true);
    properties.add("sairo.billing.legacy-purchase-enabled", () -> false);
  }

  @BeforeEach
  void productionLikeGuardAndPolicies() {
    originalConversionEnabled = ReflectionTestUtils.getField(conversions, "enabled");
    originalGuard[0] = ReflectionTestUtils.getField(guard, "liveKey");
    originalGuard[1] = ReflectionTestUtils.getField(guard, "billingProperties");
    originalGuard[2] = ReflectionTestUtils.getField(guard, "testOfficeIds");
    originalGuard[3] = ReflectionTestUtils.getField(guard, "publicLiveBillingEnabled");
    ReflectionTestUtils.setField(guard, "liveKey", true);
    ReflectionTestUtils.setField(
        guard,
        "billingProperties",
        new BillingProperties(1000, Duration.ofMinutes(15), true, "", "", List.of()));
    ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of());
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", false);
    paymentGateway.reset();
    operatorId = operator("Opening operator", OperatorRole.BILLING).id();
    new BillingFixtures(jdbcTemplate).purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    seedPaidPromotion(Instant.parse("2026-12-07T00:00:00+09:00"), CUTOFF, 3);
    clock.runFrom(CUTOFF.plusSeconds(60));
  }

  @AfterEach
  void restore() {
    settlement(false);
    reissue(false);
    ReflectionTestUtils.setField(opsBilling, "heldOrderReleaseEnabled", true);
    ReflectionTestUtils.setField(guard, "liveKey", originalGuard[0]);
    ReflectionTestUtils.setField(guard, "billingProperties", originalGuard[1]);
    ReflectionTestUtils.setField(guard, "testOfficeIds", originalGuard[2]);
    ReflectionTestUtils.setField(guard, "publicLiveBillingEnabled", originalGuard[3]);
    ReflectionTestUtils.setField(conversions, "enabled", originalConversionEnabled);
    ReflectionTestUtils.setField(resubscriptions, "officeIds", Set.of());
    ReflectionTestUtils.setField(refundEnds, "enabled", false);
    clock.runFrom(Instant.now());
    paymentGateway.reset();
  }

  @Test
  void newOfficePaysTheRegularPriceAfterTheCutoffWithOnlyItsOwnOpening() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    Cookie session =
        sessions.cookie(sessions.createMemberSession(principal, clock.instant(), Instant.now()));

    mockMvc
        .perform(get(CONTRACT).cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(jsonPath("$.generalFirstPaid.available").value(true))
        .andExpect(jsonPath("$.generalFirstPaid.firstPaymentReady").value(false))
        .andExpect(jsonPath("$.generalFirstPaid.reason").value("QUOTE_REQUIRED"))
        .andExpect(jsonPath("$.generalFirstPaid.nextAction").value("CREATE_QUOTE"));

    Quote quote = acceptedQuote(principal);
    assertThat(quote.acceptanceEnabled()).isTrue();
    assertThat(quote.totalAmountWon()).isEqualTo(39_000);
    ContractStatus offered = contracts.status(principal, quote.quoteId());
    assertOverview(offered.generalFirstPaid(), true, Reason.CONTRACT_REQUIRED);
    assertThat(offered.offer().statementVersion()).isEqualTo("FLAT_RATE_CONTRACT_V2");
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();

    Contract contract = contracts.confirm(principal, confirmation(offered), "standard-contract");
    assertThat(
            contracts.confirm(principal, confirmation(offered), "standard-contract").contractId())
        .isEqualTo(contract.contractId());
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(contract.firstChargeEligibleAt()).isNotNull();
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_enrollment WHERE office_id = ?"
                    + " AND status = 'INELIGIBLE' AND offer = 'NONE' AND free_months = 0",
                office.id()))
        .isEqualTo(1);
    assertOverview(overview(principal), true, Reason.CARD_REQUIRED);
    assertThatThrownBy(() -> pay(principal)).isInstanceOf(BusinessException.class);

    registerCard(office);
    assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
    assertThatThrownBy(() -> pay(principal)).isInstanceOf(BusinessException.class);
    assertThat(paymentGateway.charges()).isEmpty();

    Conversion ready = conversions.status(principal);
    assertThat(ready.statementVersion()).isEqualTo("FLAT_RATE_PAID_CONVERSION_V2");
    conversions.consent(principal, consent(ready), "standard-consent");
    conversions.consent(principal, consent(ready), "standard-consent");
    GeneralFirstPaid payable = overview(principal);
    assertThat(payable).isEqualTo(new GeneralFirstPaid(true, true, null, NextAction.PAY));

    billingJob.runFirstCharges(clock.instant());
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");

    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(paymentGateway.charges().getFirst().amount()).isEqualTo(39_000);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertOverview(overview(principal), false, Reason.ALREADY_PAID);
    assertBusiness(() -> pay(principal), ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.charges()).hasSize(1);

    Instant periodEnd = currentPeriodEnd(office);
    clock.runFrom(periodEnd.plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'PAID'")).isEqualTo(2);

    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.quoteAcceptanceEnabled").value(false));
  }

  @Test
  void anOfficeApprovedOnNewYearsDayPaysTheRegularPriceUnderTheProductionSwitches() {
    assertThat(
            List.of(
                "flat-rate-quote-acceptance-enabled",
                "flat-rate-contract-confirmation-enabled",
                "flat-rate-general-first-paid-enabled",
                "launch-paid-promotion-enabled",
                "launch-promotion-enabled",
                "launch-trial-entitlement-enabled",
                "public-live-billing-enabled"))
        .allSatisfy(
            name ->
                assertThat(environment.getProperty("sairo.billing." + name, Boolean.class))
                    .as(name)
                    .isFalse());
    ReflectionTestUtils.setField(conversions, "enabled", true);
    publishPrices();
    pauseGeneralWindow();
    generalTrialsAsInProduction();
    Instant approvedAt = CUTOFF.plus(Duration.ofHours(10));
    clock.runFrom(approvedAt.plusSeconds(60));
    Office office = approvedThroughAllocation(approvedAt);
    Office unopened = approvedThroughAllocation(approvedAt);
    open(office);
    StaffPrincipal principal = office.principal();
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();

    Quote quote = quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null);
    close(office);
    assertNotOpened(() -> quotes.accept(principal, quote.quoteId(), acceptance(quote)));
    open(office);
    quotes.accept(principal, quote.quoteId(), acceptance(quote));

    ConfirmRequest confirmation = confirmation(contracts.status(principal, quote.quoteId()));
    close(office);
    assertNotOpened(() -> contracts.confirm(principal, confirmation, null));
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();
    open(office);
    contracts.confirm(principal, confirmation, null);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_enrollment WHERE office_id = ?"
                    + " AND status = 'INELIGIBLE' AND offer = 'NONE'",
                office.id()))
        .isEqualTo(1);

    registerCard(office);
    FlatRatePaidConversionService.ConsentRequest consent = consent(conversions.status(principal));
    close(office);
    assertNotOpened(() -> conversions.consent(principal, consent, null));
    open(office);
    conversions.consent(principal, consent, null);

    close(office);
    assertBusiness(() -> pay(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
    open(office);
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");

    assertOverview(overview(unopened.principal()), false, Reason.OFFICE_NOT_OPENED);
    Quote refused = quotes.create(unopened.principal(), new QuoteRequest(PlanCode.PERSONAL), null);
    assertNotOpened(
        () -> quotes.accept(unopened.principal(), refused.quoteId(), acceptance(refused)));
    assertNotOpened(() -> contracts.confirm(unopened.principal(), unsupported(refused), null));
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?",
                unopened.id()))
        .isZero();
    assertThat(subscriptionStatus(unopened)).isEqualTo("PRE_PAYMENT");
  }

  private static void assertNotOpened(ThrowingCallable operation) {
    assertRefused(operation, ErrorCode.FEATURE_NOT_OPEN, Reason.OFFICE_NOT_OPENED);
  }

  private void generalTrialsAsInProduction() {
    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    Instant february = Instant.parse("2027-02-01T00:00:00+09:00");
    Instant march = Instant.parse("2027-03-02T00:00:00+09:00");
    fixtures.trialEvent(
        "GENERAL",
        "DURATION",
        Instant.parse("2026-11-30T00:00:00+09:00"),
        Instant.parse("2026-12-09T00:00:00+09:00"),
        null,
        "ENDED");
    fixtures.trialEvent(
        "GENERAL",
        "DURATION",
        Instant.parse("2026-12-22T00:00:00+09:00"),
        february,
        null,
        "REVIEW");
    fixtures.trialEvent(
        "GENERAL",
        "FIXED_END",
        february,
        march,
        Instant.parse("2027-04-01T00:00:00+09:00"),
        "SCHEDULED");
  }

  private Office approvedThroughAllocation(Instant approvedAt) {
    TestData.Staff owner = verifiedStaff(OfficeMembershipRole.OWNER);
    long officeId = approvedRegistration(owner, approvedAt);
    long subscriptionId =
        allocations
            .allocateOnVerification(
                new VerificationFacts(officeId, approvedAt, approvedAt, approvedAt))
            .getId();
    return new Office(owner, officeId, subscriptionId);
  }

  @Test
  void anUnopenedOfficeGetsAnExactReasonAndResumesWhenItIsOpened() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office opened = office();
    Office closed = office();
    open(opened);
    StaffPrincipal principal = closed.principal();

    ContractStatus before = contracts.status(principal, null);
    assertThat(before.enabled()).isFalse();
    assertOverview(before.generalFirstPaid(), false, Reason.OFFICE_NOT_OPENED);
    assertThat(before.generalFirstPaid().nextAction()).isEqualTo(NextAction.WAIT_FOR_OPENING);
    Quote quote = quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null);
    assertThat(quote.acceptanceEnabled()).isFalse();
    assertRefused(
        () -> quotes.accept(principal, quote.quoteId(), acceptance(quote)),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);

    open(closed);
    quotes.accept(principal, quote.quoteId(), acceptance(quote));
    contracts.confirm(principal, confirmation(contracts.status(principal, quote.quoteId())), null);
    registerCard(closed);
    Conversion ready = conversions.status(principal);

    close(closed);
    assertOverview(overview(principal), false, Reason.OFFICE_NOT_OPENED);
    assertThat(conversions.status(principal).unavailableReason()).isEqualTo("OFFICE_NOT_OPENED");
    assertRefused(
        () -> conversions.consent(principal, consent(ready), null),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);

    open(closed);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    close(closed);
    assertBusiness(() -> pay(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();

    open(closed);
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(1);

    close(closed);
    transactionTemplate.executeWithoutResult(
        tx ->
            consentWithdrawals.record(
                subscriptionRepository.findById(closed.subscriptionId()).orElseThrow(),
                clock.instant()));
    Conversion again = conversions.status(principal);
    assertThat(again.statementVersion()).isEqualTo("FLAT_RATE_PAID_RECONSENT_V2");
    assertThat(again.state()).isEqualTo(FlatRatePaidConversionService.State.NOT_AVAILABLE);
    assertThat(again.unavailableReason()).isEqualTo("OFFICE_NOT_OPENED");
    assertRefused(
        () -> conversions.consent(principal, consent(again), null),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);

    open(closed);
    assertThat(conversions.consent(principal, consent(conversions.status(principal)), null).state())
        .isEqualTo(FlatRatePaidConversionService.State.PAID);
    close(closed);
    assertThat(conversions.status(principal).state())
        .isEqualTo(FlatRatePaidConversionService.State.PAID);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void aCloseCommittedDuringTheRequestLeavesNoAcceptanceContractOrConsent() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    StaffPrincipal principal = office.principal();
    Quote quote = quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null);

    open(office);
    assertRefused(
        () ->
            whileClosing(
                office, () -> quotes.accept(principal, quote.quoteId(), acceptance(quote))),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_quote WHERE accepted_at IS NOT NULL"))
        .isZero();

    open(office);
    quotes.accept(principal, quote.quoteId(), acceptance(quote));
    assertThat(enrollments.recordWithoutBenefit(office.id())).isTrue();
    ConfirmRequest confirmation = confirmation(contracts.status(principal, quote.quoteId()));
    assertRefused(
        () -> whileClosing(office, () -> contracts.confirm(principal, confirmation, null)),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();

    open(office);
    contracts.confirm(principal, confirmation, null);
    registerCard(office);
    FlatRatePaidConversionService.ConsentRequest consent = consent(conversions.status(principal));
    assertRefused(
        () -> whileClosing(office, () -> conversions.consent(principal, consent, null)),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    assertThat(count("SELECT count(*) FROM subscription_purchase_consent")).isZero();

    open(office);
    conversions.consent(principal, consent, null);
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  @Test
  void aCloseWaitsForARunningRequestAndThenStopsTheNextStep() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    Quote quote = quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null);

    closesOnlyAfter(office, () -> quotes.accept(principal, quote.quoteId(), acceptance(quote)));
    assertRefused(
        () -> contracts.confirm(principal, unsupported(quote), null),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);

    open(office);
    ConfirmRequest confirmation = confirmation(contracts.status(principal, quote.quoteId()));
    closesOnlyAfter(office, () -> contracts.confirm(principal, confirmation, null));
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertOverview(overview(principal), false, Reason.OFFICE_NOT_OPENED);

    open(office);
    registerCard(office);
    FlatRatePaidConversionService.ConsentRequest consent = consent(conversions.status(principal));
    closesOnlyAfter(office, () -> conversions.consent(principal, consent, null));
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
    assertBusiness(() -> pay(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void aCloseAfterTheInvoiceStopsTheFirstChargeOfAnEnvironmentAllowedOffice() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of(office.id()));
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    assertRefused(
        () -> whileClosing(office, () -> paid(principal)),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.OFFICE_NOT_OPENED);
    assertInvoicedWithoutAnyCharge(office);

    open(office);
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  @Test
  void aCloseAfterThePromotionInvoiceStopsTheFirstChargeOfAnEnvironmentAllowedOffice()
      throws Exception {
    Office office = promotionConsentedBeforeMidnight();
    ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of(office.id()));
    StaffPrincipal principal = office.principal();

    assertBusiness(
        () -> whileClosing(office, () -> paidPromotion(principal)), ErrorCode.FEATURE_NOT_OPEN);
    assertInvoicedWithoutAnyCharge(office);

    open(office);
    payPromotion(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(19_500L, c -> c.amount());
  }

  @Test
  void termsThatNeedANewConsentAfterTheInvoiceStopTheFirstCharge() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    assertBusiness(
        () ->
            whileHolding(
                openingLock(office),
                () -> hold(openingLock(office)),
                () -> paid(principal),
                () ->
                    new BillingFixtures(jdbcTemplate)
                        .purchaseTermsRevision(
                            "v-reconsent", clock.instant().minusSeconds(5), true)),
        ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertInvoicedWithoutAnyCharge(office);

    conversions.consent(principal, consent(conversions.status(principal)), null);
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  private enum Change {
    NONE,
    CLOSE,
    CLASSIFY
  }

  @ParameterizedTest
  @CsvSource({
    "false,NONE,false",
    "false,CLOSE,false",
    "false,CLOSE,true",
    "false,CLASSIFY,false",
    "true,NONE,false",
    "true,CLOSE,false",
    "true,CLOSE,true",
    "true,CLASSIFY,false"
  })
  void aFirstPaymentIsSentOnlyWhenItIsStillAllowedAfterTheFinalCheckWaited(
      boolean promotion, Change change, boolean allowedByEnvironment) {
    Office office = promotion ? promotionConsentedBeforeMidnight() : readyToPay();
    if (allowedByEnvironment) {
      ReflectionTestUtils.setField(guard, "testOfficeIds", Set.of(office.id()));
    }
    StaffPrincipal principal = office.principal();
    long amount = promotion ? 19_500 : 39_000;
    AtomicBoolean waited = whileTheFinalCheckWaits(office, change);

    boolean refused = change == Change.CLOSE || (!promotion && change == Change.CLASSIFY);
    if (refused) {
      if (!promotion && (allowedByEnvironment || change == Change.CLASSIFY)) {
        assertRefused(
            () -> pay(principal, amount),
            ErrorCode.FEATURE_NOT_OPEN,
            change == Change.CLOSE ? Reason.OFFICE_NOT_OPENED : Reason.INTERNAL_TEST_OFFICE);
      } else {
        assertBusiness(() -> pay(principal, amount), ErrorCode.FEATURE_NOT_OPEN);
      }
      assertThat(waited).isTrue();
      assertThat(paymentGateway.charges()).isEmpty();
      assertThat(attemptResults()).containsExactly("FAILED:" + FailureCategories.NOT_SENT);
      assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'UNBILLED'"))
          .isEqualTo(1);
      assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
      assertThat(count(UNRESOLVED_ENTRIES)).isZero();
      undo(office, change);
    }
    pay(principal, amount);

    assertThat(waited).isTrue();
    assertThat(paymentGateway.charges()).singleElement().returns(amount, c -> c.amount());
    assertThat(attemptResults())
        .isEqualTo(
            refused
                ? List.of("FAILED:" + FailureCategories.NOT_SENT, "SUCCESS")
                : List.of("SUCCESS"));
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    holdersFinished();
  }

  @ParameterizedTest
  @CsvSource({
    "false,NONE",
    "false,CLOSE",
    "false,CLASSIFY",
    "true,NONE",
    "true,CLOSE",
    "true,CLASSIFY"
  })
  void anAutomaticChargeIsSentOnlyWhenItIsStillAllowedAfterTheFinalCheckWaited(
      boolean retry, Change change) {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    if (retry) {
      paymentGateway.respondWith(PaymentStatus.FAILED);
      billingJob.runRenewals(clock.instant());
      paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
      clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    }
    int sent = paymentGateway.charges().size();
    String status = subscriptionStatus(office);
    String retryAt = latestRetryAt();
    String notices = noticesTo(office);
    AtomicBoolean waited = whileTheFinalCheckWaits(office, change);

    runAutomatically(retry);

    assertThat(waited).isTrue();
    if (change != Change.NONE) {
      assertThat(paymentGateway.charges()).hasSize(sent);
      assertThat(attemptResults()).contains("FAILED:" + FailureCategories.NOT_SENT);
      assertThat(subscriptionStatus(office)).isEqualTo(status);
      assertThat(latestRetryAt()).isEqualTo(retryAt);
      assertThat(noticesTo(office)).isEqualTo(notices);
      assertThat(count(UNRESOLVED_ENTRIES)).isZero();
      billingJob.runDelinquency(clock.instant());
      assertThat(subscriptionStatus(office)).isEqualTo(status);
      undo(office, change);
      runAutomatically(retry);
    }
    runAutomatically(retry);
    assertThat(paymentGateway.charges()).hasSize(sent + 1);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    holdersFinished();
  }

  private void runAutomatically(boolean retry) {
    if (retry) {
      billingJob.runRetries(clock.instant());
    } else {
      billingJob.runRenewals(clock.instant());
    }
  }

  private String latestRetryAt() {
    return jdbcTemplate.queryForObject(
        "SELECT (SELECT next_retry_at::text FROM billing_invoice WHERE status = 'FAILED'"
            + " ORDER BY id DESC LIMIT 1)",
        String.class);
  }

  @Test
  void aPastDueOwnerPaysByHandThroughTheSameFinalCheck() {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(clock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    int sent = paymentGateway.charges().size();
    AtomicBoolean waited = whileTheFinalCheckWaits(office, Change.NONE);

    directPayment.retryPayment(office.principal());

    assertThat(waited).isTrue();
    assertThat(paymentGateway.charges()).hasSize(sent + 1);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    holdersFinished();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aCloseDuringTheWaitForTheCardTakesEffectOnlyAfterTheSend(boolean promotion) {
    Office office = promotion ? promotionConsentedBeforeMidnight() : readyToPay();
    String cardLock = "billing:customer:" + office.id();
    AtomicReference<CompletableFuture<Void>> closing = new AtomicReference<>();
    AtomicBoolean waited = new AtomicBoolean();
    doAnswer(
            call -> {
              if (attemptIsPrepared() && waited.compareAndSet(false, true)) {
                heldByAnother(
                    cardLock,
                    () -> {},
                    () -> {
                      closing.set(inAnotherThread(() -> close(office)));
                      awaitWaiterOrResult(openingLock(office), closing.get());
                      assertThat(closing.get()).isNotDone();
                    });
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockForTransaction(cardLock);

    pay(office.principal(), promotion ? 19_500 : 39_000);

    assertThat(waited).isTrue();
    holdersFinished();
    closing.get().join();
    assertThat(guard.officeAllowed(office.id())).isFalse();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(attemptResults()).containsExactly("SUCCESS");
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aFirstPaymentCheckedAfterMidnightIsPaidAgainAsOfTheNewDay(boolean promotion) {
    Office office = promotion ? promotionConsentedBeforeMidnight() : readyToPay();
    StaffPrincipal principal = office.principal();
    long amount = promotion ? 19_500 : 39_000;
    Instant midnight = promotion ? CUTOFF : CUTOFF.plus(Duration.ofDays(1));
    clock.runFrom(midnight.minusSeconds(30));
    AtomicBoolean changed =
        beforeTheFinalCheck(() -> clock.runFrom(midnight.plus(Duration.ofMillis(1))));

    assertBusiness(() -> pay(principal, amount), ErrorCode.QUOTE_SUPERSEDED);

    assertThat(changed).isTrue();
    assertThat(paymentGateway.charges()).isEmpty();
    pay(principal, amount);
    assertPaidOnceAsOf(office, midnight, 1);
    assertThat(paymentGateway.charges()).singleElement().returns(amount, c -> c.amount());
  }

  @Test
  void aPromotionPastItsFirstPaymentDeadlineAtTheFinalCheckIsRefusedLikeAnyLaterRequest() {
    Office office = promotionConsentedBeforeMidnight();
    AtomicBoolean changed =
        beforeTheFinalCheck(
            () -> {
              firstPaymentDeadline(Instant.now().minusSeconds(1));
            });

    assertBusiness(() -> payPromotion(office.principal()), ErrorCode.FEATURE_NOT_OPEN);

    assertThat(changed).isTrue();
    assertThat(attemptResults()).containsExactly("FAILED:" + FailureCategories.NOT_SENT);
    assertBusiness(() -> payPromotion(office.principal()), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aFirstPaymentThatReachesMidnightRightBeforeTheRequestIsNotSent(boolean promotion) {
    Office office = promotion ? promotionConsentedBeforeMidnight() : readyToPay();
    StaffPrincipal principal = office.principal();
    long amount = promotion ? 19_500 : 39_000;
    Instant midnight = promotion ? CUTOFF : CUTOFF.plus(Duration.ofDays(1));
    clock.runFrom(midnight.minusSeconds(10));
    rightBeforeTheRequest(() -> clock.runFrom(midnight.plus(Duration.ofMillis(1))));

    assertBusiness(() -> pay(principal, amount), ErrorCode.QUOTE_SUPERSEDED);

    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(attemptResults()).containsExactly("FAILED:" + FailureCategories.NOT_SENT);
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
    pay(principal, amount);
    assertPaidOnceAsOf(office, midnight, 1);
    assertThat(paymentGateway.charges()).singleElement().returns(amount, c -> c.amount());
  }

  @Test
  void aPromotionThatReachesItsDeadlineRightBeforeTheRequestIsNotSent() {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    Instant deadline = Instant.now().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS);
    firstPaymentDeadline(deadline);
    clock.runFrom(deadline.minusSeconds(10));
    rightBeforeTheRequest(() -> clock.runFrom(deadline));

    assertBusiness(() -> payPromotion(principal), ErrorCode.FEATURE_NOT_OPEN);

    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(attemptResults()).containsExactly("FAILED:" + FailureCategories.NOT_SENT);
    assertBusiness(() -> payPromotion(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(attemptResults())
        .containsExactly(
            "FAILED:" + FailureCategories.NOT_SENT, "FAILED:" + FailureCategories.NOT_SENT);
    verify(paymentGateway).charge(any(), any());
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
  }

  @Test
  void anUnsentInvoiceOlderThanAMinuteAtTheFinalCheckIsIssuedAgain() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    Instant issued = clock.instant();
    beforeTheFinalCheck(() -> clock.runFrom(issued.plusSeconds(40)));
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    clock.runFrom(issued.plusSeconds(50));
    AtomicBoolean waited = beforeTheFinalCheck(() -> clock.runFrom(issued.plusSeconds(70)));

    assertBusiness(() -> pay(principal), ErrorCode.QUOTE_SUPERSEDED);

    assertThat(waited).isTrue();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    pay(principal);
    assertPaidOnceAsOf(office, issued.plusSeconds(70), 2);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  private void rightBeforeTheRequest(Runnable change) {
    doAnswer(
            call -> {
              change.run();
              return call.callRealMethod();
            })
        .doCallRealMethod()
        .when(paymentGateway)
        .charge(any(), any());
  }

  private void firstPaymentDeadline(Instant deadline) {
    firstPaymentDeadline("billing_launch_paid_promotion_policy_revision", "", deadline);
    firstPaymentDeadline("billing_flat_rate_contract", "promotion_", deadline);
  }

  private void firstPaymentDeadline(String table, String prefix, Instant deadline) {
    withoutTrigger(
        table,
        "USER",
        () ->
            jdbcTemplate.update(
                "UPDATE " + table + " SET " + prefix + "first_payment_deadline_at = ?",
                Timestamp.from(deadline)));
  }

  private boolean attemptIsPrepared() {
    return count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'PROCESSING'") == 1;
  }

  private AtomicBoolean beforeTheFinalCheck(Runnable change) {
    AtomicBoolean changed = new AtomicBoolean();
    doAnswer(
            call -> {
              if (attemptIsPrepared() && changed.compareAndSet(false, true)) {
                inAnotherThread(change).join();
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockForTransaction(startsWith("billing:subscription:"));
    return changed;
  }

  private AtomicBoolean whileTheFinalCheckWaits(Office office, Change change) {
    String lock =
        change == Change.CLASSIFY
            ? "billing:internal-test-office:" + office.id()
            : openingLock(office);
    AtomicBoolean waited = new AtomicBoolean();
    doAnswer(
            call -> {
              if (attemptIsPrepared() && waited.compareAndSet(false, true)) {
                heldByAnother(
                    lock,
                    () -> {
                      if (change == Change.CLOSE) {
                        close(office);
                      } else if (change == Change.CLASSIFY) {
                        classify(office, "CLASSIFY");
                      }
                    },
                    () -> {});
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockSharedForTransaction(lock);
    return waited;
  }

  private void undo(Office office, Change change) {
    if (change == Change.CLOSE) {
      open(office);
    } else {
      classify(office, "RELEASE");
    }
  }

  private void holdersFinished() {
    assertThat(holders).isNotEmpty();
    holders.forEach(CompletableFuture::join);
  }

  private void heldByAnother(String lock, Runnable change, Runnable whileWaiting)
      throws InterruptedException {
    CountDownLatch held = new CountDownLatch(1);
    holders.add(
        inAnotherThread(
            () ->
                transactionTemplate.executeWithoutResult(
                    tx -> {
                      hold(lock);
                      change.run();
                      held.countDown();
                      awaitWaiterOrResult(lock, new CompletableFuture<>());
                      whileWaiting.run();
                    })));
    assertThat(held.await(20, TimeUnit.SECONDS)).isTrue();
  }

  private static CompletableFuture<Void> inAnotherThread(Runnable work) {
    return CompletableFuture.runAsync(work, task -> new Thread(task).start());
  }

  private void assertInvoicedWithoutAnyCharge(Office office) {
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'UNBILLED'"))
        .isEqualTo(1);
    assertNeverCharged(office);
  }

  private void assertNeverCharged(Office office) {
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aCardRegisteredDuringTheFirstChargeIsNeverChargedWithTheEarlierConsent(boolean invoiced)
      throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    if (invoiced) {
      assertBusiness(
          () ->
              whileHolding(
                  openingLock(office),
                  () -> hold(openingLock(office)),
                  () -> paid(principal),
                  () -> replaceCard(office)),
          ErrorCode.PAYMENT_METHOD_REQUIRED);
      assertInvoicedWithoutAnyCharge(office);
    } else {
      assertBusiness(
          () -> whileReplacingTheCard(office, () -> paid(principal)),
          ErrorCode.PAYMENT_METHOD_REQUIRED);
      assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
      assertNeverCharged(office);
    }

    assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    pay(principal);
    assertThat(paymentGateway.charges())
        .singleElement()
        .returns(39_000L, c -> c.amount())
        .returns("plain-billing-key-2", c -> c.billingKey());
  }

  @Test
  void aPromotionConsentNeverCoversACardRegisteredAfterIt() throws Exception {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();

    assertBusiness(
        () -> whileReplacingTheCard(office, () -> paidPromotion(principal)),
        ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertInvoicedWithoutAnyCharge(office);

    PromotionStatus replaced = promotions.status(principal, null);
    assertThat(replaced.state()).isEqualTo(LaunchPaidPromotionService.State.READY_FOR_CONSENT);
    assertBusiness(() -> payPromotion(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    promotions.consent(principal, promotionConsent(replaced), null);
    assertThat(promotions.status(principal, null).state())
        .isEqualTo(LaunchPaidPromotionService.State.READY_FOR_FIRST_PAYMENT);
    payPromotion(principal);
    assertThat(paymentGateway.charges())
        .singleElement()
        .returns(19_500L, c -> c.amount())
        .returns("plain-billing-key-2", c -> c.billingKey());
  }

  @ParameterizedTest
  @ValueSource(longs = {-30, 60})
  void aCardReplacedAroundMidnightKeepsThePromotionAfterANewConsentInTheNewYear(
      long replacedSecondsFromMidnight) {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.plusSeconds(replacedSecondsFromMidnight));
    replaceCard(office);

    clock.runFrom(CUTOFF.plusSeconds(120));
    assertBusiness(() -> payPromotion(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).isEmpty();
    PromotionStatus stale = promotions.status(principal, null);
    assertThat(stale.state()).isEqualTo(LaunchPaidPromotionService.State.READY_FOR_CONSENT);
    assertThat(stale.contract().firstPaymentAmountWon()).isEqualTo(19_500);
    promotions.consent(principal, promotionConsent(stale), null);
    payPromotion(principal);

    assertThat(paymentGateway.charges())
        .singleElement()
        .returns(19_500L, c -> c.amount())
        .returns("plain-billing-key-2", c -> c.billingKey());
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ?"
                    + " AND recorded_at >= '2027-01-01T00:00:00+09:00'",
                office.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE office_id = ?"
                    + " AND free_months = 3 AND first_payment_amount_won = 19500"
                    + " AND (free_period_ends_at AT TIME ZONE 'Asia/Seoul')::date"
                    + " = DATE '2027-05-01'",
                office.id()))
        .isEqualTo(1);

    clock.runFrom(CUTOFF.plus(Duration.ofDays(100)));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void aRefusedInvoiceIsIssuedAgainForThePeriodAndTheConsentOfTheRealPayment() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    assertBusiness(() -> whileClosing(office, () -> paid(principal)), ErrorCode.FEATURE_NOT_OPEN);
    assertInvoicedWithoutAnyCharge(office);

    clock.runFrom(CUTOFF.plus(Duration.ofDays(32)));
    open(office);
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-reconsent", clock.instant().minusSeconds(5), true);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);

    assertPaidOnceAsOf(office, paidFrom, 0);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT ta.terms_version FROM billing_invoice i"
                    + " JOIN subscription_purchase_consent c ON c.id = i.purchase_consent_id"
                    + " JOIN terms_agreement ta ON ta.id = c.terms_agreement_id"
                    + " WHERE i.status = 'PAID'",
                String.class))
        .isEqualTo("v-reconsent");
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  @ParameterizedTest
  @ValueSource(longs = {1, 40 * 86_400})
  void aPromotionInvoiceRefusedBeforeMidnightStartsAtTheRealPaymentAfterMidnight(
      long secondsAfterMidnight) throws Exception {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    assertBusiness(
        () -> whileClosing(office, () -> paidPromotion(principal)), ErrorCode.FEATURE_NOT_OPEN);
    assertInvoicedWithoutAnyCharge(office);

    clock.runFrom(CUTOFF.plusSeconds(secondsAfterMidnight));
    open(office);
    Instant paidFrom = CUTOFF.plusSeconds(secondsAfterMidnight);
    payPromotion(principal);

    assertPaidOnceAsOf(office, paidFrom, 0);
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).singleElement().returns(19_500L, c -> c.amount());
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isEqualTo(1);
  }

  @Test
  void aDeclinedInvoiceIsIssuedAgainForTheRealPaymentOnlyOnAnotherDay() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    decline(() -> pay(principal), "REJECT_CARD_PAYMENT");

    clock.runFrom(clock.instant().plus(Duration.ofHours(23)));
    decline(() -> pay(principal), "INVALID_STOPPED_CARD");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(2);

    clock.runFrom(clock.instant().plus(Duration.ofDays(32)));
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-reconsent", clock.instant().minusSeconds(5), true);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);

    assertPaidOnceAsOf(office, paidFrom, 2);
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(3).allMatch(charge -> charge.amount() == 39_000);
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(4).allMatch(charge -> charge.amount() == 39_000);
  }

  @Test
  void aDeclinedPromotionInvoiceIsIssuedAgainAcrossTheYearEnd() {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    decline(() -> payPromotion(principal), "REJECT_CARD_COMPANY");
    decline(() -> payPromotion(principal), "REJECT_CARD_COMPANY");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);

    clock.runFrom(CUTOFF.plusSeconds(1));
    payPromotion(principal);

    assertPaidOnceAsOf(office, CUTOFF.plusSeconds(1), 2);
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(3).allMatch(charge -> charge.amount() == 19_500);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE free_months = 3"
                    + " AND (free_period_ends_at AT TIME ZONE 'Asia/Seoul')::date"
                    + " = DATE '2027-05-01'"))
        .isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(longs = {30, 300})
  void aPromotionPaymentConfirmedAfterMidnightIsAppliedOnceWithItsBenefit(
      long confirmedSecondsAfterMidnight) {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payPromotion(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    runScheduledJobs();
    assertPromotionStillVerifying(office);

    Instant confirmedAt = CUTOFF.plusSeconds(confirmedSecondsAfterMidnight);
    clock.runFrom(confirmedAt);
    String orderId = paymentGateway.charges().getFirst().orderId();
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 19_500);
    runScheduledJobs();
    if (confirmedAt.isBefore(CUTOFF.plus(Duration.ofMinutes(2)))) {
      assertPromotionStillVerifying(office);
      clock.runFrom(confirmedAt.plus(Duration.ofMinutes(5)));
      runScheduledJobs();
    }

    assertPromotionPaidOnceBeforeMidnight(office);
    assertNothingMoreIsCharged(office);
  }

  private void assertBothReadsBlockThePromotionPayment(StaffPrincipal principal, String invoice) {
    assertThat(subscriptionCurrent.current(principal).latestInvoice().status()).isEqualTo(invoice);
    assertThat(promotions.status(principal, null).state())
        .isEqualTo(LaunchPaidPromotionService.State.PAYMENT_VERIFYING);
    assertBusiness(() -> payPromotion(principal), ErrorCode.PAYMENT_VERIFYING);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void anUnclearPromotionFailureBlocksBothReadsEvenWhenTheOrderIsMissing() {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    paymentGateway.failWithCode("SOME_NEW_CODE");
    payPromotion(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    assertBothReadsBlockThePromotionPayment(principal, "VERIFYING");

    clock.runFrom(CUTOFF.plusSeconds(600));
    orderMissing();
    assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
    assertBothReadsBlockThePromotionPayment(principal, "VERIFYING");
  }

  @Test
  void aPromotionPaymentBeingSentBlocksBothReads() throws Exception {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    paymentGateway.delayCharges(5_000);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> paying = pool.submit(() -> payPromotion(principal));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (paymentGateway.charges().isEmpty() && !paying.isDone()) {
        assertThat(System.nanoTime()).isLessThan(deadline);
        Thread.sleep(20);
      }
      assertBothReadsBlockThePromotionPayment(principal, "PROCESSING");
      assertThat(paying.isDone()).isFalse();
      paying.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      paymentGateway.delayCharges(0);
    }
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void aPromotionPaymentAnsweredAfterMidnightIsAppliedOnceWithItsBenefit() throws Exception {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.pin(CUTOFF.minusSeconds(1));
    paymentGateway.delayCharges(3_000);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> paying = pool.submit(() -> payPromotion(principal));
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (paymentGateway.charges().isEmpty() && !paying.isDone()) {
        assertThat(System.nanoTime()).isLessThan(deadline);
        Thread.sleep(20);
      }
      clock.pin(CUTOFF.plusSeconds(1));
      assertThat(paying.isDone()).isFalse();
      paying.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    paymentGateway.delayCharges(0);

    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE billing_period_start = ?"
                    + " AND paid_at = ?",
                Timestamp.from(CUTOFF.minusSeconds(1)),
                Timestamp.from(CUTOFF.plusSeconds(1))))
        .isEqualTo(1);
    assertPromotionPaidOnceBeforeMidnight(office);
    assertNothingMoreIsCharged(office);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "billing:office-subscription:",
        "billing:subscription:",
        "billing:live-office-opening:",
        "billing:launch-paid-promotion:"
      })
  void aPromotionRequestThatWaitsPastMidnightIsRefusedWithoutAnyRecord(String prefix)
      throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    String lock =
        switch (prefix) {
          case "billing:subscription:" -> prefix + office.subscriptionId();
          case "billing:launch-paid-promotion:" ->
              prefix + LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM;
          default -> prefix + office.id();
        };
    clock.pin(CUTOFF.minusSeconds(1));
    LaunchPaidPromotionService.ContractRequest request =
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer());

    assertBusiness(
        () -> contractWaitingPastMidnight(lock, principal, request), ErrorCode.INVALID_TRANSITION);

    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    assertThat(count("SELECT count(*) FROM billing_flat_rate_quote")).isZero();
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isZero();
    assertThat(count("SELECT count(*) FROM idempotency_record WHERE office_id = ?", office.id()))
        .isZero();
    assertBusiness(
        () -> promotions.contract(principal, request, "waiting"), ErrorCode.INVALID_TRANSITION);
    assertThat(promotions.status(principal, PlanCode.PERSONAL).unavailableReason())
        .isEqualTo("APPLICATION_CLOSED");
    assertOverview(
        contracts.status(principal, acceptedQuote(principal).quoteId()).generalFirstPaid(),
        true,
        Reason.CONTRACT_REQUIRED);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void aPromotionConfirmedInTheLastSecondStaysOneContractWhenItIsRetriedAfterMidnight()
      throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.pin(CUTOFF.minusSeconds(1));
    LaunchPaidPromotionService.ContractRequest request =
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer());

    promotions.contract(principal, request, "waiting");
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isOne();
    clock.pin(CUTOFF);
    promotions.contract(principal, request, "waiting");
    promotions.contract(principal, request, "again");

    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract"
                    + " WHERE kind = 'LAUNCH_PAID_PROMOTION' AND confirmed_at = ?",
                Timestamp.from(CUTOFF.minusSeconds(1))))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void firstPaidServiceStartsAtVerifiedApprovalAcrossMidnight(boolean promotion) {
    Instant midnight = promotion ? CUTOFF : Instant.parse("2027-03-01T00:00:00+09:00");
    Office office;
    if (promotion) {
      office = promotionConsentedBeforeMidnight();
    } else {
      publishPrices();
      pauseGeneralWindow();
      office = office();
      open(office);
      clock.runFrom(midnight.minusSeconds(120));
      confirmedWithCard(office);
      var principal = office.principal();
      conversions.consent(principal, consent(conversions.status(principal)), null);
    }
    clock.pin(midnight.minusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(office.principal(), promotion ? 19_500 : 39_000);
    var order = paymentGateway.charges().getFirst().orderId();
    long id = onlyInvoice();
    Instant approved = midnight.plusSeconds(10);
    clock.pin(approved.plusSeconds(180));
    paymentGateway.resolve(order, PaymentStatus.SUCCEEDED, approved);
    assertThat(chargeService.reconcile(id)).isPresent();
    assertThat(chargeService.reconcile(id)).isEmpty();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                """
                SELECT count(*) FROM billing_invoice i
                  JOIN subscription s ON s.id=i.subscription_id
                  JOIN billing_charge_attempt a ON a.invoice_id=i.id
                 WHERE i.id=? AND i.billing_period_start < ? AND i.paid_at=?
                   AND i.service_period_end=? AND s.current_period_start=i.paid_at
                   AND s.cycle_anchor_at=i.paid_at AND a.result='SUCCESS' AND a.resolved_at > i.paid_at
                """,
                id,
                Timestamp.from(midnight),
                Timestamp.from(approved),
                Timestamp.from(
                    approved.atZone(java.time.ZoneId.of("Asia/Seoul")).plusMonths(1).toInstant())))
        .isOne();
    assertThat(TimeRules.displayDate(currentPeriodEnd(office)))
        .hasToString(promotion ? "2027-05-01" : "2027-04-01");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit"))
        .isEqualTo(promotion ? 1 : 0);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void periodsStoredBeforeTheApprovalPeriodMigrationsNeverChange() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    for (String paidAt :
        List.of(
            "2026-12-30T11:00:00+09:00",
            "2026-12-30T23:59:30+09:00",
            "2026-12-31T20:00:00+09:00")) {
      Office office = office();
      open(office);
      clock.runFrom(Instant.parse(paidAt));
      promotions.contract(
          office.principal(),
          promotionContract(promotions.status(office.principal(), PlanCode.PERSONAL).offer()),
          null);
      registerCard(office);
      promotions.consent(
          office.principal(), promotionConsent(promotions.status(office.principal(), null)), null);
      payPromotion(office.principal());
    }
    List<Office> regular = new ArrayList<>();
    for (String paidAt : List.of("2027-01-01T00:10:00+09:00", "2027-01-01T10:00:00+09:00")) {
      Office office = office();
      open(office);
      clock.runFrom(Instant.parse(paidAt));
      confirmedWithCard(office);
      conversions.consent(
          office.principal(), consent(conversions.status(office.principal())), null);
      pay(office.principal());
      regular.add(office);
    }
    transactionTemplate.executeWithoutResult(
        status ->
            jdbcTemplate.execute(
                """
                DROP TRIGGER billing_guard_first_paid_service_period ON billing_invoice;
                DROP FUNCTION billing_guard_first_paid_service_period();
                ALTER TABLE billing_invoice DROP COLUMN service_period_end;
                """));
    List<String> before = storedRows();
    try {
      assertThat(before).hasSize(5 * 6 + 3);
    } finally {
      transactionTemplate.executeWithoutResult(
          status -> {
            migrate("V147__allow_verified_first_approval_period.sql");
            migrate("V149__record_first_paid_service_period.sql");
          });
    }

    assertThat(storedRows()).isEqualTo(before);
    List<Map<String, Object>> periods = storedPeriods();
    assertThat(periods)
        .hasSize(5)
        .allSatisfy(
            stored -> {
              assertThat(stored.get("service_period_end")).isNull();
              assertThat(stored.get("current_period_start"))
                  .isEqualTo(stored.get("billing_period_start"));
              assertThat(stored.get("cycle_anchor_at"))
                  .isEqualTo(stored.get("billing_period_start"));
            });
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_invoice SET service_period_end ="
                        + " ((paid_at AT TIME ZONE 'Asia/Seoul') + interval '1 month')"
                        + " AT TIME ZONE 'Asia/Seoul'"))
        .hasMessageContaining("invalid first paid service period");

    List<Long> invoices =
        jdbcTemplate.queryForList("SELECT id FROM billing_invoice ORDER BY id", Long.class);
    paymentGateway
        .charges()
        .forEach(
            charge ->
                paymentGateway.resolve(
                    charge.orderId(), PaymentStatus.SUCCEEDED, clock.instant().plusSeconds(5)));
    for (Duration later : List.of(Duration.ofMinutes(1), Duration.ofHours(1), Duration.ofDays(1))) {
      clock.runFrom(clock.instant().plus(later));
      runScheduledJobs();
      invoices.forEach(id -> assertThat(chargeService.reconcile(id)).isEmpty());
      assertThat(storedPeriods()).isEqualTo(periods);
    }
    assertThat(paymentGateway.charges()).hasSize(5);
    regular.forEach(office -> assertRenewalStoppedAlert(office, false));

    clock.runFrom(currentPeriodEnd(regular.getLast()).plusSeconds(30));
    billingJob.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(7);
    assertThat(
            count(
                """
                SELECT count(*) FROM billing_invoice renewed
                  JOIN billing_invoice first ON first.subscription_id = renewed.subscription_id
                   AND first.id < renewed.id
                  JOIN subscription s ON s.id = renewed.subscription_id
                 WHERE renewed.status = 'PAID' AND renewed.service_period_end IS NULL
                   AND renewed.billing_period_start = first.billing_period_end
                   AND renewed.billing_period_end = ((first.billing_period_start
                       AT TIME ZONE 'Asia/Seoul') + interval '2 months') AT TIME ZONE 'Asia/Seoul'
                   AND s.current_period_end = renewed.billing_period_end
                   AND s.cycle_anchor_at = first.billing_period_start
                """))
        .isEqualTo(2);
  }

  private void migrate(String file) {
    try {
      jdbcTemplate.execute(
          Files.readString(Path.of("src/main/resources/db/migration").resolve(file)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private List<String> storedRows() {
    return jdbcTemplate.queryForList(
        """
        SELECT 'invoice ' || (to_jsonb(x) - 'service_period_end')::text FROM billing_invoice x
        UNION ALL SELECT 'attempt ' || to_jsonb(x)::text FROM billing_charge_attempt x
        UNION ALL SELECT 'subscription ' || to_jsonb(x)::text FROM subscription x
        UNION ALL SELECT 'contract ' || to_jsonb(x)::text FROM billing_flat_rate_contract x
        UNION ALL SELECT 'paid consent ' || to_jsonb(x)::text
          FROM billing_flat_rate_paid_consent x
        UNION ALL SELECT 'purchase consent ' || to_jsonb(x)::text
          FROM subscription_purchase_consent x
        UNION ALL SELECT 'benefit ' || to_jsonb(x)::text
          FROM billing_launch_paid_promotion_benefit x
        ORDER BY 1
        """,
        String.class);
  }

  private List<Map<String, Object>> storedPeriods() {
    return jdbcTemplate.queryForList(
        """
        SELECT i.id, i.billing_period_start, i.billing_period_end, i.service_period_end, i.paid_at,
               i.status, i.amount, s.status AS subscription_status, s.current_period_start,
               s.current_period_end, s.cycle_anchor_at, b.paid_period_starts_at,
               b.paid_period_ends_at, b.free_period_ends_at
          FROM billing_invoice i
          JOIN subscription s ON s.id = i.subscription_id
          LEFT JOIN billing_launch_paid_promotion_benefit b ON b.first_invoice_id = i.id
         ORDER BY i.id
        """);
  }

  @Test
  void regularFirstChargeWithAnImpossibleApprovalWaitsForTheSameOrder() {
    Office office = readyToPay();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(office.principal());
    long id = onlyInvoice();
    var order = paymentGateway.charges().getFirst().orderId();
    Instant at = clock.instant();
    clock.pin(at.plus(Duration.ofHours(25)));
    paymentGateway.resolve(order, PaymentStatus.SUCCEEDED, at.plus(Duration.ofHours(26)));
    chargeService.reconcile(id);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status='VERIFYING' AND paid_at IS NULL"
                    + " AND service_period_end IS NULL"))
        .isOne();
    paymentGateway.resolve(order, PaymentStatus.SUCCEEDED, at.plusSeconds(65));
    assertThat(chargeService.reconcile(id)).isPresent();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status='PAID' AND service_period_end >"
                    + " billing_period_end"))
        .isOne();
    assertRenewalStoppedAlert(office, true);
  }

  @Test
  void anOfficeUsingThePromotionCrossesMidnightWithTheSameTermsAndNoCharge() {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    payPromotion(principal);
    Map<String, Object> terms = promotionTerms(office);
    var schedule = promotions.status(principal, null).schedule();
    var current = subscriptionCurrent.current(principal);
    assertThat(TimeRules.displayDate(schedule.normalBillingStartsAt().toInstant()))
        .hasToString("2027-04-30");

    for (long seconds : List.of(-1L, 0L, 1L, 300L, 86_400L)) {
      clock.pin(CUTOFF.plusSeconds(seconds));
      runScheduledJobs();
      assertThat(promotionTerms(office)).isEqualTo(terms);
      assertThat(promotions.status(principal, null).schedule()).isEqualTo(schedule);
      assertThat(subscriptionCurrent.current(principal).nextChargeAt())
          .isEqualTo(current.nextChargeAt());
      assertThat(subscriptionCurrent.current(principal).nextChargeAmount())
          .isEqualTo(current.nextChargeAmount());
      assertPromotionPaidOnceBeforeMidnight(office);
    }
    assertNothingMoreIsCharged(office);
  }

  private void contractWaitingPastMidnight(
      String lock, StaffPrincipal principal, LaunchPaidPromotionService.ContractRequest request)
      throws Exception {
    whileHolding(
        lock,
        () -> hold(lock),
        () -> promotions.contract(principal, request, "waiting"),
        () -> {
          assertThat(waiters(lock)).isEqualTo(1);
          clock.pin(CUTOFF);
        });
  }

  private void runScheduledJobs() {
    billingJob.runAll(clock.instant());
    planNotices.runAll(clock.instant());
    reconciliationAlerts.scan(clock.instant());
    enrollments.activateDue(clock.instant());
  }

  private Map<String, Object> promotionTerms(Office office) {
    return jdbcTemplate.queryForMap(
        "SELECT s.status, s.current_period_start, s.current_period_end, s.cycle_anchor_at,"
            + " b.normal_monthly_amount_won, b.first_payment_amount_won, b.free_months,"
            + " b.paid_period_starts_at, b.paid_period_ends_at, b.free_period_ends_at,"
            + " i.id AS invoice_id, i.amount, i.status AS invoice_status, i.paid_at"
            + " FROM subscription s"
            + " JOIN billing_launch_paid_promotion_benefit b ON b.subscription_id = s.id"
            + " JOIN billing_invoice i ON i.subscription_id = s.id WHERE s.id = ?",
        office.subscriptionId());
  }

  private void assertPromotionStillVerifying(Office office) {
    assertBusiness(() -> payPromotion(office.principal()), ErrorCode.PAYMENT_VERIFYING);
    assertThat(promotions.status(office.principal(), null).state())
        .isEqualTo(LaunchPaidPromotionService.State.PAYMENT_VERIFYING);
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();
  }

  private void assertPromotionPaidOnceBeforeMidnight(Office office) {
    assertThat(paymentGateway.charges()).singleElement().returns(19_500L, c -> c.amount());
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    Instant paidFrom =
        jdbcTemplate
            .queryForObject(
                "SELECT billing_period_start FROM billing_invoice WHERE status = 'PAID'"
                    + " AND amount = 19500",
                Timestamp.class)
            .toInstant();
    assertThat(paidFrom).isBetween(CUTOFF.minusSeconds(60), CUTOFF.minusSeconds(1));
    Instant freeEnd = LaunchPaidPromotionSchedule.schedule(paidFrom, 3).freePeriodEndsAt();
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE office_id = ?"
                    + " AND free_months = 3 AND first_payment_amount_won = 19500"
                    + " AND (paid_period_ends_at AT TIME ZONE 'Asia/Seoul')::date"
                    + " = DATE '2027-01-31'"
                    + " AND (free_period_ends_at AT TIME ZONE 'Asia/Seoul')::date"
                    + " = DATE '2027-04-30' AND free_period_ends_at = ?",
                office.id(),
                Timestamp.from(freeEnd)))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isEqualTo(1);
    assertThat(currentPeriodEnd(office)).isEqualTo(freeEnd);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE kind ="
                    + " 'GENERAL_FIRST_PAID'"))
        .isZero();
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
  }

  private void assertNothingMoreIsCharged(Office office) {
    StaffPrincipal principal = office.principal();
    for (Duration later :
        List.of(Duration.ZERO, Duration.ofHours(1), Duration.ofDays(1), Duration.ofDays(32))) {
      clock.runFrom(clock.instant().plus(later));
      runScheduledJobs();
      assertBusiness(() -> payPromotion(principal), ErrorCode.INVALID_TRANSITION);
      assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.INVALID_TRANSITION);
      assertPromotionPaidOnceBeforeMidnight(office);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "UNKNOWN",
        "PROVIDER_ERROR",
        "CARD_PROCESSING_ERROR",
        "NOT_FOUND",
        "FDS_ERROR",
        "EXCEED_UNKNOWN_CASE"
      })
  void anUnclearFailureIsNeverSentAgainUntilTheOrderIsConfirmedMissing(String code) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    payWithUnclearFailure(principal, code);
    clock.runFrom(clock.instant().plus(Duration.ofMinutes(10)));
    assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
    assertStillHeld(principal, 1);
    assertThat(subscriptionCurrent.current(principal).latestInvoice().status())
        .isEqualTo("VERIFYING");
    replaceCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);

    clock.runFrom(clock.instant().plus(Duration.ofHours(30)));
    paymentGateway.resolve(paymentGateway.charges().getLast().orderId(), PaymentStatus.VERIFYING);
    chargeService.recoverStaleProcessing(clock.instant());
    assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
    assertStillHeld(principal, 1);

    orderMissing();
    closeOrder(false);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);
    assertPaidOnceAsOf(office, paidFrom, 1);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ABORTED", "EXPIRED"})
  void anOrderThatEndedWithoutAnApprovalIsPaidAgainAfterTheSendingTime(String code) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    payWithUnclearFailure(principal, code);
    assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
    assertStillHeld(principal, 1);

    clock.runFrom(clock.instant().plus(Duration.ofMinutes(10)));
    closeOrder(false);
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(attemptResults())
        .containsExactly("FAILED:" + FailureCategories.CLOSED_BY_INQUIRY, "SUCCESS");
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  private List<String> attemptResults() {
    return jdbcTemplate.queryForList(
        "SELECT concat_ws(':', result, failure_reason) FROM billing_charge_attempt"
            + " ORDER BY attempt_no, id",
        String.class);
  }

  private void closeOrder(boolean released) {
    if (released) {
      releaseByOperator();
    } else {
      billingJob.runReconciliation();
    }
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
    assertHoldAlertOpen(onlyInvoice(), false);
  }

  private void payWithUnclearFailure(StaffPrincipal principal, String code) {
    paymentGateway.respondWith(PaymentStatus.FAILED);
    paymentGateway.failWithCode(code);
    pay(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'VERIFYING'"))
        .isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"INVALID_CARD_EXPIRATION", "REJECT_CARD_COMPANY", "KYC_BLOCKED"})
  void aDeclinedOwnerPaysRightAwayWithAnotherCard(String code) {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    decline(() -> pay(principal), code);

    clock.runFrom(clock.instant().plus(Duration.ofMinutes(5)));
    replaceCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);

    assertPaidOnceAsOf(office, paidFrom, 1);
    assertThat(paymentGateway.charges()).hasSize(2).allMatch(charge -> charge.amount() == 39_000);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anOrderMissingAtTheGatewayGetsANewInvoiceOnlyAfterItIsClosed(boolean released) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    long invoiceId = onlyInvoice();
    assertThat(
            count(
                "SELECT count(*) FROM incident_log WHERE status = 'DETECTED' AND title LIKE ?"
                    + " AND summary LIKE ?",
                "%CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId,
                "%" + paymentGateway.charges().getFirst().orderId() + "%"))
        .isEqualTo(1);
    assertHoldAlertOpen(invoiceId, true);
    clock.runFrom(clock.instant().plus(Duration.ofDays(32)));
    orderMissing();
    assertStillHeld(principal, 1);
    assertHoldAlertOpen(invoiceId, true);

    closeOrder(released);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);

    assertPaidOnceAsOf(office, paidFrom, 1);
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges().getLast().orderId())
        .isNotEqualTo(paymentGateway.charges().getFirst().orderId());
  }

  @Test
  void aReleaseNeedsAnHourAndThenTheSameDayPaysTheSameInvoiceWithANewOrder() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    orderMissing();
    assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
    assertReleaseRefused("TOO_SOON");
    clock.runFrom(clock.instant().plus(Duration.ofMinutes(61)));
    paymentGateway.resolve(paymentGateway.charges().getFirst().orderId(), PaymentStatus.VERIFYING);
    assertReleaseRefused("LOOKUP_UNDETERMINED");
    assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
    assertStillHeld(principal, 1);

    orderMissing();
    releaseByOperator();
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT concat_ws(':', result, failure_reason) FROM billing_charge_attempt"
                    + " ORDER BY attempt_no",
                String.class))
        .containsExactly("FAILED:RELEASED_BY_OPERATOR", "SUCCESS");
    assertThat(paymentGateway.charges().getLast().orderId())
        .isNotEqualTo(paymentGateway.charges().getFirst().orderId());
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void anApprovalSeenByTheOperatorLookupIsKeptEvenWhenTheOrderIsMissingAfterwards() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    assertReleaseRefused("APPROVAL_FOUND", 2);
    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
                    + " AND pg_order_id = ? AND resolved_at IS NULL",
                orderId))
        .isEqualTo(1);

    paymentGateway.forgetOrder(orderId);

    assertReleaseRefused("LOOKUP_UNDETERMINED", 2);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void aReleaseWaitsAnHourFromTheLatestMomentTheOrderCouldHaveBeenSent() {
    Office office = readyToPay();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(office.principal());
    Instant attemptedAt =
        jdbcTemplate
            .queryForObject("SELECT attempted_at FROM billing_charge_attempt", Timestamp.class)
            .toInstant();
    clock.pin(attemptedAt.plus(Duration.ofHours(1)).plusSeconds(30).minusMillis(1));
    orderMissing();
    assertReleaseRefused("TOO_SOON");

    clock.pin(attemptedAt.plus(Duration.ofHours(1)).plusSeconds(30));
    releaseByOperator();
  }

  @Test
  void aReleasedOrderCancelledInFullStaysReleasedAfterAFailedDailyLookup() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    String orderId = closedOrder(principal, true);
    Instant day = clock.instant();
    paymentGateway.recordCanceledApproval(orderId, 39_000);
    paymentGateway.resolve(orderId, PaymentStatus.VERIFYING);
    clock.runFrom(day.plus(Duration.ofDays(1)));
    assertThat(reconciliation.run(TimeRules.displayDate(day))).isTrue();
    assertThat(count(UNRESOLVED_ENTRIES)).isEqualTo(1);

    paymentGateway.recordCanceledApproval(orderId, 39_000);
    clock.runFrom(day.plus(Duration.ofDays(2)));
    assertThat(reconciliation.run(TimeRules.displayDate(day.plus(Duration.ofDays(1))))).isTrue();

    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
                    + " AND pg_order_id = ?",
                orderId))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_reconciliation_entry WHERE pg_order_id = ?"
                    + " ORDER BY id DESC LIMIT 1",
                String.class,
                orderId))
        .isEqualTo("MATCHED");
    pay(principal);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @Test
  void anApprovalFoundAgainAfterItsEntryWasResolvedIsRecordedAgainAndBlocksTheNextOrder() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.pin(clock.instant().plus(Duration.ofHours(2)));
    orderMissing();
    releaseByOperator();
    String orderId = paymentGateway.charges().getFirst().orderId();

    paymentGateway.resolve(orderId, PaymentStatus.VERIFYING);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    for (int found = 1; found <= 2; found++) {
      paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
      assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
      assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
      assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);
      assertThat(
              count("SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"))
          .isEqualTo(found);
      reconciliationAlerts.scan(clock.instant());
      assertPgOnlyListedOnce(orderId, clock.instant(), 39_000);
      assertReleaseRefused("APPROVAL_FOUND");
      paymentGateway.recordCanceledApproval(orderId, 39_000);
      assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
      releaseByOperator();
    }
    assertThat(paymentGateway.charges()).hasSize(1);

    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void anApprovalDaysAfterTheOrderWasClosedIsRecordedAndBlocksTheNextOrder(
      boolean released, boolean listedOnly) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    String orderId = closedOrder(principal, released);
    approveDaysLater(orderId, listedOnly);

    assertThat(count(UNRESOLVED_ENTRIES)).isEqualTo(1);
    assertHoldAlertOpen(onlyInvoice(), true);
    assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({"false,false", "false,true", "true,false", "true,true"})
  void aSecondApprovalOfAClosedOrderIsAlertedEvenAfterTheNextOrderWasPaid(
      boolean released, boolean listedOnly) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    String orderId = closedOrder(principal, released);
    pay(principal);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    approveDaysLater(orderId, listedOnly);

    assertThat(count(UNRESOLVED_ENTRIES)).isEqualTo(1);
    assertHoldAlertOpen(onlyInvoice(), true);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  private String closedOrder(StaffPrincipal principal, boolean released) {
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    orderMissing();
    closeOrder(released);
    return paymentGateway.charges().getFirst().orderId();
  }

  private void approveDaysLater(String orderId, boolean listedOnly) {
    Instant approvedAt = clock.instant().plus(Duration.ofDays(3));
    clock.runFrom(approvedAt.plus(Duration.ofDays(1)));
    if (listedOnly) {
      paymentGateway.recordListedTransaction(orderId, "DONE", 39_000, approvedAt);
    } else {
      paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    }
    assertThat(reconciliation.run(TimeRules.displayDate(approvedAt))).isTrue();
  }

  private enum Closed {
    BY_OPERATOR,
    BY_INQUIRY,
    BY_THE_EARLIER_SERVER
  }

  @ParameterizedTest
  @EnumSource(Closed.class)
  void theFrequentCheckRecordsALateApprovalAndALaterMissingOrderNeverClearsIt(Closed how) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    if (how != Closed.BY_THE_EARLIER_SERVER) {
      closedOrder(principal, how == Closed.BY_OPERATOR);
    } else {
      paymentGateway.respondWith(PaymentStatus.VERIFYING);
      pay(principal);
      clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
      orderMissing();
      jdbcTemplate.update(
          "UPDATE billing_charge_attempt SET result = 'FAILED', failure_category = 'OTHER',"
              + " failure_reason = 'NOT_FOUND', resolved_at = ?",
          Timestamp.from(clock.instant()));
      jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED'");
    }
    String orderId = paymentGateway.charges().getFirst().orderId();
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);

    billingJob.runReconciliation();
    billingJob.runReconciliation();
    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
                    + " AND resolved_at IS NULL"))
        .isEqualTo(1);

    paymentGateway.forgetOrder(orderId);
    billingJob.runReconciliation();
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    if (how != Closed.BY_THE_EARLIER_SERVER) {
      assertReleaseRefused("LOOKUP_UNDETERMINED");
    }
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void withoutOperatorReleasesNoPathSendsAnotherOrderUntilTheInquiryShowsNoApproval(
      boolean canceled) {
    ReflectionTestUtils.setField(opsBilling, "heldOrderReleaseEnabled", false);
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    long invoiceId = onlyInvoice();
    String orderId = paymentGateway.charges().getFirst().orderId();

    for (Duration later : List.of(Duration.ofHours(2), Duration.ofDays(1), Duration.ofDays(32))) {
      clock.runFrom(clock.instant().plus(later));
      Instant now = clock.instant();
      chargeService.recoverStaleProcessing(now);
      billingJob.runReconciliation();
      billingJob.runFirstCharges(now);
      billingJob.runRenewals(now);
      billingJob.runRetries(now);
      billingJob.runDelinquency(now);
      reconciliation.runForPreviousDay(now);
      replaceCard(office);
      conversions.consent(principal, consent(conversions.status(principal)), null);
      assertBusiness(() -> chargeService.charge(invoiceId), ErrorCode.PAYMENT_VERIFYING);
      assertThatThrownBy(() -> directPayment.retryPayment(principal))
          .isInstanceOf(BusinessException.class);
      assertStillHeld(principal, 1);
      assertReleaseRefused("RELEASE_DISABLED");
    }

    if (canceled) {
      paymentGateway.recordCanceledApproval(orderId, 39_000);
    } else {
      paymentGateway.forgetOrder(orderId);
    }
    closeOrder(false);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);
    assertPaidOnceAsOf(office, paidFrom, 1);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aFirstPaymentApprovedDaysLaterIsNeverRenewedForThePeriodNobodyCouldUse(boolean promotion) {
    long amount = promotion ? 19_500 : 39_000;
    Office office = promotion ? promotionConsentedBeforeMidnight() : readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal, amount);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    clock.runFrom(clock.instant().plus(Duration.ofDays(34)));
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, amount);
    billingJob.runReconciliation();
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(paidMail(office)).contains("첫 결제가 완료되었습니다").doesNotContain("다음 결제 예정일", "정상 월 이용료");
    assertNoChargeAnnounced(principal);
    if (promotion) {
      clock.runFrom(currentPeriodEnd(office).minus(Duration.ofDays(10)));
      billingJob.runLaunchRenewalNotices(clock.instant());
      assertThat(
              count(
                  "SELECT count(*) FROM system_job_run"
                      + " WHERE job_name = 'billing-launch-renewal-consent-notice'"))
          .isZero();
      long consents = consentRows();
      PromotionStatus stopped = promotions.status(principal, null);
      assertThat(stopped.consent().statement()).isNull();
      assertThat(stopped.reconsentRequired()).isFalse();
      assertBusiness(
          () -> promotions.consent(principal, promotionConsent(stopped), null),
          ErrorCode.INVALID_TRANSITION);
      assertThat(consentRows()).isEqualTo(consents);
      assertThat(noticesTo(office)).doesNotContain("전환 동의가 완료");
      assertNoChargeAnnounced(principal);
      clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    }

    for (int days : List.of(0, 1, 40, 100)) {
      clock.runFrom(clock.instant().plus(Duration.ofDays(days)));
      Instant now = clock.instant();
      billingJob.runFirstCharges(now);
      billingJob.runRenewals(now);
      billingJob.runRetries(now);
      billingJob.runDelinquency(now);
      billingJob.runPrePaymentExpiry(now);
      planNotices.runPaymentUpcomingNotices(now);

      assertThat(paymentGateway.charges()).hasSize(1);
      assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
      assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
      assertThat(accessContext.judge(principal.userId()).accessCondition())
          .isEqualTo(AccessCondition.ACTIVE);
      assertThat(writeRestriction.restricted(office.id())).isFalse();
      assertThat(writeRestriction.businessDataWriteBlocked(office.id())).isFalse();
      assertNoChargeAnnounced(principal);
      assertRenewalStoppedAlert(office, true);
    }
  }

  @Test
  void aPeriodPartlyLostToALateApprovalIsNotAnnouncedForTheNextCharge() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(20));
    clock.runFrom(currentPeriodEnd(office).minus(Duration.ofDays(3)));

    planNotices.runPaymentUpcomingNotices(clock.instant());

    assertThat(
            count(
                "SELECT count(*) FROM system_job_run"
                    + " WHERE job_name = 'billing-payment-upcoming-notice'"))
        .isZero();
    assertNoChargeAnnounced(office.principal());
  }

  @Test
  void aStoppedRenewalContinuesFromThePeriodEndThatWasMoved() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    billingJob.runRenewals(clock.instant());
    movePeriod(office, 34);
    assertRenewalStoppedAlert(office, false);
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void aStoppedRenewalNeverTakesAReconsentThatNamesTheNextCharge() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    approvedAfter(office, Duration.ofDays(20));
    clock.runFrom(clock.instant().plus(Duration.ofDays(1)));
    replaceCard(office);
    long consents = consentRows();
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at + interval '20 days'");
    Conversion renewing = conversions.status(principal);
    assertThat(renewing.state()).isEqualTo(FlatRatePaidConversionService.State.READY_FOR_CONSENT);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = attempted_at - interval '20 days'");

    Conversion stopped = conversions.status(principal);

    assertThat(stopped.state()).isEqualTo(FlatRatePaidConversionService.State.NOT_AVAILABLE);
    assertThat(stopped.statement()).isNull();
    assertThat(stopped.checkItems()).isEmpty();
    for (Conversion shown : List.of(renewing, stopped)) {
      assertBusiness(
          () -> conversions.consent(principal, consent(shown), null),
          ErrorCode.CONSENT_TERMS_MISMATCH);
    }
    assertThat(consentRows()).isEqualTo(consents);

    movePeriod(office, 20);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    assertThat(consentRows()).isGreaterThan(consents);
    assertThat(conversions.status(principal).state())
        .isEqualTo(FlatRatePaidConversionService.State.PAID);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void withdrawingACancellationAnnouncesTheNextChargeOnlyWhenOneWillHappen(boolean stopped)
      throws Exception {
    Office office = readyToPay();
    approvedAfter(office, stopped ? Duration.ofDays(20) : Duration.ofHours(1));
    Cookie session =
        sessions.cookie(
            sessions.createMemberSession(office.principal(), clock.instant(), Instant.now()));
    setSessionAttribute(
        session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE, clock.instant().plusSeconds(300));

    post("/api/subscriptions/cancel", "", session).andExpect(status().isOk());
    post("/api/subscriptions/cancel/withdraw", "", session).andExpect(status().isOk());

    List<String> notices =
        jdbcTemplate.queryForList(
            "SELECT concat_ws(' ', n.message, d.email_body) FROM notification n"
                + " JOIN notification_delivery d ON d.notification_id = n.id"
                + " WHERE n.office_id = ? AND n.message LIKE '%해지 예약이 취소되었습니다%'",
            String.class, office.id());
    assertThat(notices).hasSize(1);
    if (stopped) {
      assertThat(notices.getFirst()).contains("구독은 종료되지 않고 이어집니다").doesNotContain("다음 결제");
    } else {
      assertThat(notices.getFirst()).contains("다음 결제는 정해진 일정에 따라 진행됩니다");
    }
  }

  @Test
  void aLateApprovalLeavesItsAlertBeforeAnyScanRuns() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(20));

    long recorded = onlyStoppedIncident(office, "DETECTED");

    List<MailMessage> mails = new ArrayList<>();
    ReconciliationAlertService alerts = alertsMailing(mails::add);
    alerts.scan(clock.instant());
    alerts.scan(clock.instant());
    assertThat(onlyStoppedIncident(office, "DETECTED")).isEqualTo(recorded);
    assertThat(stoppedMails(mails)).hasSize(1);
    assertThat(stoppedMails(mails).getFirst())
        .contains("HIGH", "첫 결제 승인이 늦게 확인돼")
        .doesNotContain("복구");
  }

  @Test
  void anApprovalCommittedDuringAScanKeepsTheAlertItOpened() {
    Office office = readyToPay();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(office.principal());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    clock.runFrom(clock.instant().plus(Duration.ofDays(20)));
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    List<MailMessage> mails = new ArrayList<>();
    List<Long> openedByApproval = new ArrayList<>();
    ReconciliationAlertService alerts =
        alertsMailing(
            message -> {
              mails.add(message);
              if (openedByApproval.isEmpty()
                  && message.subject().contains("CHARGE_ORDER_ON_HOLD")) {
                billingJob.runReconciliation();
                openedByApproval.add(onlyStoppedIncident(office, "DETECTED"));
              }
            });

    alerts.scan(clock.instant());

    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(openedByApproval).containsExactly(onlyStoppedIncident(office, "DETECTED"));
    assertThat(mails).noneMatch(mail -> mail.subject().contains("복구"));
    assertThat(stoppedMails(mails)).isEmpty();

    alerts.scan(clock.instant());

    assertThat(openedByApproval).containsExactly(onlyStoppedIncident(office, "DETECTED"));
    assertThat(stoppedMails(mails)).hasSize(1);
    assertThat(stoppedMails(mails).getFirst()).contains("HIGH").doesNotContain("복구");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aStoppedRenewalThatEndsIsReportedEvenWhenItsStartNeverWas(boolean announced) {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    List<MailMessage> mails = new ArrayList<>();
    ReconciliationAlertService alerts = alertsMailing(mails::add);
    if (announced) {
      alerts.scan(clock.instant());
      assertThat(stoppedMails(mails)).hasSize(1);
      mails.clear();
    }
    end(office);

    alerts.scan(clock.instant());
    alerts.scan(clock.instant());

    onlyStoppedIncident(office, "RECOVERED");
    assertThat(stoppedMails(mails)).hasSize(1);
    String recovered = stoppedMails(mails).getFirst();
    if (announced) {
      assertThat(recovered).contains("복구").doesNotContain("발생", "첫 결제 승인이 늦게 확인돼");
    } else {
      assertThat(recovered).contains("발생 후 복구", "첫 결제 승인이 늦게 확인돼");
    }
  }

  @Test
  void anAlertSkippedForAMissingAddressDoesNotCountAsAnnounced() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    new ReconciliationAlertService(
            jdbcClient,
            jobRuns,
            paymentGatewayRouter,
            message -> {
              throw new AssertionError(message);
            },
            "")
        .scan(clock.instant());
    end(office);
    List<MailMessage> mails = new ArrayList<>();

    alertsMailing(mails::add).scan(clock.instant());

    onlyStoppedIncident(office, "RECOVERED");
    assertThat(stoppedMails(mails)).hasSize(1);
    assertThat(stoppedMails(mails).getFirst()).contains("발생 후 복구", "자동 갱신을 멈췄던 건입니다");
  }

  @Test
  void anOlderRunRecordThatMayHaveSkippedTheMailDoesNotCountAsAnnounced() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    long incident = onlyStoppedIncident(office, "DETECTED");
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, idempotency_key, status) VALUES"
            + " ('billing-reconciliation-alert', ?, 'SUCCESS')",
        "recon-alert:LATE_FIRST_PAYMENT_RENEWAL_STOPPED:subscription:"
            + office.subscriptionId()
            + ":HIGH:"
            + incident
            + ":1");
    end(office);
    List<MailMessage> mails = new ArrayList<>();

    alertsMailing(mails::add).scan(clock.instant());

    assertThat(stoppedMails(mails)).hasSize(1);
    assertThat(stoppedMails(mails).getFirst()).contains("발생 후 복구", "자동 갱신을 멈췄던 건입니다");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aStoppedRenewalKeepsItsReasonEvenWhenTheSummaryWasEdited(boolean cleared) {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    jdbcTemplate.update(
        "UPDATE incident_log SET summary = ? WHERE id = ?",
        cleared ? null : "고객 확인 중",
        onlyStoppedIncident(office, "DETECTED"));
    end(office);
    List<MailMessage> mails = new ArrayList<>();

    alertsMailing(mails::add).scan(clock.instant());

    assertThat(stoppedMails(mails)).hasSize(1);
    String recovered = stoppedMails(mails).getFirst();
    assertThat(recovered).contains("자동 갱신을 멈췄던 건입니다").doesNotContain("null");
    if (!cleared) {
      assertThat(recovered).contains("고객 확인 중");
    }
  }

  @Test
  void anUnreadableMailHistoryLeavesThatIncidentOpenAndStillRecoversTheRest() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    onlyStoppedIncident(office, "DETECTED");
    end(office);
    String other = "[대사경보] AMOUNT_MISMATCH:order:cleared";
    jdbcTemplate.update(
        "INSERT INTO incident_log (title, affected_services, status, detected_at)"
            + " VALUES (?, ?, 'DETECTED', ?)",
        other,
        ReconciliationAlertService.AFFECTED_SERVICES,
        Timestamp.from(clock.instant()));
    JdbcClient unreadable = mock(JdbcClient.class, delegatesTo(jdbcClient));
    doThrow(new QueryTimeoutException("history"))
        .when(unreadable)
        .sql(contains("idempotency_key = :delivered"));
    List<MailMessage> mails = new ArrayList<>();

    new ReconciliationAlertService(
            unreadable, jobRuns, paymentGatewayRouter, mails::add, "ops@example.invalid")
        .scan(clock.instant());

    onlyStoppedIncident(office, "DETECTED");
    assertThat(stoppedMails(mails)).isEmpty();
    assertThat(
            count(
                "SELECT count(*) FROM incident_log WHERE title = ? AND status = 'RECOVERED'",
                other))
        .isEqualTo(1);

    alertsMailing(mails::add).scan(clock.instant());

    onlyStoppedIncident(office, "RECOVERED");
    assertThat(stoppedMails(mails)).hasSize(1);
  }

  private void end(Office office) {
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ENDED', ended_at = ? WHERE id = ?",
        Timestamp.from(clock.instant()),
        office.subscriptionId());
  }

  private ReconciliationAlertService alertsMailing(MailSender sender) {
    return new ReconciliationAlertService(
        jdbcClient, jobRuns, paymentGatewayRouter, sender, "ops@example.invalid");
  }

  private static List<String> stoppedMails(List<MailMessage> mails) {
    return mails.stream()
        .map(mail -> mail.subject() + "\n" + mail.body())
        .filter(text -> text.contains("LATE_FIRST_PAYMENT_RENEWAL_STOPPED"))
        .toList();
  }

  private long onlyStoppedIncident(Office office, String status) {
    List<Map<String, Object>> incidents =
        jdbcTemplate.queryForList(
            "SELECT id, status FROM incident_log WHERE title LIKE ?",
            "%LATE_FIRST_PAYMENT_RENEWAL_STOPPED:subscription:" + office.subscriptionId());
    assertThat(incidents).hasSize(1);
    assertThat(incidents.getFirst().get("status")).isEqualTo(status);
    return ((Number) incidents.getFirst().get("id")).longValue();
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 1})
  void aFirstPaymentStopsRenewalFromExactlyOneDayLate(long millisShort) {
    Office office = readyToPay();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(office.principal());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    Instant attemptedAt =
        jdbcTemplate
            .queryForObject("SELECT attempted_at FROM billing_charge_attempt", Timestamp.class)
            .toInstant();
    clock.pin(attemptedAt.plus(Duration.ofDays(1)).minusMillis(millisShort));
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    billingJob.runReconciliation();
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertRenewalStoppedAlert(office, millisShort == 0);

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(millisShort == 0 ? 1 : 2);
  }

  @Test
  void aRenewalApprovedAfterMoreThanADayRenewsAgainTheNextMonth() {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    billingJob.runRenewals(clock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    assertThat(paymentGateway.charges()).hasSize(2);
    String orderId = paymentGateway.charges().getLast().orderId();
    clock.runFrom(clock.instant().plus(Duration.ofDays(2)));
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    billingJob.runReconciliation();
    assertThat(currentPeriodEnd(office)).isAfter(clock.instant());
    assertThat(subscriptionCurrent.current(office.principal()).nextChargeAt()).isNotNull();
    assertRenewalStoppedAlert(office, false);

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(currentPeriodEnd(office)).isAfter(clock.instant());
  }

  private long consentRows() {
    return count("SELECT count(*) FROM billing_flat_rate_paid_consent")
        + count("SELECT count(*) FROM subscription_purchase_consent");
  }

  private void movePeriod(Office office, int days) {
    jdbcTemplate.update(
        "UPDATE subscription SET current_period_start = current_period_start"
            + " + make_interval(days => ?), current_period_end = current_period_end"
            + " + make_interval(days => ?), cycle_anchor_at = cycle_anchor_at"
            + " + make_interval(days => ?) WHERE id = ?",
        days,
        days,
        days,
        office.subscriptionId());
  }

  private void assertNoChargeAnnounced(StaffPrincipal principal) {
    var current = subscriptionCurrent.current(principal);
    assertThat(current.nextChargeAt()).isNull();
    assertThat(current.nextChargeAmount()).isNull();
  }

  private String paidMail(Office office) {
    return jdbcTemplate.queryForObject(
        "SELECT d.email_body FROM notification n JOIN notification_delivery d"
            + " ON d.notification_id = n.id WHERE n.office_id = ?"
            + " AND d.email_body LIKE '%첫 결제가 완료되었습니다%'",
        String.class, office.id());
  }

  @Test
  void aRenewalStoppedByALateFirstPaymentStillEndsWhenTheOwnerCancelled() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofDays(34));
    billingJob.runRenewals(clock.instant());
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        office.subscriptionId(),
        Timestamp.from(clock.instant().minusSeconds(60)),
        Timestamp.from(clock.instant().minusSeconds(30)),
        office.principal().membershipId());

    billingJob.runRenewals(clock.instant());

    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void aFirstPaymentApprovedWithinADayIsRenewedAsUsual() {
    Office office = readyToPay();
    approvedAfter(office, Duration.ofHours(23));
    assertRenewalStoppedAlert(office, false);
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));

    billingJob.runRenewals(clock.instant());

    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  private void approvedAfter(Office office, Duration held) {
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(office.principal());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    clock.runFrom(clock.instant().plus(held));
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    billingJob.runReconciliation();
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  private void assertRenewalStoppedAlert(Office office, boolean open) {
    reconciliationAlerts.scan(clock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM incident_log WHERE title LIKE ? AND status = 'DETECTED'",
                "%LATE_FIRST_PAYMENT_RENEWAL_STOPPED:subscription:" + office.subscriptionId()))
        .isEqualTo(open ? 1 : 0);
  }

  @Test
  void aCloseCommittedDuringAPromotionRequestLeavesNoContractOrConsent() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(600));
    var contract = promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer());
    assertBusiness(
        () -> whileClosing(office, () -> promotions.contract(principal, contract, null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();

    open(office);
    promotions.contract(principal, contract, null);
    registerCard(office);
    var consent = promotionConsent(promotions.status(principal, null));
    assertBusiness(
        () -> whileClosing(office, () -> promotions.consent(principal, consent, null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();

    open(office);
    promotions.consent(principal, consent, null);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
  }

  @Test
  void aReplacedCardIsShownAsNeedingANewConsentLikeTheFirstPayment() {
    Office general = readyToPay();
    assertThat(consentShown(general)).isTrue();
    replaceCard(general);
    assertThat(consentShown(general)).isFalse();
    conversions.consent(
        general.principal(), consent(conversions.status(general.principal())), null);
    assertThat(consentShown(general)).isTrue();
  }

  @Test
  void aReplacedCardIsShownAsNeedingANewPromotionConsent() {
    Office office = promotionConsentedBeforeMidnight();
    assertThat(consentShown(office)).isTrue();
    replaceCard(office);
    assertThat(consentShown(office)).isFalse();
    promotions.consent(
        office.principal(), promotionConsent(promotions.status(office.principal(), null)), null);
    assertThat(consentShown(office)).isTrue();
  }

  private boolean consentShown(Office office) {
    return subscriptionCurrent.current(office.principal()).readiness().hasValidConsent();
  }

  @Test
  void aHeldPaymentApprovedLaterIsAppliedOnceAndClosesItsEntry() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.runFrom(clock.instant().plus(Duration.ofDays(1)));
    orderMissing();
    assertStillHeld(principal, 1);
    String orderId = paymentGateway.charges().getFirst().orderId();
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    assertReleaseRefused("APPROVAL_FOUND", 2);

    assertThat(chargeService.reconcile(onlyInvoice())).isPresent();
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anOrderClosedByTheEarlierServerWithoutADecisionIsHeldListedAndClosed(boolean released) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    orderMissing();
    jdbcTemplate.update("DELETE FROM billing_reconciliation_entry");
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'FAILED', failure_category = 'OTHER',"
            + " failure_reason = 'NOT_FOUND', resolved_at = ?",
        Timestamp.from(clock.instant()));
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED'");

    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);
    assertHoldAlertOpen(onlyInvoice(), true);
    chargeService.recoverStaleProcessing(clock.instant());
    chargeService.recoverStaleProcessing(clock.instant());
    closeOrder(released);
    assertThat(attemptResults())
        .containsExactly(
            "FAILED:"
                + (released
                    ? FailureCategories.RELEASED_BY_OPERATOR
                    : FailureCategories.CLOSED_BY_INQUIRY));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT resolution_evidence FROM billing_reconciliation_entry", String.class))
        .contains("NOT_FOUND");
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aCanceledOrderIsNotReportedAsAnApprovalAfterItIsClosed(boolean released) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    paymentGateway.recordCanceledApproval(orderId, 39_000);
    long invoiceId = onlyInvoice();
    assertStillHeld(principal, 1);
    assertHoldAlertOpen(invoiceId, true);

    closeOrder(released);
    Instant closedAt = clock.instant();
    clock.runFrom(closedAt.plus(Duration.ofDays(1)));
    assertThat(reconciliation.run(TimeRules.displayDate(closedAt))).isTrue();
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);
    assertPaidOnceAsOf(office, paidFrom, 1);
  }

  @Test
  void aPaymentStillBeingSentIsNeverReleased() throws Exception {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    orderMissing();
    try (PaymentSendLock.Held held =
        paymentSendLock.hold(PaymentSendLock.billingInvoice(onlyInvoice()))) {
      assertReleaseRefused("SENDING");
      assertThat(chargeService.reconcile(onlyInvoice())).isEmpty();
      assertStillHeld(principal, 1);
      held.requireStillHeld();
    }
    releaseByOperator();
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @Test
  void anInvoiceOfAnEarlierDayIsNeverCharged() throws Exception {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    decline(() -> pay(principal), "REJECT_CARD_PAYMENT");
    long invoiceId = onlyInvoice();
    var terms = billingQueries.findFlatRateTerms(office.id()).orElseThrow();
    clock.runFrom(clock.instant().plus(Duration.ofDays(1)));

    assertBusiness(
        () ->
            chargeService.chargeFirstPayment(
                invoiceId,
                new FirstPaymentRequest(terms.contractId(), terms.priceRevision(), 39_000)),
        ErrorCode.QUOTE_SUPERSEDED);
    assertThat(paymentGateway.charges()).hasSize(1);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);
    assertPaidOnceAsOf(office, paidFrom, 1);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void anUnclearRenewalIsRetriedWithANewOrderOnlyAfterTheInquiryShowsNoApproval(boolean canceled) {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    paymentGateway.failWithCode("UNKNOWN");
    billingJob.runRenewals(clock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getLast().orderId();
    long invoiceId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE status = 'VERIFYING'", Long.class);

    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    assertThat(chargeService.reconcile(invoiceId)).isEmpty();
    billingJob.runRetries(clock.instant());
    clock.runFrom(clock.instant().plus(Duration.ofDays(1)));
    billingJob.runRenewals(clock.instant());
    billingJob.runRetries(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertHoldAlertOpen(invoiceId, true);

    if (canceled) {
      paymentGateway.recordCanceledApproval(orderId, 39_000);
    } else {
      paymentGateway.forgetOrder(orderId);
    }
    assertThat(chargeService.reconcile(invoiceId)).isPresent();
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
    assertHoldAlertOpen(invoiceId, false);
    assertThat(subscriptionStatus(office)).isEqualTo("PAST_DUE_GRACE");
    billingJob.runRetries(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(paymentGateway.charges().getLast().orderId()).isNotEqualTo(orderId);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  private void assertHoldAlertOpen(long invoiceId, boolean open) {
    reconciliationAlerts.scan(clock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM incident_log WHERE title LIKE ? AND status = 'DETECTED'",
                "%CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId))
        .isEqualTo(open ? 1 : 0);
  }

  private void releaseByOperator() {
    List<Long> open = jdbcTemplate.queryForList(UNRESOLVED_ENTRY_IDS, Long.class);
    assertThat(open).isNotEmpty();
    opsBilling.resolve(
        operatorId,
        open.getFirst(),
        new ReconciliationResolveRequest("승인 여부를 알 수 없었음", "결제대행사 거래 조회 확인", null));
    assertThat(count(UNRESOLVED_ENTRIES)).isZero();
  }

  private void assertReleaseRefused(String reason) {
    assertReleaseRefused(reason, 1);
  }

  private void assertReleaseRefused(String reason, int openEntries) {
    assertThatThrownBy(this::releaseByOperator)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
              assertThat(refused.getDetails()).containsEntry("reason", reason);
            });
    assertThat(count(UNRESOLVED_ENTRIES)).isEqualTo(openEntries);
  }

  private long onlyInvoice() {
    return jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
  }

  @Test
  void aRenewalWaitsForTheCardBeingReplacedAndNeverChargesIt() throws Exception {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));

    whileReplacingTheCard(
        office,
        () -> {
          billingJob.runRenewals(clock.instant());
          return null;
        });

    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(office)).isEqualTo("PAST_DUE_GRACE");
  }

  @Test
  void aConsentWaitsForTheCardBeingReplacedAndNeverCoversIt() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    FlatRatePaidConversionService.ConsentRequest consent = consent(conversions.status(principal));

    assertBusiness(
        () -> whileReplacingTheCard(office, () -> conversions.consent(principal, consent, null)),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
  }

  @Test
  void aRetryWaitsForTheCardBeingReplacedAndNeverChargesIt() throws Exception {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    billingJob.runRenewals(clock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    assertThat(paymentGateway.charges()).hasSize(2);
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));

    whileReplacingTheCard(
        office,
        () -> {
          billingJob.runRetries(clock.instant());
          return null;
        });

    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @Test
  void aPromotionStatementReadBeforeAnotherMaskedCardIsNeverAcceptedForIt() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(600));
    promotions.contract(
        principal,
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer()),
        null);
    registerCard(office);
    maskDigits(office);
    LaunchPaidPromotionService.ConsentRequest read =
        promotionConsent(promotions.status(principal, null));
    clock.runFrom(CUTOFF.minusSeconds(300));
    registerAnotherMaskedCard(office);

    assertBusiness(
        () -> promotions.consent(principal, read, null), ErrorCode.CONSENT_TERMS_MISMATCH);
    PromotionStatus current = promotions.status(principal, null);
    assertBusiness(
        () -> promotions.consent(principal, withoutCardTime(promotionConsent(current)), null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();
    promotions.consent(principal, promotionConsent(current), null);
    payPromotion(principal);
    assertThat(paymentGateway.charges())
        .singleElement()
        .returns("plain-billing-key-2", c -> c.billingKey());
  }

  @Test
  void aCardWithKnownDigitsIsConsentedByAScreenThatDoesNotSendItsRegistrationTime() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(600));
    promotions.contract(
        principal,
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer()),
        null);
    registerCard(office);
    LaunchPaidPromotionService.ConsentRequest request =
        withoutCardTime(promotionConsent(promotions.status(principal, null)));
    assertThat(objectMapper.valueToTree(request).has("expectedCardRegisteredAt")).isFalse();
    promotions.consent(principal, request, null);
    payPromotion(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  private static LaunchPaidPromotionService.ConsentRequest withoutCardTime(
      LaunchPaidPromotionService.ConsentRequest request) {
    return new LaunchPaidPromotionService.ConsentRequest(
        request.contractId(),
        request.termsVersion(),
        request.monthlyAmountWon(),
        request.firstPaymentAmountWon(),
        request.statementHash(),
        request.confirmed(),
        request.refundTermsAcknowledged());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theUpcomingPaymentMailNamesTheCardOnlyByDigitsThatAreKnown(boolean masked) {
    Office office = readyToPay();
    if (masked) {
      jdbcTemplate.update(
          "UPDATE billing_customer SET card_last4 = '159*' WHERE office_id = ?", office.id());
    }
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).minus(Duration.ofDays(3)));
    planNotices.runPaymentUpcomingNotices(clock.instant());

    String body =
        jdbcTemplate.queryForObject(
            "SELECT d.email_body FROM notification n JOIN notification_delivery d"
                + " ON d.notification_id = n.id WHERE n.office_id = ?"
                + " AND d.email_body LIKE '%자동 갱신됩니다%'",
            String.class, office.id());
    if (masked) {
      assertThat(body).contains("39,000원").doesNotContain("159").doesNotContain("끝자리");
    } else {
      assertThat(body).contains("39,000원", "결제수단은 국민카드 끝자리 1234");
    }
  }

  private void maskDigits(Office office) {
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = NULL WHERE office_id = ?", office.id());
  }

  private void registerAnotherMaskedCard(Office office) {
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = ?, billing_key_registered_at = ?"
            + " WHERE office_id = ?",
        billingKeyCipher.encrypt("plain-billing-key-2"),
        Timestamp.from(clock.instant()),
        office.id());
  }

  @Test
  void aDeclinedOwnerWhoPaysAfterMidnightIsServedFromThatDay() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(Instant.parse("2027-02-28T23:58:00+09:00"));
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    decline(() -> pay(principal), "REJECT_CARD_PAYMENT");

    Instant paidFrom = Instant.parse("2027-03-01T00:01:00+09:00");
    clock.runFrom(paidFrom);
    pay(principal);

    assertPaidOnceAsOf(office, paidFrom, 1);
    assertThat(TimeRules.displayDate(currentPeriodEnd(office))).isEqualTo("2027-04-01");
  }

  @Test
  void aConsentGivenWhileAnOrderIsHeldNeverReleasesIt() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    orderMissing();
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-reconsent", clock.instant().minusSeconds(5), true);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    assertStillHeld(principal, 1);

    releaseByOperator();
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);
    assertPaidOnceAsOf(office, paidFrom, 1);
    assertThat(paymentGateway.charges()).hasSize(2);
  }

  @Test
  void anInvoiceOfAnEarlierConsentIsNeverChargedAfterANewConsent() throws Exception {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    assertBusiness(() -> whileClosing(office, () -> paid(principal)), ErrorCode.FEATURE_NOT_OPEN);
    assertInvoicedWithoutAnyCharge(office);
    open(office);
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-reconsent", clock.instant().minusSeconds(5), true);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    long invoiceId = jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
    var terms = billingQueries.findFlatRateTerms(office.id()).orElseThrow();

    assertBusiness(
        () ->
            chargeService.chargeFirstPayment(
                invoiceId,
                new FirstPaymentRequest(terms.contractId(), terms.priceRevision(), 39_000)),
        ErrorCode.QUOTE_SUPERSEDED);
    assertThat(paymentGateway.charges()).isEmpty();
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void aConsentGivenAfterTheAttemptWasSavedStopsTheInvoiceOfTheEarlierConsent() {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    AtomicBoolean consented = new AtomicBoolean();
    doAnswer(
            call -> {
              if (count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'PROCESSING'")
                      == 1
                  && consented.compareAndSet(false, true)) {
                CompletableFuture.runAsync(
                        () -> {
                          new BillingFixtures(jdbcTemplate)
                              .purchaseTermsRevision(
                                  "v-reconsent", clock.instant().minusSeconds(5), true);
                          conversions.consent(
                              principal, consent(conversions.status(principal)), null);
                        })
                    .join();
              }
              return call.callRealMethod();
            })
        .when(advisoryLock)
        .lockForTransaction(startsWith("billing:subscription:"));

    assertBusiness(() -> pay(principal), ErrorCode.QUOTE_SUPERSEDED);

    assertThat(consented).isTrue();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(attemptResults()).containsExactly("FAILED:" + FailureCategories.NOT_SENT);
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);
    assertPaidOnceAsOf(office, paidFrom, 1);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @ParameterizedTest
  @CsvSource({"false,40", "true,40", "false,15", "true,15"})
  void aPaymentStoppedJustBeforeTheRequestIsSentOnlyWithinItsTime(boolean renewal, int seconds) {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    if (renewal) {
      pay(principal);
      clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    }
    int paid = paymentGateway.charges().size();
    doAnswer(
            call -> {
              clock.runFrom(clock.instant().plusSeconds(seconds));
              return call.callRealMethod();
            })
        .doCallRealMethod()
        .when(paymentGateway)
        .charge(any(), any());
    boolean late = seconds >= 30;

    if (renewal) {
      billingJob.runRenewals(clock.instant());
    } else if (late) {
      assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    } else {
      pay(principal);
    }

    assertThat(paymentGateway.charges()).hasSize(late ? paid : paid + 1);
    if (late) {
      assertThat(attemptResults()).contains("FAILED:" + FailureCategories.NOT_SENT);
      assertThat(count(UNRESOLVED_ENTRIES)).isZero();
      if (renewal) {
        billingJob.runRenewals(clock.instant());
      } else {
        pay(principal);
      }
    }
    assertThat(paymentGateway.charges()).hasSize(paid + 1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status <> 'PAID'"
                    + " AND status <> 'CANCELLED'"))
        .isZero();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'SUCCESS'"))
        .isEqualTo(paid + 1);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void aDeclinedPromotionPaidLaterTheSameDayKeepsItsWholePeriod(boolean approvedAtOnce) {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.plusSeconds(600));
    decline(() -> payPromotion(principal), "REJECT_CARD_COMPANY");
    Instant paidFrom = CUTOFF.plus(Duration.ofHours(9));
    clock.runFrom(paidFrom);
    Instant approvedAt =
        approvedAtOnce ? paidAndApprovedAtOnce(principal) : paidAndApprovedLater(principal);

    assertThat(approvedAt).isAfterOrEqualTo(paidFrom);
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit"
                    + " WHERE paid_period_starts_at = ? AND paid_period_ends_at ="
                    + " ((paid_period_starts_at AT TIME ZONE 'Asia/Seoul') + interval '1 month')"
                    + " AT TIME ZONE 'Asia/Seoul'",
                Timestamp.from(approvedAt)))
        .isEqualTo(1);
  }

  private Instant paidAndApprovedAtOnce(StaffPrincipal principal) {
    AtomicReference<Instant> approvedAt = new AtomicReference<>();
    doAnswer(
            call -> {
              PaymentResult approved = (PaymentResult) call.callRealMethod();
              approvedAt.set(clock.instant().truncatedTo(ChronoUnit.MICROS));
              return new PaymentResult(
                  approved.status(),
                  approved.paymentKey(),
                  approved.failureCode(),
                  approved.receiptUrl(),
                  approved.merchantId(),
                  approvedAt.get());
            })
        .when(paymentGateway)
        .charge(any(), any());
    payPromotion(principal);
    return approvedAt.get();
  }

  private Instant paidAndApprovedLater(StaffPrincipal principal) {
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payPromotion(principal);
    Instant approvedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
    clock.runFrom(approvedAt.plus(Duration.ofMinutes(5)));
    paymentGateway.resolve(
        paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED, approvedAt);
    assertThat(chargeService.reconcile(onlyInvoice())).isPresent();
    return approvedAt;
  }

  @Test
  void anOfficeClassifiedAsInternalTestNeverStartsOrPaysTheRegularPrice() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    Quote quote = acceptedQuote(principal);
    ConfirmRequest confirmation = confirmation(contracts.status(principal, quote.quoteId()));
    classify(office, "CLASSIFY");
    assertOverview(overview(principal), false, Reason.INTERNAL_TEST_OFFICE);
    assertRefused(
        () -> contracts.confirm(principal, confirmation, null),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.INTERNAL_TEST_OFFICE);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();

    classify(office, "RELEASE");
    contracts.confirm(principal, confirmation, null);
    registerCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    classify(office, "CLASSIFY");
    assertBusiness(() -> pay(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void anOfficeClassifiedAsInternalTestKeepsItsManualPromotionPayment() {
    Office office = promotionConsentedBeforeMidnight();
    classify(office, "CLASSIFY");
    payPromotion(office.principal());
    assertThat(paymentGateway.charges()).singleElement().returns(19_500L, c -> c.amount());
  }

  private void classify(Office office, String action) {
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, 'QA')",
        office.id(),
        action,
        operatorId);
  }

  private void assertPgOnlyListedOnce(String orderId, Instant businessTime, long pgAmount) {
    assertThat(
            opsBilling
                .reconciliation(
                    TimeRules.displayDate(businessTime).toString(),
                    "PG_ONLY",
                    null,
                    true,
                    PageQuery.of(null, null))
                .items())
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.pgOrderId()).isEqualTo(orderId);
              assertThat(item.pgAmount()).isEqualTo(pgAmount);
            });
  }

  @Test
  void aRevokedRegularPriceOfficeBuysAgainOnlyWithANewCardAndANewConsent() {
    settlement(true);
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    Quote quote = acceptedQuote(principal);
    ConfirmRequest confirmation = confirmation(contracts.status(principal, quote.quoteId()));
    withRegistration(office, "REVOKED");
    assertBusiness(
        () -> contracts.confirm(principal, confirmation, null), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    withRegistration(office, "APPROVED");
    contracts.confirm(principal, confirmation, null);
    registerCard(office);
    var firstConsent = consent(conversions.status(principal));
    withRegistration(office, "REVOKED");
    assertBusiness(
        () -> conversions.consent(principal, firstConsent, null), ErrorCode.FEATURE_NOT_OPEN);
    withRegistration(office, "APPROVED");
    conversions.consent(principal, firstConsent, null);
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(1);

    clock.runFrom(clock.instant().plus(Duration.ofDays(3)));
    revocations.revoke(operatorId, office.id(), new OpsOfficeRevokeRequest("test"));
    assertThat(subscriptionStatus(office)).isEqualTo("SUSPENDED");
    clock.runFrom(clock.instant().plus(Duration.ofDays(1)));
    revocations.reapprove(operatorId, office.id(), new OpsOfficeReapproveRequest("test"));

    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");
    assertThat(conversions.status(principal).state().name()).isEqualTo("CARD_REQUIRED");
    assertThat(overview(principal).nextAction()).isEqualTo(NextAction.REGISTER_CARD);
    assertThat(reapprovalRestart(principal)).isEqualTo(ReapprovalRestart.CARD_AND_CONSENT);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    billingJob.runAll(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);

    clock.runFrom(clock.instant().plusSeconds(60));
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = ? WHERE office_id = ?",
        Timestamp.from(clock.instant()),
        office.id());
    Conversion again = conversions.status(principal);
    assertThat(again.state().name()).isEqualTo("READY_FOR_CONSENT");
    assertThat(overview(principal).nextAction()).isEqualTo(NextAction.GIVE_CONSENT);
    assertThat(reapprovalRestart(principal)).isEqualTo(ReapprovalRestart.CONSENT);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    conversions.consent(principal, consent(again), null);
    assertThat(reapprovalRestart(principal)).isNull();
    pay(principal);

    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM refund_request WHERE status = 'RECEIVED'")).isEqualTo(1);
  }

  private ReapprovalRestart reapprovalRestart(StaffPrincipal principal) {
    return subscriptionCurrent.current(principal).readiness().reapprovalRestart();
  }

  private void reissue(boolean enabled) {
    ReflectionTestUtils.setField(billingContext, "overdueReissueEnabled", enabled);
  }

  private enum NoInvoice {
    TERMS_CHANGED,
    CARD_REMOVED
  }

  @ParameterizedTest
  @EnumSource(NoInvoice.class)
  void aRegularPriceOverdueWithoutAnInvoiceIsPaidOnceForItsOwnPeriodAfterANewConsent(
      NoInvoice cause) throws Exception {
    Office office = overdueWithoutAnInvoice(cause);
    StaffPrincipal principal = office.principal();
    Instant unpaidFrom = currentPeriodEnd(office);
    Instant unpaidTo = unpaidFrom.atZone(ZoneId.of("Asia/Seoul")).plusMonths(1).toInstant();
    clock.runFrom(unpaidFrom.plus(Duration.ofDays(3)));
    LocalDate startsOn = TimeRules.displayDate(unpaidFrom);
    ConfirmedRetryRequest confirmed = new ConfirmedRetryRequest(null, 39_000, startsOn);
    if (cause == NoInvoice.CARD_REMOVED) {
      registerCard(office);
    }

    assertBusiness(
        () -> directPayment.confirmedRetry(principal, confirmed), ErrorCode.FEATURE_NOT_OPEN);
    reissue(true);
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertThatThrownBy(() -> directPayment.confirmedRetry(principal, confirmed))
        .isInstanceOf(BusinessException.class);
    assertThatThrownBy(() -> directPayment.retryPayment(principal))
        .isInstanceOf(BusinessException.class);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isOne();

    conversions.consent(principal, consent(conversions.status(principal)), null);
    reissue(false);
    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    reissue(true);
    var shown = subscriptionCurrent.current(principal);
    assertThat(shown.canRetryPayment()).isTrue();
    assertThat(shown.retryPeriod().invoiceId()).isNull();
    assertThat(shown.retryPeriod().amount()).isEqualTo(39_000);
    assertThat(shown.retryPeriod().startsAt().toInstant()).isEqualTo(unpaidFrom);
    assertThat(shown.retryPeriod().endsAt().toInstant()).isEqualTo(unpaidTo);
    for (ConfirmedRetryRequest other :
        List.of(
            new ConfirmedRetryRequest(null, 39_001, startsOn),
            new ConfirmedRetryRequest(null, 39_000, startsOn.plusDays(1)))) {
      assertBusiness(
          () -> directPayment.confirmedRetry(principal, other), ErrorCode.QUOTE_SUPERSEDED);
    }
    assertThat(count("SELECT count(*) FROM billing_invoice")).isOne();
    assertThat(paymentGateway.charges()).hasSize(1);

    Callable<?> press = () -> directPayment.confirmedRetry(principal, confirmed);
    assertThat(race(press, press)).isEqualTo(1);

    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(currentPeriodEnd(office)).isEqualTo(unpaidTo);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(2);
    assertThat(paymentGateway.charges())
        .extracting(charge -> charge.amount())
        .containsExactly(39_000L, 39_000L);

    clock.runFrom(unpaidTo.plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void aRegularPriceOverdueWhosePeriodAlreadyEndedIsNeverInvoicedAgain() {
    Office office = overdueWithoutAnInvoice(NoInvoice.TERMS_CHANGED);
    StaffPrincipal principal = office.principal();
    Instant unpaidFrom = currentPeriodEnd(office);
    Instant unpaidTo = unpaidFrom.atZone(ZoneId.of("Asia/Seoul")).plusMonths(1).toInstant();
    reissue(true);
    clock.runFrom(unpaidTo.plusSeconds(60));
    conversions.consent(principal, consent(conversions.status(principal)), null);

    assertThat(subscriptionCurrent.current(principal).canRetryPayment()).isFalse();
    assertBusiness(
        () ->
            directPayment.confirmedRetry(
                principal,
                new ConfirmedRetryRequest(null, 39_000, TimeRules.displayDate(unpaidFrom))),
        ErrorCode.PAYMENT_METHOD_REQUIRED);

    assertThat(count("SELECT count(*) FROM billing_invoice")).isOne();
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  private Office overdueWithoutAnInvoice(NoInvoice cause) {
    Office office = readyToPay();
    pay(office.principal());
    if (cause == NoInvoice.TERMS_CHANGED) {
      new BillingFixtures(jdbcTemplate)
          .purchaseTermsRevision("v-reconsent", CUTOFF.plus(Duration.ofHours(1)), true);
    } else {
      jdbcTemplate.update("DELETE FROM billing_customer WHERE office_id = ?", office.id());
    }
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(subscriptionStatus(office)).isEqualTo("PAST_DUE_GRACE");
    assertThat(count("SELECT count(*) FROM billing_invoice")).isOne();
    assertThat(paymentGateway.charges()).hasSize(1);
    return office;
  }

  private void settlement(boolean enabled) {
    ReflectionTestUtils.setField(suspensions, "settlementEnabled", enabled);
    ReflectionTestUtils.setField(billingContext, "revokedOfficeSettlementEnabled", enabled);
  }

  private void withRegistration(Office office, String status) {
    boolean revoked = "REVOKED".equals(status);
    jdbcTemplate.update(
        "UPDATE office_registration SET status = ?, revoked_at = ?, revocation_reason = ?"
            + " WHERE resulting_office_id = ?",
        status,
        revoked ? Timestamp.from(clock.instant()) : null,
        revoked ? "test" : null,
        office.id());
  }

  void anOfficeEndedForNonpaymentStillPaysAgainOnItsFormerContractAndConsent() {
    Office office = endedForNonpayment();
    StaffPrincipal principal = office.principal();
    List<Map<String, Object>> given = storedConsents(office);
    int charges = paymentGateway.charges().size();

    clock.runFrom(clock.instant().plus(Duration.ofDays(29)));
    directPayment.retryPayment(principal);

    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(charges + 1);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(storedConsents(office)).isEqualTo(given);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
  }

  @Test
  void anOfficeEndedForNonpaymentCannotPayAgainAfterThirtyDays() {
    Office office = endedForNonpayment();
    int charges = paymentGateway.charges().size();

    clock.runFrom(clock.instant().plus(Duration.ofDays(30)));

    assertBusiness(
        () -> directPayment.retryPayment(office.principal()), ErrorCode.INVALID_TRANSITION);
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    assertThat(paymentGateway.charges()).hasSize(charges);
  }

  @Test
  void anEndedOfficeIsNotOfferedANewContractUntilItsResubscriptionIsOpened() {
    Office office = endedForNonpayment();
    StaffPrincipal principal = office.principal();
    Quote quote = acceptedQuote(principal);

    ContractStatus unchanged = contracts.status(principal, quote.quoteId());
    assertThat(unchanged.offer()).isNull();
    assertThat(unchanged.contract()).isNotNull();
    assertOverview(unchanged.generalFirstPaid(), false, Reason.SUBSCRIPTION_NOT_ELIGIBLE);
    assertBusiness(
        () -> contracts.confirm(principal, unsupported(quote), null), ErrorCode.INVALID_TRANSITION);
    assertThat(conversions.status(principal).state())
        .isEqualTo(FlatRatePaidConversionService.State.NOT_AVAILABLE);
    assertBusiness(() -> pay(principal), ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract_closure")).isZero();
  }

  @Test
  void aResubscribedOfficePaysOnlyOnItsNewContractAndConsent() {
    Office office = endedForNonpayment();
    StaffPrincipal principal = office.principal();
    int charges = paymentGateway.charges().size();
    openResubscription(office);

    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.INVALID_TRANSITION);
    assertOverview(overview(principal), true, Reason.QUOTE_REQUIRED);
    contractAgain(office);
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
    assertThatThrownBy(() -> pay(principal)).isInstanceOf(BusinessException.class);
    assertBusiness(() -> directPayment.retryPayment(principal), ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.charges()).hasSize(charges);

    conversions.consent(principal, consent(conversions.status(principal)), null);
    assertThat(overview(principal))
        .isEqualTo(new GeneralFirstPaid(true, true, null, NextAction.PAY));
    Instant paidFrom = clock.instant().minusSeconds(1);
    pay(principal);

    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(charges + 1);
    assertThat(currentPeriodEnd(office))
        .isBetween(paidFrom.plus(Duration.ofDays(28)), paidFrom.plus(Duration.ofDays(32)));
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract c JOIN"
                    + " billing_flat_rate_contract_closure x ON x.contract_id = c.id"
                    + " WHERE c.contract_round = 1"))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract WHERE contract_round = 2"))
        .isEqualTo(1);
    assertBusiness(() -> pay(principal), ErrorCode.INVALID_TRANSITION);

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(charges + 2);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void aCancellationBeforeResubscribingDoesNotEndTheNewSubscription() {
    Office office = readyToPay();
    pay(office.principal());
    endByCancellation(office);
    openResubscription(office);
    contractAgain(office);
    conversions.consent(office.principal(), consent(conversions.status(office.principal())), null);
    pay(office.principal());

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());

    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).hasSize(3).allMatch(charge -> charge.amount() == 39_000);
    endByCancellation(office);
    assertOverview(overview(office.principal()), true, Reason.QUOTE_REQUIRED);
  }

  @Test
  void aPromotionOfficeResubscribesAtTheRegularPriceWithoutAnotherBenefit() {
    Office office = promotionConsentedBeforeMidnight();
    payPromotion(office.principal());
    endByCancellation(office);
    openResubscription(office);
    contractAgain(office);
    conversions.consent(office.principal(), consent(conversions.status(office.principal())), null);
    Instant paidFrom = clock.instant();
    pay(office.principal());

    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(currentPeriodEnd(office)).isBefore(paidFrom.plus(Duration.ofDays(32)));
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isEqualTo(1);
    assertThat(promotions.status(office.principal(), PlanCode.PERSONAL).offer()).isNull();

    int charges = paymentGateway.charges().size();
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(charges + 1);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void resubscribingIsRefusedThirtyDaysAfterTheEnd() {
    Office office = endedForNonpayment();
    StaffPrincipal principal = office.principal();
    openResubscription(office);
    contractAgain(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    int charges = paymentGateway.charges().size();

    clock.runFrom(clock.instant().plus(Duration.ofDays(30)));

    assertOverview(overview(principal), false, Reason.SUBSCRIPTION_NOT_ELIGIBLE);
    assertBusiness(() -> pay(principal), ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.charges()).hasSize(charges);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void aHeldOrderOfTheEndedSubscriptionBlocksTheNewContractAndItsApprovalNeverJoinsIt(
      boolean afterTheNewPayment) throws Exception {
    Office office = readyToPay();
    StaffPrincipal principal = office.principal();
    pay(principal);
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    billingJob.runRenewals(clock.instant());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getLast().orderId();
    long heldInvoice =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE status = 'VERIFYING'", Long.class);
    cancelNow(office);
    openResubscription(office);

    assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);
    Quote quote = acceptedQuote(principal);
    assertThatThrownBy(() -> contracts.confirm(principal, unsupported(quote), null))
        .isInstanceOf(BusinessException.class);
    assertBusiness(
        () ->
            transactionTemplate.execute(
                status ->
                    ReflectionTestUtils.<Integer>invokeMethod(
                        resubscriptions,
                        "closeEarlierContracts",
                        principal,
                        office.subscriptionId())),
        ErrorCode.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract_closure")).isZero();
    assertThat(invoiceStatus(heldInvoice)).isEqualTo("VERIFYING");

    clock.runFrom(clock.instant().plus(Duration.ofHours(2)));
    paymentGateway.forgetOrder(orderId);
    assertThat(chargeService.reconcile(heldInvoice)).isEmpty();
    releaseByOperator();
    assertThat(invoiceStatus(heldInvoice)).isEqualTo("FAILED");
    List<Map<String, Object>> settled = attemptsAndPaidInvoices();
    contractAgain(office);
    assertThat(invoiceStatus(heldInvoice)).isEqualTo("CANCELLED");
    assertThat(attemptsAndPaidInvoices()).isEqualTo(settled);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    if (!afterTheNewPayment) {
      paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
      assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
      assertThat(paymentGateway.charges()).hasSize(2);
      assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
      assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);
    } else {
      pay(principal);
      Instant periodEnd = currentPeriodEnd(office);
      approveDaysLater(orderId, false);
      assertThat(paymentGateway.charges()).hasSize(3);
      assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
      assertThat(currentPeriodEnd(office)).isEqualTo(periodEnd);
    }
    assertThat(invoiceStatus(heldInvoice)).isEqualTo("CANCELLED");
    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
                    + " AND resolved_at IS NULL AND invoice_id = ?",
                heldInvoice))
        .isEqualTo(1);
    assertHoldAlertOpen(heldInvoice, true);
  }

  @ParameterizedTest
  @ValueSource(ints = {23, 25})
  void aResubscriptionPaymentStopsRenewalOnlyWhenItIsApprovedMoreThanADayLate(int hours) {
    Office office = endedForNonpayment();
    StaffPrincipal principal = office.principal();
    openResubscription(office);
    contractAgain(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    int charges = paymentGateway.charges().size();
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);

    clock.runFrom(clock.instant().plus(Duration.ofHours(hours)));
    String orderId = paymentGateway.charges().getLast().orderId();
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 39_000);
    billingJob.runReconciliation();
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    boolean late = hours > 24;
    assertRenewalStoppedAlert(office, late);

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(late ? charges : charges + 1);
  }

  @Test
  void aFormerFreePeriodAndItsLateFirstPaymentNeverStopTheRenewalOfANewContract() {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    payPromotion(principal);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    String orderId = paymentGateway.charges().getFirst().orderId();
    clock.runFrom(clock.instant().plus(Duration.ofDays(20)));
    paymentGateway.recordApproval(orderId, "stub-payment-" + orderId, 19_500);
    billingJob.runReconciliation();
    assertRenewalStoppedAlert(office, true);
    Instant freeUntil = currentPeriodEnd(office);
    ReflectionTestUtils.setField(refundEnds, "enabled", true);
    long refundId =
        refundRequests
            .create(
                principal,
                new RefundRequestCreateRequest(
                    onlyInvoice(), RefundReasonCode.FIRST_PAYMENT_FULL_REFUND, null, null))
            .body()
            .refundId();
    long refundOperator = new BillingFixtures(jdbcTemplate).creatorOperator();
    refundProcessing.review(refundId, refundOperator, new ReviewCommand(true, null, null, null));
    refundProcessing.execute(refundId, refundOperator);
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    openResubscription(office);
    contractAgain(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    pay(principal);

    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
    assertThat(currentPeriodEnd(office)).isBefore(freeUntil);
    assertRenewalStoppedAlert(office, false);
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(paymentGateway.charges().getLast().amount()).isEqualTo(39_000);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void aFreePeriodThatWasPromisedAndNotRefundedIsNeverReplacedByAPaidContract() {
    Office office = promotionConsentedBeforeMidnight();
    StaffPrincipal principal = office.principal();
    payPromotion(principal);
    clock.runFrom(clock.instant().plus(Duration.ofDays(40)));
    transactionTemplate.executeWithoutResult(
        status ->
            subscriptionRepository
                .findById(office.subscriptionId())
                .orElseThrow()
                .end(clock.instant()));
    openResubscription(office);

    assertOverview(overview(principal), false, Reason.ELIGIBILITY_UNDER_REVIEW);
    Quote quote = acceptedQuote(principal);
    assertThatThrownBy(() -> contracts.confirm(principal, unsupported(quote), null))
        .isInstanceOf(BusinessException.class);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract_closure")).isZero();
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void anOfficeWhoseApprovalWasRevokedNeverResubscribesUntilItIsApprovedAgain() {
    Office office = endedForNonpayment();
    openResubscription(office);
    StaffPrincipal principal = office.principal();
    approval(office, false);

    assertOverview(overview(principal), false, Reason.ELIGIBILITY_UNDER_REVIEW);
    Quote quote = acceptedQuote(principal);
    assertThatThrownBy(() -> contracts.confirm(principal, unsupported(quote), null))
        .isInstanceOf(BusinessException.class);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract_closure")).isZero();

    approval(office, true);
    contracts.confirm(principal, confirmation(contracts.status(principal, quote.quoteId())), null);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    approval(office, false);
    int charges = paymentGateway.charges().size();
    assertBusiness(() -> pay(principal), ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.charges()).hasSize(charges);
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");

    approval(office, true);
    pay(principal);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  private void approval(Office office, boolean approved) {
    jdbcTemplate.update(
        approved
            ? "UPDATE office_registration SET status = 'APPROVED', revoked_at = NULL,"
                + " revocation_reason = NULL WHERE resulting_office_id = ?"
            : "UPDATE office_registration SET status = 'REVOKED', revoked_at = now(),"
                + " revocation_reason = '합성' WHERE resulting_office_id = ?",
        office.id());
  }

  private void cancelNow(Office office) throws Exception {
    Cookie session =
        sessions.cookie(
            sessions.createMemberSession(office.principal(), clock.instant(), clock.instant()));
    setSessionAttribute(
        session, StepUpState.STEP_UP_UNTIL_ATTRIBUTE, clock.instant().plusSeconds(300));
    post("/api/subscriptions/cancel", "", session).andExpect(status().isOk());
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
  }

  private String invoiceStatus(long invoiceId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId);
  }

  private List<Map<String, Object>> attemptsAndPaidInvoices() {
    return jdbcTemplate.queryForList(
        "SELECT to_jsonb(a)::text AS row FROM billing_charge_attempt a UNION ALL"
            + " SELECT to_jsonb(i)::text FROM billing_invoice i WHERE i.paid_at IS NOT NULL"
            + " ORDER BY 1");
  }

  private void openResubscription(Office office) {
    ReflectionTestUtils.setField(resubscriptions, "officeIds", Set.of(office.id()));
  }

  private void contractAgain(Office office) {
    Quote quote = acceptedQuote(office.principal());
    contracts.confirm(
        office.principal(),
        confirmation(contracts.status(office.principal(), quote.quoteId())),
        null);
  }

  private void endByCancellation(Office office) {
    Instant periodEnd = currentPeriodEnd(office);
    jdbcTemplate.update(
        "INSERT INTO subscription_cancellation (subscription_id, requested_at, effective_at,"
            + " cancelled_by_membership_id) VALUES (?, ?, ?, ?)",
        office.subscriptionId(),
        Timestamp.from(clock.instant()),
        Timestamp.from(periodEnd),
        office.principal().membershipId());
    clock.runFrom(periodEnd.plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
  }

  private Office endedForNonpayment() {
    Office office = readyToPay();
    pay(office.principal());
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    paymentGateway.respondWith(PaymentStatus.FAILED);
    paymentGateway.failWithCode("REJECT_CARD_COMPANY");
    billingJob.runRenewals(clock.instant());
    assertThat(subscriptionStatus(office)).isEqualTo("PAST_DUE_GRACE");
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    clock.runFrom(clock.instant().plus(Duration.ofDays(30)));
    billingJob.runDelinquency(clock.instant());
    assertThat(subscriptionStatus(office)).isEqualTo("ENDED");
    return office;
  }

  private Office readyToPay() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    confirmedWithCard(office);
    conversions.consent(office.principal(), consent(conversions.status(office.principal())), null);
    return office;
  }

  private void orderMissing() {
    paymentGateway.forgetOrder(paymentGateway.charges().getLast().orderId());
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
  }

  private void assertStillHeld(StaffPrincipal principal, int charges) {
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    assertThat(paymentGateway.charges()).hasSize(charges);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'VERIFYING'"))
        .isEqualTo(1);
    assertThat(count(UNRESOLVED_ENTRIES)).isEqualTo(1);
    assertOverview(overview(principal), false, Reason.PAYMENT_VERIFYING);
  }

  private void decline(ThrowingCallable payment, String code) {
    paymentGateway.respondWith(PaymentStatus.FAILED);
    paymentGateway.failWithCode(code);
    assertBusiness(payment, ErrorCode.PAYMENT_FAILED);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
  }

  private void assertPaidOnceAsOf(Office office, Instant paidFrom, int attemptsOnCancelled) {
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice i WHERE i.status = 'CANCELLED' AND ? ="
                    + " (SELECT count(*) FROM billing_charge_attempt a WHERE a.invoice_id = i.id)",
                attemptsOnCancelled))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID'"
                    + " AND billing_period_start >= ? AND purchase_consent_id ="
                    + " (SELECT max(id) FROM subscription_purchase_consent)",
                Timestamp.from(paidFrom)))
        .isEqualTo(1);
    assertThat(currentPeriodEnd(office)).isAfter(paidFrom.plus(Duration.ofDays(27)));
  }

  private Office promotionConsentedBeforeMidnight() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(60));
    promotions.contract(
        principal,
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer()),
        null);
    registerCard(office);
    promotions.consent(principal, promotionConsent(promotions.status(principal, null)), null);
    return office;
  }

  @Test
  void aRepeatedOpenAndANewContractNeverWaitForEachOther() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    ConfirmRequest confirmation =
        confirmation(contracts.status(principal, acceptedQuote(principal).quoteId()));
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> contract =
          transactionTemplate.execute(
              tx -> {
                jdbcTemplate.queryForList(
                    "SELECT id FROM office_registration WHERE resulting_office_id = ? FOR UPDATE",
                    office.id());
                Future<?> running =
                    pool.submit(() -> contracts.confirm(principal, confirmation, null));
                awaitBlockedOrResult(running);
                hold(openingLock(office));
                return running;
              });
      contract.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
  }

  private void awaitBlockedOrResult(Future<?> running) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!running.isDone()
        && count(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                    + " AND cardinality(pg_blocking_pids(pid)) > 0")
            == 0) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  @Test
  void aCardWhoseDigitsAreUnknownOrUntrustedIsStillConsentedAndPaid() {
    publishPrices();
    pauseGeneralWindow();
    for (boolean storedBeforeTheFix : List.of(false, true)) {
      Office office = office();
      open(office);
      StaffPrincipal principal = office.principal();
      confirmedWithCard(office);
      if (storedBeforeTheFix) {
        jdbcTemplate.update(
            "UPDATE billing_customer SET card_last4 = '2159', billing_key_registered_at = ?"
                + " WHERE office_id = ?",
            Timestamp.from(Instant.parse("2026-11-20T00:00:00Z")),
            office.id());
      } else {
        jdbcTemplate.update(
            "UPDATE billing_customer SET card_last4 = NULL WHERE office_id = ?", office.id());
      }

      assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
      assertThat(subscriptionCurrent.current(principal).paymentMethod().cardLast4()).isNull();
      Conversion ready = conversions.status(principal);
      assertThat(ready.statement())
          .contains("대표가 등록한 카드로 첫 결제를 직접 승인하고")
          .doesNotContain("2159")
          .doesNotContain("끝 네 자리");
      conversions.consent(principal, consent(ready), null);
      pay(principal);
      assertThat(noticesTo(office)).contains("첫 결제가 완료되었습니다").doesNotContain("끝자리");
    }
    assertThat(paymentGateway.charges()).hasSize(2).allMatch(charge -> charge.amount() == 39_000);
  }

  @Test
  void theSuccessNoticeNeverNamesACardRegisteredAfterTheCharge() {
    publishPrices();
    pauseGeneralWindow();
    Office unchanged = office();
    open(unchanged);
    confirmedWithCard(unchanged);
    conversions.consent(
        unchanged.principal(), consent(conversions.status(unchanged.principal())), null);
    pay(unchanged.principal());
    assertThat(noticesTo(unchanged)).contains("결제수단 국민카드 끝자리 1234");

    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    replaceCard(office);

    clock.runFrom(clock.instant().plus(Duration.ofMinutes(5)));
    paymentGateway.resolve(paymentGateway.charges().getLast().orderId(), PaymentStatus.SUCCEEDED);
    long invoiceId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE office_id = ?", Long.class, office.id());
    assertThat(chargeService.reconcile(invoiceId)).isPresent();

    assertThat(noticesTo(office))
        .contains("첫 결제가 완료되었습니다")
        .doesNotContain("끝자리")
        .doesNotContain("신한카드");
  }

  private String noticesTo(Office office) {
    return String.join(
        "\n",
        jdbcTemplate.queryForList(
            "SELECT concat_ws(' ', n.message, d.email_subject, d.email_body) FROM notification n"
                + " LEFT JOIN notification_delivery d ON d.notification_id = n.id"
                + " WHERE n.office_id = ?",
            String.class,
            office.id()));
  }

  private void whileReplacingTheCard(Office office, Callable<?> request) throws Exception {
    String lock = "billing:customer:" + office.id();
    whileHolding(lock, () -> hold(lock), request, () -> replaceCard(office));
  }

  private void replaceCard(Office office) {
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = ?, billing_key_registered_at = ?,"
            + " card_issuer = '신한카드', card_last4 = '9876' WHERE office_id = ?",
        billingKeyCipher.encrypt("plain-billing-key-2"),
        Timestamp.from(clock.instant()),
        office.id());
  }

  @Test
  void aSpecialProposalBeingRecordedStopsTheRegularPriceContract() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    long proposer = operator("Benefit proposer", OperatorRole.OPS).id();
    for (boolean alreadyRecorded : List.of(false, true)) {
      Office office = office();
      open(office);
      StaffPrincipal principal = office.principal();
      ConfirmRequest confirmation =
          confirmation(contracts.status(principal, acceptedQuote(principal).quoteId()));
      if (alreadyRecorded) {
        assertThat(enrollments.recordWithoutBenefit(office.id())).isTrue();
      }

      assertRefused(
          () ->
              whileHolding(
                  identityLock(office),
                  () -> targets.propose(proposer, identity(office)),
                  () -> contracts.confirm(principal, confirmation, null),
                  () -> {}),
          ErrorCode.INVALID_TRANSITION,
          Reason.ELIGIBILITY_UNDER_REVIEW);
    }
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_target")).isEqualTo(2);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
  }

  @Test
  void aSpecialProposalWaitsForARunningContractAndThenBlocksItsCharge() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    long proposer = operator("Benefit proposer", OperatorRole.OPS).id();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    ConfirmRequest confirmation =
        confirmation(contracts.status(principal, acceptedQuote(principal).quoteId()));

    runsOnlyAfter(
        identityLock(office),
        () -> contracts.confirm(principal, confirmation, null),
        () -> targets.propose(proposer, identity(office)));

    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_target")).isEqualTo(1);
    registerCard(office);
    assertOverview(overview(principal), false, Reason.ELIGIBILITY_UNDER_REVIEW);
    assertBusiness(() -> pay(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void anOfficeLargerThanEveryPublishedPlanIsSentToSupport() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    for (int seats = 2; seats <= 5; seats++) {
      addDeputy(office);
    }
    assertOverview(overview(office.principal()), true, Reason.QUOTE_REQUIRED);

    addDeputy(office);
    GeneralFirstPaid larger = overview(office.principal());
    assertOverview(larger, false, Reason.NO_PLAN_FOR_SEATS);
    assertThat(larger.nextAction()).isEqualTo(NextAction.CONTACT_SUPPORT);
    assertBusiness(
        () -> quotes.create(office.principal(), new QuoteRequest(PlanCode.BUSINESS), null),
        ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
  }

  @Test
  void theBenefitJobAndTheContractRecordTheSameOfficeWithoutADeadlock() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    ConfirmRequest confirmation =
        confirmation(contracts.status(principal, acceptedQuote(principal).quoteId()));
    LaunchPromotionEnrollmentService job =
        new LaunchPromotionEnrollmentService(jdbcClient, clock, true, "");

    whilePolicyLocked(
        () -> contracts.confirm(principal, confirmation, null),
        () ->
            assertThat(job.observeVerifiedOffice(office.id(), null))
                .get()
                .returns(LaunchPromotionEnrollmentService.Status.INELIGIBLE, e -> e.status()));

    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
  }

  @Test
  void aBenefitApprovedDuringTheContractIsKept() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    ConfirmRequest confirmation =
        confirmation(contracts.status(principal, acceptedQuote(principal).quoteId()));
    long approver = operator("Benefit approver", OperatorRole.BILLING).id();

    assertRefused(
        () ->
            whilePolicyLocked(
                () -> contracts.confirm(principal, confirmation, null),
                () -> {
                  proposeSpecialBenefit(office);
                  jdbcTemplate.update(
                      "UPDATE billing_launch_promotion_target SET approved_by_operator_id = ?",
                      approver);
                }),
        ErrorCode.INVALID_TRANSITION,
        Reason.ELIGIBILITY_UNDER_REVIEW);

    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    LaunchPromotionEnrollmentService job =
        new LaunchPromotionEnrollmentService(jdbcClient, clock, true, "");
    Optional<LaunchPromotionEnrollmentService.Enrollment> kept =
        transactionTemplate.execute(tx -> job.observeVerifiedOffice(office.id(), null));
    assertThat(kept)
        .get()
        .returns(LaunchPromotionPolicy.Offer.OUTREACH, e -> e.offer())
        .returns(3, e -> e.freeMonths());
  }

  @Test
  void onlyTermsThatNeedANewConsentSendTheOwnerBackToTheConsentStep() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    BillingFixtures fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.purchaseTermsRevision("v-notice", clock.instant().minusSeconds(20), false);
    assertThat(overview(principal))
        .isEqualTo(new GeneralFirstPaid(true, true, null, NextAction.PAY));

    fixtures.purchaseTermsRevision("v-reconsent", clock.instant().minusSeconds(5), true);
    GeneralFirstPaid stale = overview(principal);
    assertOverview(stale, true, Reason.CONSENT_REQUIRED);
    assertThat(stale.nextAction()).isEqualTo(NextAction.GIVE_CONSENT);
    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(FlatRatePaidConversionService.State.READY_FOR_CONSENT);
    assertThat(ready.termsVersion()).isEqualTo("v-reconsent");
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).isEmpty();

    conversions.consent(principal, consent(ready), null);
    assertThat(overview(principal).firstPaymentReady()).isTrue();
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void theConversionReadAfterATermsRevisionIsAcceptedAsItWasShown(boolean reconsentRequired) {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    Conversion first = conversions.consent(principal, consent(conversions.status(principal)), null);
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-next", clock.instant().minusSeconds(5), reconsentRequired);

    Conversion shown = conversions.status(principal);
    assertThat(shown.state())
        .isEqualTo(
            reconsentRequired
                ? FlatRatePaidConversionService.State.READY_FOR_CONSENT
                : FlatRatePaidConversionService.State.CONSENTED);
    assertThat(shown.termsVersion()).isEqualTo(reconsentRequired ? "v-next" : first.termsVersion());
    if (!reconsentRequired) {
      assertThat(shown.statement()).isEqualTo(first.statement());
      assertThat(shown.statementHash()).isEqualTo(first.statementHash());
      assertThat(shown.termsContentHash()).isEqualTo(first.termsContentHash());
      assertThat(shown.checkItems()).isEqualTo(first.checkItems());
    }
    Conversion agreed = conversions.consent(principal, consent(shown), null);

    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent"))
        .isEqualTo(reconsentRequired ? 2 : 1);
    assertThat(agreed.state()).isEqualTo(FlatRatePaidConversionService.State.CONSENTED);
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  @Test
  void aKeptPromotionAlsoAsksForANewConsentBeforeItsFirstPayment() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(60));
    promotions.contract(
        principal,
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer()),
        null);
    registerCard(office);
    promotions.consent(principal, promotionConsent(promotions.status(principal, null)), null);

    clock.runFrom(CUTOFF.plusSeconds(60));
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-reconsent", clock.instant().minusSeconds(5), true);
    PromotionStatus stale = promotions.status(principal, null);
    assertThat(stale.state()).isEqualTo(LaunchPaidPromotionService.State.READY_FOR_CONSENT);
    assertBusiness(() -> payPromotion(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);

    promotions.consent(principal, promotionConsent(stale), null);
    payPromotion(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(19_500L, c -> c.amount());
  }

  @Test
  void aCardOrASwitchThatCannotChargeIsNeverShownAsReadyToPay() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    ReflectionTestUtils.setField(
        guard,
        "billingProperties",
        new BillingProperties(1000, Duration.ofMinutes(15), false, "", "", List.of()));
    assertOverview(overview(principal), false, Reason.OFFICE_NOT_OPENED);
    assertThatThrownBy(() -> pay(principal)).isInstanceOf(BusinessException.class);
    ReflectionTestUtils.setField(
        guard,
        "billingProperties",
        new BillingProperties(1000, Duration.ofMinutes(15), true, "", "", List.of()));
    assertThat(overview(principal).firstPaymentReady()).isTrue();

    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = ?, billing_key_pg_environment ="
            + " 'LIVE', billing_key_pg_merchant_id = 'live-merchant',"
            + " billing_key_pg_credential_ref = 'live-credential' WHERE office_id = ?",
        billingKeyCipher.encrypt("plain-billing-key-live"),
        office.id());
    assertOverview(overview(principal), true, Reason.CARD_REQUIRED);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void theLastSecondBelongsToThePromotionAndMidnightBelongsToTheRegularPrice() {
    publishPrices();
    pauseGeneralWindow();
    Office last = office();
    Office late = office();
    open(last);
    open(late);

    clock.pin(CUTOFF.minusSeconds(1));
    Quote beforeMidnight = acceptedQuote(late.principal());
    assertOverview(overview(late.principal()), false, Reason.PROMOTION_AVAILABLE);
    assertThat(contracts.status(late.principal(), beforeMidnight.quoteId()).offer()).isNull();
    LaunchPaidPromotionService.Offer lateOffer =
        promotions.status(late.principal(), PlanCode.PERSONAL).offer();
    PromotionStatus applied =
        promotions.contract(
            last.principal(),
            promotionContract(promotions.status(last.principal(), PlanCode.PERSONAL).offer()),
            "last-second");
    assertThat(applied.contract()).isNotNull();

    clock.pin(CUTOFF);
    assertThat(promotions.status(late.principal(), PlanCode.PERSONAL).unavailableReason())
        .isEqualTo("APPLICATION_CLOSED");
    assertBusiness(
        () -> promotions.contract(late.principal(), promotionContract(lateOffer), "late"),
        ErrorCode.INVALID_TRANSITION);
    ContractStatus regular = contracts.status(late.principal(), beforeMidnight.quoteId());
    assertOverview(regular.generalFirstPaid(), true, Reason.CONTRACT_REQUIRED);
    contracts.confirm(late.principal(), confirmation(regular), null);
    clock.runFrom(CUTOFF.plusSeconds(1));
    registerCard(late);
    conversions.consent(late.principal(), consent(conversions.status(late.principal())), null);
    pay(late.principal());
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isEqualTo(1);
  }

  @Test
  void theLastSecondOfJanuaryBelongsToTheOneMonthOfferAndFebruaryToTheRegularPrice() {
    publishPrices();
    pauseGeneralWindow();
    seedPaidPromotion(JANUARY_OFFER, FEBRUARY, 1);
    Office last = office();
    Office late = office();
    open(last);
    open(late);

    clock.pin(FEBRUARY.minusSeconds(1));
    Quote beforeMidnight = acceptedQuote(late.principal());
    assertOverview(overview(late.principal()), false, Reason.PROMOTION_AVAILABLE);
    LaunchPaidPromotionService.Offer lateOffer =
        promotions.status(late.principal(), PlanCode.PERSONAL).offer();
    assertThat(lateOffer.freeMonths()).isOne();
    assertThat(lateOffer.firstPaymentAmountWon()).isEqualTo(19_500);
    promotions.contract(
        last.principal(),
        promotionContract(promotions.status(last.principal(), PlanCode.PERSONAL).offer()),
        "last-second-of-january");

    clock.pin(FEBRUARY);
    assertThat(promotions.status(late.principal(), PlanCode.PERSONAL).unavailableReason())
        .isEqualTo("APPLICATION_CLOSED");
    assertBusiness(
        () -> promotions.contract(late.principal(), promotionContract(lateOffer), "late-january"),
        ErrorCode.INVALID_TRANSITION);
    ContractStatus regular = contracts.status(late.principal(), beforeMidnight.quoteId());
    assertOverview(regular.generalFirstPaid(), true, Reason.CONTRACT_REQUIRED);
    contracts.confirm(late.principal(), confirmation(regular), null);
    clock.runFrom(FEBRUARY.plusSeconds(1));
    registerCard(late);
    conversions.consent(late.principal(), consent(conversions.status(late.principal())), null);
    pay(late.principal());
    registerCard(last);
    promotions.consent(
        last.principal(), promotionConsent(promotions.status(last.principal(), null)), null);
    payPromotion(last.principal());

    assertThat(paymentGateway.charges())
        .extracting(charge -> charge.amount())
        .containsExactly(39_000L, 19_500L);
    assertThat(TimeRules.displayDate(currentPeriodEnd(late))).isEqualTo("2027-03-01");
    assertThat(TimeRules.displayDate(currentPeriodEnd(last))).isEqualTo("2027-04-01");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isOne();
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE office_id = ?"
                    + " AND free_months = 1",
                last.id()))
        .isOne();
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isOne();
  }

  @ParameterizedTest
  @CsvSource({"PERSONAL,39000", "PRO,59000", "BUSINESS,79000"})
  void aContractConfirmedInFebruaryPaysTheRegularPriceWithoutAnyFreeMonth(
      PlanCode plan, long monthly) {
    publishPrices();
    pauseGeneralWindow();
    seedPaidPromotion(JANUARY_OFFER, FEBRUARY, 1);
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(FEBRUARY.plusSeconds(5));
    assertThat(promotions.status(principal, plan).unavailableReason())
        .isEqualTo("APPLICATION_CLOSED");
    Quote quote = quotes.create(principal, new QuoteRequest(plan), null);
    quotes.accept(principal, quote.quoteId(), acceptance(quote));
    contracts.confirm(principal, confirmation(contracts.status(principal, quote.quoteId())), null);

    clock.runFrom(Instant.parse("2027-02-15T11:00:00+09:00"));
    registerCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    assertThat(paymentGateway.charges()).isEmpty();
    pay(principal, monthly);
    assertBusiness(() -> pay(principal, monthly), ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.charges()).singleElement().returns(monthly, c -> c.amount());
    assertThat(TimeRules.displayDate(currentPeriodEnd(office))).isEqualTo("2027-03-15");
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_claim")).isZero();
    assertThat(count("SELECT count(*) FROM billing_launch_paid_promotion_benefit")).isZero();

    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges())
        .extracting(charge -> charge.amount())
        .containsExactly(monthly, monthly);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void februaryOfficesPayTheRegularPriceOnlyWhenTheReservedFreeTrialWasStopped(boolean stopped) {
    publishPrices();
    pauseGeneralWindow();
    seedPaidPromotion(JANUARY_OFFER, FEBRUARY, 1);
    generalTrialsAsInProduction();
    long reserved =
        jdbcTemplate.queryForObject(
            "SELECT id FROM trial_event WHERE status = 'SCHEDULED'", Long.class);
    Instant inJanuary = FEBRUARY.minus(Duration.ofDays(10));
    clock.runFrom(inJanuary);
    Office january = approvedThroughAllocation(inJanuary);
    open(january);
    clock.runFrom(FEBRUARY.minus(Duration.ofHours(4)));
    if (stopped) {
      MockHttpSession session = new MockHttpSession();
      operatorStepUp.grant(session);
      trialEvents.stopEvent(operator("Trial operator", OperatorRole.OPS).id(), reserved, session);
    }
    clock.runFrom(FEBRUARY.plusSeconds(10));
    assertThat(trialActivation.activateDue(clock.instant()).trialEvents())
        .isEqualTo(stopped ? 0 : 1);
    Instant approvedAt = FEBRUARY.plus(Duration.ofDays(2));
    clock.runFrom(approvedAt.plusSeconds(60));
    Office office = approvedThroughAllocation(approvedAt);
    open(office);
    StaffPrincipal principal = office.principal();

    assertThat(subscriptionStatus(january)).isEqualTo("PRE_PAYMENT");
    assertThat(subscriptionStatus(office)).isEqualTo(stopped ? "PRE_PAYMENT" : "TRIAL");
    Quote quote = acceptedQuote(principal);
    if (!stopped) {
      assertOverview(overview(principal), false, Reason.OTHER_BENEFIT);
      assertRefused(
          () -> contracts.confirm(principal, unsupported(quote), null),
          ErrorCode.INVALID_TRANSITION,
          Reason.OTHER_BENEFIT);
      assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
      assertThat(paymentGateway.charges()).isEmpty();
      return;
    }
    contracts.confirm(principal, confirmation(contracts.status(principal, quote.quoteId())), null);
    registerCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    pay(principal);
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
    assertThat(TimeRules.displayDate(currentPeriodEnd(office))).isEqualTo("2027-03-03");
  }

  @Test
  void aPromotionConfirmedBeforeMidnightKeepsItsPriceThroughRetriesAfterMidnight() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    clock.runFrom(CUTOFF.minusSeconds(30));
    Quote regular = acceptedQuote(principal);
    LaunchPaidPromotionService.ContractRequest request =
        promotionContract(promotions.status(principal, PlanCode.PERSONAL).offer());
    promotions.contract(principal, request, "before-midnight");

    clock.runFrom(CUTOFF.plusSeconds(30));
    promotions.contract(principal, request, "before-midnight");
    promotions.contract(principal, request, "after-midnight");
    ContractStatus kept = contracts.status(principal, regular.quoteId());
    assertThat(kept.offer()).isNull();
    assertOverview(kept.generalFirstPaid(), false, Reason.PROMOTION_CONTRACT_ACTIVE);
    registerCard(office);
    promotions.consent(principal, promotionConsent(promotions.status(principal, null)), null);

    paymentGateway.respondWith(PaymentStatus.FAILED);
    assertBusiness(() -> payPromotion(principal), ErrorCode.PAYMENT_FAILED);
    paymentGateway.respondWith(PaymentStatus.SUCCEEDED);
    payPromotion(principal);
    assertThat(paymentGateway.charges()).allMatch(charge -> charge.amount() == 19_500);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit"
                    + " WHERE office_id = ? AND free_months = 3",
                office.id()))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE kind ="
                    + " 'GENERAL_FIRST_PAID'"))
        .isZero();
  }

  @Test
  void anExpiredQuoteAndAnOverfullOfficeAreRefusedWithoutAnyRecord() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    Quote expired = quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null);
    clock.runFrom(CUTOFF.plus(Duration.ofMinutes(20)));
    assertBusiness(
        () -> quotes.accept(principal, expired.quoteId(), acceptance(expired)),
        ErrorCode.INVALID_TRANSITION);
    assertBusiness(
        () -> contracts.confirm(principal, unsupported(expired), null),
        ErrorCode.INVALID_TRANSITION);

    Quote quote = acceptedQuote(principal);
    ContractStatus offered = contracts.status(principal, quote.quoteId());
    addDeputy(office);
    assertBusiness(
        () -> contracts.confirm(principal, confirmation(offered), null),
        ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    assertBusiness(
        () -> quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null),
        ErrorCode.OFFICE_SEAT_LIMIT_EXCEEDED);
    assertThat(quotes.create(principal, new QuoteRequest(PlanCode.PRO), null).totalAmountWon())
        .isEqualTo(59_000);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();
  }

  @Test
  void aChangedCardAndAWithdrawnConsentNeedANewConsentBeforeTheCharge() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    Conversion first = conversions.status(principal);
    conversions.consent(principal, consent(first), null);

    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = billing_key_registered_at"
            + " + interval '1 second' WHERE office_id = ?",
        office.id());
    assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
    assertThatThrownBy(() -> pay(principal)).isInstanceOf(BusinessException.class);
    assertBusiness(
        () -> conversions.consent(principal, consent(first), null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    transactionTemplate.executeWithoutResult(
        tx ->
            consentWithdrawals.record(
                subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                clock.instant()));
    assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
    assertThatThrownBy(() -> pay(principal)).isInstanceOf(BusinessException.class);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(subscriptionStatus(office)).isEqualTo("PRE_PAYMENT");

    conversions.consent(principal, consent(conversions.status(principal)), null);
    pay(principal);
    assertThat(paymentGateway.charges()).hasSize(1);
  }

  @Test
  void anUnknownPaymentResultIsNeverChargedAgain() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);

    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    pay(principal);
    GeneralFirstPaid verifying = overview(principal);
    assertOverview(verifying, false, Reason.PAYMENT_VERIFYING);
    assertThat(verifying.nextAction()).isEqualTo(NextAction.WAIT_PAYMENT_RESULT);
    assertBusiness(() -> pay(principal), ErrorCode.PAYMENT_VERIFYING);
    billingJob.runFirstCharges(clock.instant());
    billingJob.runRetries(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(1);

    clock.runFrom(clock.instant().plus(Duration.ofMinutes(5)));
    paymentGateway.resolve(paymentGateway.charges().getFirst().orderId(), PaymentStatus.SUCCEEDED);
    long invoiceId = jdbcTemplate.queryForObject("SELECT id FROM billing_invoice", Long.class);
    assertThat(chargeService.reconcile(invoiceId)).isPresent();
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(subscriptionStatus(office)).isEqualTo("ACTIVE");
  }

  @Test
  void twoTabsProduceOneContractOneConsentAndOneCharge() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    Quote quote = acceptedQuote(principal);
    ConfirmRequest confirmation = confirmation(contracts.status(principal, quote.quoteId()));
    assertThat(
            race(
                () -> contracts.confirm(principal, confirmation, "tab-1"),
                () -> contracts.confirm(principal, confirmation, "tab-2")))
        .isEqualTo(2);
    Quote another = acceptedQuote(principal);
    assertBusiness(
        () -> contracts.confirm(principal, unsupported(another), null),
        ErrorCode.INVALID_TRANSITION);
    registerCard(office);
    FlatRatePaidConversionService.ConsentRequest consent = consent(conversions.status(principal));
    assertThat(
            race(
                () -> conversions.consent(principal, consent, "tab-1"),
                () -> conversions.consent(principal, consent, "tab-2")))
        .isEqualTo(2);
    paymentGateway.delayCharges(300);
    race(
        () -> {
          pay(principal);
          return null;
        },
        () -> {
          pay(principal);
          return null;
        });

    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isEqualTo(1);
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE status = 'PAID'")).isEqualTo(1);
  }

  @Test
  void aPossibleFreeBenefitIsNeverReplacedByTheRegularPrice() {
    publishPrices();
    Office unrecorded = office();
    open(unrecorded);
    assertOverview(overview(unrecorded.principal()), false, Reason.ELIGIBILITY_UNDER_REVIEW);
    Quote quote = acceptedQuote(unrecorded.principal());
    assertRefused(
        () -> contracts.confirm(unrecorded.principal(), unsupported(quote), null),
        ErrorCode.INVALID_TRANSITION,
        Reason.ELIGIBILITY_UNDER_REVIEW);

    pauseGeneralWindow();
    Office special = office();
    open(special);
    Quote specialQuote = acceptedQuote(special.principal());
    ContractStatus offered = contracts.status(special.principal(), specialQuote.quoteId());
    assertThat(offered.offer()).isNotNull();
    proposeSpecialBenefit(special);
    GeneralFirstPaid review = overview(special.principal());
    assertOverview(review, false, Reason.ELIGIBILITY_UNDER_REVIEW);
    assertThat(review.nextAction()).isEqualTo(NextAction.CONTACT_SUPPORT);
    assertRefused(
        () -> contracts.confirm(special.principal(), confirmation(offered), null),
        ErrorCode.INVALID_TRANSITION,
        Reason.ELIGIBILITY_UNDER_REVIEW);
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
  }

  @Test
  void aMissingPublishedBasisIsReportedAndTheFlowResumesAfterPublication() {
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    GeneralFirstPaid missing = overview(principal);
    assertOverview(missing, false, Reason.BASIS_NOT_PUBLISHED);
    assertThat(missing.nextAction()).isEqualTo(NextAction.WAIT_FOR_PUBLICATION);
    assertRefused(
        () -> quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null),
        ErrorCode.FEATURE_NOT_OPEN,
        Reason.BASIS_NOT_PUBLISHED);

    publishPrices();
    assertOverview(overview(principal), true, Reason.QUOTE_REQUIRED);

    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision("v-next", clock.instant().minusSeconds(5), false);
    assertOverview(overview(principal), false, Reason.BASIS_NOT_PUBLISHED);
  }

  @Test
  void freePeriodAndPaidOfficesAreLeftAsTheyAre() {
    publishPrices();
    pauseGeneralWindow();
    Office trial = office();
    open(trial);
    long trialEvent =
        new BillingFixtures(jdbcTemplate)
            .trialEvent(
                "GENERAL",
                "DURATION",
                JOINED_AT.minus(Duration.ofDays(1)),
                CUTOFF.plus(Duration.ofDays(60)),
                null,
                "ACTIVE");
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'TRIAL', trial_event_id = ?, trial_started_at = ?,"
            + " trial_ends_at = ? WHERE id = ?",
        trialEvent,
        Timestamp.from(JOINED_AT),
        Timestamp.from(CUTOFF.plus(Duration.ofDays(60))),
        trial.subscriptionId());
    assertOverview(overview(trial.principal()), false, Reason.OTHER_BENEFIT);
    Office paid = office();
    open(paid);
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ACTIVE', current_period_start = ?,"
            + " current_period_end = ?, cycle_anchor_at = ? WHERE id = ?",
        Timestamp.from(JOINED_AT),
        Timestamp.from(CUTOFF.plus(Duration.ofDays(29))),
        Timestamp.from(JOINED_AT),
        paid.subscriptionId());
    assertOverview(overview(paid.principal()), false, Reason.ALREADY_PAID);
    for (Office office : List.of(trial, paid)) {
      Quote quote = acceptedQuote(office.principal());
      assertBusiness(
          () -> contracts.confirm(office.principal(), unsupported(quote), null),
          ErrorCode.INVALID_TRANSITION);
    }
    billingJob.runFirstCharges(clock.instant());
    assertThat(subscriptionStatus(trial)).isEqualTo("TRIAL");
    assertThat(subscriptionStatus(paid)).isEqualTo("ACTIVE");
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_enrollment")).isZero();
  }

  @Test
  void aWithdrawnPromotionMovesToTheRegularPriceOnlyWithoutAnEarlierPurchaseRecord() {
    publishPrices();
    pauseGeneralWindow();
    Office unconsented = office();
    Office consented = office();
    clock.runFrom(CUTOFF.minusSeconds(60));
    for (Office office : List.of(unconsented, consented)) {
      open(office);
      promotions.contract(
          office.principal(),
          promotionContract(promotions.status(office.principal(), PlanCode.PERSONAL).offer()),
          null);
    }
    registerCard(consented);
    promotions.consent(
        consented.principal(),
        promotionConsent(promotions.status(consented.principal(), null)),
        null);
    clock.runFrom(CUTOFF.plusSeconds(60));
    for (Office office : List.of(unconsented, consented)) {
      promotions.withdraw(
          office.principal(),
          new WithdrawRequest(
              promotions.status(office.principal(), null).contract().contractId(), true),
          null);
    }

    assertOverview(overview(consented.principal()), false, Reason.PREVIOUS_PURCHASE_RECORD);
    Quote quote = acceptedQuote(consented.principal());
    assertRefused(
        () -> contracts.confirm(consented.principal(), unsupported(quote), null),
        ErrorCode.INVALID_TRANSITION,
        Reason.PREVIOUS_PURCHASE_RECORD);
    confirmedWithCard(unconsented);
    conversions.consent(
        unconsented.principal(), consent(conversions.status(unconsented.principal())), null);
    pay(unconsented.principal());
    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
  }

  @Test
  void theRefusalBodyCarriesTheReasonAndTheNextAction() throws Exception {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    Quote quote = quotes.create(office.principal(), new QuoteRequest(PlanCode.PERSONAL), null);
    Cookie session =
        sessions.cookie(
            sessions.createMemberSession(office.principal(), clock.instant(), Instant.now()));
    assertError(
            post(
                "/api/subscriptions/flat-rate-quotes/" + quote.quoteId() + "/accept",
                """
                {"totalAmountWon":%d,"termsVersion":"%s","termsContentHash":"%s","agreed":true}
                """
                    .formatted(
                        quote.totalAmountWon(), quote.termsVersion(), quote.termsContentHash()),
                session),
            ErrorCode.FEATURE_NOT_OPEN)
        .andExpect(jsonPath("$.reason").value("OFFICE_NOT_OPENED"))
        .andExpect(jsonPath("$.nextAction").value("WAIT_FOR_OPENING"));
  }

  private void confirmedWithCard(Office office) {
    Quote quote = acceptedQuote(office.principal());
    contracts.confirm(
        office.principal(),
        confirmation(contracts.status(office.principal(), quote.quoteId())),
        null);
    registerCard(office);
  }

  private GeneralFirstPaid overview(StaffPrincipal principal) {
    return contracts.status(principal, null).generalFirstPaid();
  }

  private static void assertOverview(GeneralFirstPaid actual, boolean available, Reason reason) {
    assertThat(actual.reason()).isEqualTo(reason);
    assertThat(actual.available()).isEqualTo(available);
    assertThat(actual.firstPaymentReady()).isFalse();
  }

  private Quote acceptedQuote(StaffPrincipal principal) {
    Quote quote = quotes.create(principal, new QuoteRequest(PlanCode.PERSONAL), null);
    return quotes.accept(principal, quote.quoteId(), acceptance(quote));
  }

  private static AcceptRequest acceptance(Quote quote) {
    return new AcceptRequest(
        quote.totalAmountWon(), quote.termsVersion(), quote.termsContentHash(), true);
  }

  private static ConfirmRequest confirmation(ContractStatus status) {
    FlatRateContractService.Offer offer = status.offer();
    return new ConfirmRequest(
        offer.quoteId(),
        offer.termsVersion(),
        offer.termsContentHash(),
        offer.monthlyAmountWon(),
        offer.vatAmountWon(),
        offer.memberLimit(),
        offer.firstChargeEligibleAt(),
        offer.statementHash(),
        true,
        offer.checkItems().stream()
            .map(item -> new Acknowledgement(item.code(), item.sha256()))
            .toList());
  }

  private static ConfirmRequest unsupported(Quote quote) {
    return new ConfirmRequest(
        quote.quoteId(),
        quote.termsVersion(),
        quote.termsContentHash(),
        quote.totalAmountWon(),
        quote.vatAmountWon(),
        quote.memberLimit(),
        null,
        "0".repeat(64),
        true);
  }

  private static FlatRatePaidConversionService.ConsentRequest consent(Conversion conversion) {
    return new FlatRatePaidConversionService.ConsentRequest(
        conversion.contractId(),
        conversion.termsVersion(),
        conversion.monthlyAmountWon(),
        conversion.vatAmountWon(),
        conversion.memberLimit(),
        conversion.statementHash(),
        true,
        conversion.termsContentHash(),
        conversion.checkItems().stream()
            .map(item -> new Acknowledgement(item.code(), item.sha256()))
            .toList(),
        conversion.cardRegisteredAt());
  }

  private static LaunchPaidPromotionService.ContractRequest promotionContract(
      LaunchPaidPromotionService.Offer offer) {
    return new LaunchPaidPromotionService.ContractRequest(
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
        null);
  }

  private static LaunchPaidPromotionService.ConsentRequest promotionConsent(
      PromotionStatus status) {
    return new LaunchPaidPromotionService.ConsentRequest(
        status.contract().contractId(),
        status.consent().termsVersion(),
        status.contract().monthlyAmountWon(),
        status.contract().firstPaymentAmountWon(),
        status.consent().statementHash(),
        true,
        null,
        status.consent().cardRegisteredAt());
  }

  private void pay(StaffPrincipal principal) {
    pay(principal, 39_000);
  }

  private Object paid(StaffPrincipal principal) {
    pay(principal);
    return null;
  }

  private Object paidPromotion(StaffPrincipal principal) {
    payPromotion(principal);
    return null;
  }

  private void payPromotion(StaffPrincipal principal) {
    pay(principal, 19_500);
  }

  private void pay(StaffPrincipal principal, long amount) {
    var terms = billingQueries.findFlatRateTerms(principal.officeId()).orElseThrow();
    directPayment.firstPayment(
        principal, new FirstPaymentRequest(terms.contractId(), terms.priceRevision(), amount));
  }

  private static int race(Callable<?> first, Callable<?> second) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    int succeeded = 0;
    try {
      List<Future<?>> results = new ArrayList<>();
      for (Callable<?> task : List.of(first, second)) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return task.call();
                }));
      }
      start.countDown();
      for (Future<?> result : results) {
        try {
          result.get(30, TimeUnit.SECONDS);
          succeeded++;
        } catch (ExecutionException e) {
          assertThat(e.getCause()).isInstanceOf(BusinessException.class);
        }
      }
    } finally {
      pool.shutdownNow();
    }
    return succeeded;
  }

  @Test
  void thePlanCountedFromMembersIsToldApartFromTheContractedPlan() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();

    JsonNode before = objectMapper.valueToTree(subscriptionCurrent.current(principal));
    assertThat(before.path("plan").asString()).isEqualTo("SOLO");
    assertThat(before.path("planBasis").asString()).isEqualTo("MEMBER_COUNT");
    assertThat(before.path("contractPlan").isNull()).isTrue();

    confirmedWithCard(office);
    JsonNode after = objectMapper.valueToTree(subscriptionCurrent.current(principal));
    assertThat(after.path("planBasis").asString()).isEqualTo("MEMBER_COUNT");
    assertThat(after.path("contractPlan").asString()).isEqualTo("PERSONAL");
  }

  @Test
  void aCardWithMaskedLastDigitsCompletesTheFirstPaymentWithoutClaimingThem() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = '159*' WHERE office_id = ?", office.id());

    assertOverview(overview(principal), true, Reason.CONSENT_REQUIRED);
    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(FlatRatePaidConversionService.State.READY_FOR_CONSENT);
    assertThat(ready.statement())
        .contains("대표가 등록한 카드로 첫 결제를 직접 승인하고")
        .doesNotContain("159")
        .doesNotContain("끝 네 자리");
    conversions.consent(principal, consent(ready), null);
    pay(principal);

    assertThat(paymentGateway.charges()).singleElement().returns(39_000L, c -> c.amount());
    assertThat(noticesTo(office)).contains("첫 결제가 완료되었습니다").doesNotContain("끝자리");
    assertRenewedWithTheSameConsent(office, storedConsents(office));
  }

  @Test
  void aConsentAlreadyGivenKeepsItsTextAndStillPaysWhenTheStoredDigitsAreMasked() {
    publishPrices();
    pauseGeneralWindow();
    Office office = office();
    open(office);
    StaffPrincipal principal = office.principal();
    confirmedWithCard(office);
    conversions.consent(principal, consent(conversions.status(principal)), null);
    jdbcTemplate.update(
        "UPDATE billing_customer SET card_last4 = '159*' WHERE office_id = ?", office.id());
    rewriteAsStoredByTheEarlierVersion("billing_flat_rate_paid_consent", "flat_rate_paid_consent");
    rewriteAsStoredByTheEarlierVersion(
        "billing_general_flat_rate_evidence", "general_flat_rate_evidence");
    List<Map<String, Object>> given = storedConsents(office);
    assertThat(given).singleElement().asString().contains("끝 네 자리 159* 카드");

    assertThat(overview(principal))
        .isEqualTo(new GeneralFirstPaid(true, true, null, NextAction.PAY));
    pay(principal);
    assertThat(storedConsents(office)).isEqualTo(given);
    assertRenewedWithTheSameConsent(office, given);
  }

  private void assertRenewedWithTheSameConsent(Office office, List<Map<String, Object>> given) {
    assertThat(conversions.status(office.principal()).state())
        .isEqualTo(FlatRatePaidConversionService.State.PAID);
    clock.runFrom(currentPeriodEnd(office).plusSeconds(30));
    billingJob.runRenewals(clock.instant());
    assertThat(paymentGateway.charges()).hasSize(2).allMatch(charge -> charge.amount() == 39_000);
    assertThat(storedConsents(office)).isEqualTo(given);
  }

  private void rewriteAsStoredByTheEarlierVersion(String table, String guarded) {
    String earlier = "replace(statement_text, '끝 네 자리 1234 카드', '끝 네 자리 159* 카드')";
    withoutTrigger(
        table,
        "billing_guard_" + guarded,
        () ->
            jdbcTemplate.update(
                "UPDATE "
                    + table
                    + " SET statement_text = "
                    + earlier
                    + ", statement_hash = encode(sha256(convert_to("
                    + earlier
                    + ", 'UTF8')), 'hex') WHERE statement_text LIKE '%끝 네 자리 1234 카드%'"));
  }

  private List<Map<String, Object>> storedConsents(Office office) {
    return jdbcTemplate.queryForList(
        "SELECT statement_version, statement_text, statement_hash FROM"
            + " billing_flat_rate_paid_consent WHERE office_id = ? ORDER BY recorded_at",
        office.id());
  }

  private void whileClosing(Office office, Callable<?> request) throws Exception {
    whileHolding(openingLock(office), () -> close(office), request, () -> {});
  }

  private void whilePolicyLocked(Callable<?> request, Runnable benefit) throws Exception {
    whileHolding("billing:launch-policy", () -> hold("billing:launch-policy"), request, benefit);
  }

  private void hold(String lock) {
    jdbcTemplate.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", lock);
  }

  private void whileHolding(
      String lock, Runnable acquire, Callable<?> request, Runnable beforeCommit) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> started =
          transactionTemplate.execute(
              tx -> {
                acquire.run();
                Future<?> running = pool.submit(request);
                awaitWaiterOrResult(lock, running);
                beforeCommit.run();
                return running;
              });
      started.get(30, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw e.getCause() instanceof Exception cause ? cause : e;
    } finally {
      pool.shutdownNow();
    }
  }

  private void closesOnlyAfter(Office office, Callable<?> request) throws Exception {
    runsOnlyAfter(openingLock(office), request, () -> close(office));
  }

  private void runsOnlyAfter(String lock, Callable<?> request, Runnable follower) throws Exception {
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<?> following =
          transactionTemplate.execute(
              tx -> {
                try {
                  request.call();
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
                Future<?> running = pool.submit(follower);
                awaitWaiterOrResult(lock, running);
                assertThat(running.isDone()).isFalse();
                return running;
              });
      following.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private void awaitWaiterOrResult(String lock, Future<?> running) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (!running.isDone() && waiters(lock) == 0) {
      assertThat(System.nanoTime()).isLessThan(deadline);
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
    }
  }

  private long waiters(String lock) {
    return count(
        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted"
            + " AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
        lock);
  }

  private static String openingLock(Office office) {
    return "billing:live-office-opening:" + office.id();
  }

  private String identityLock(Office office) {
    return jdbcTemplate.queryForObject(
        "SELECT jsonb_build_array('launch-promotion', CAST(? AS text), registration_authority,"
            + " real_estate_license_number)::text FROM office WHERE id = ?",
        String.class,
        LaunchPromotionEnrollmentService.POLICY_VERSION,
        office.id());
  }

  private OpsLaunchPromotionTargetService.TargetIdentity identity(Office office) {
    return jdbcTemplate.queryForObject(
        "SELECT registration_authority, real_estate_license_number FROM office WHERE id = ?",
        (rs, row) ->
            new OpsLaunchPromotionTargetService.TargetIdentity(
                rs.getString(1),
                rs.getString(2),
                OpsLaunchPromotionTargetService.SpecialOffer.OUTREACH,
                "QA"),
        office.id());
  }

  private void open(Office office) {
    recordOpening(office, "OPEN");
  }

  private void close(Office office) {
    recordOpening(office, "CLOSE");
  }

  private void recordOpening(Office office, String action) {
    jdbcTemplate.update(
        "INSERT INTO billing_live_office_opening_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, 'QA')",
        office.id(),
        action,
        operatorId);
  }

  private void registerCard(Office office) {
    new BillingFixtures(jdbcTemplate)
        .billingCustomerWithKey(
            office.id(),
            "customer-key-" + office.id(),
            billingKeyCipher.encrypt("plain-billing-key-1"));
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = ? WHERE office_id = ?",
        Timestamp.from(clock.instant()),
        office.id());
  }

  private void addDeputy(Office office) {
    var user = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    jdbcTemplate.update(
        """
        INSERT INTO office_membership
            (office_id, user_id, role, status, request_source, employment_report_confirmed,
             training_confirmed, approved_at)
        VALUES (?, ?, 'DEPUTY', 'APPROVED', 'REQUEST', true, true, now())
        """,
        office.id(),
        user.getId());
  }

  private void proposeSpecialBenefit(Office office) {
    jdbcTemplate.update(
        """
        INSERT INTO billing_launch_promotion_target
            (policy_version, registration_authority, real_estate_license_number, offer,
             evidence_reference, proposed_by_operator_id)
        SELECT ?, registration_authority, real_estate_license_number, 'OUTREACH', 'QA', ?
          FROM office WHERE id = ?
        """,
        LaunchPromotionEnrollmentService.POLICY_VERSION,
        operatorId,
        office.id());
  }

  private void publishPrices() {
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT p.code, 1, p.member_limit, p.monthly_amount_won, true, 1000, t.terms_code,
               t.terms_version, t.content_hash, '2026-12-01T00:00:00+09:00', 'QA-PRICE'
          FROM billing_seat_plan p
          CROSS JOIN terms_catalog t
         WHERE p.code IN ('PERSONAL', 'PRO', 'BUSINESS') AND t.terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
  }

  private void seedPaidPromotion(Instant opensAt, Instant closesAt, int freeMonths) {
    withoutTrigger(
        "billing_launch_paid_promotion_policy_revision",
        "billing_guard_launch_paid_promotion_policy_revision",
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_launch_paid_promotion_policy_revision
                    (program_code, action, effective_at, application_starts_at,
                     application_ends_at, first_payment_discount_percent,
                     free_months_after_first_payment, eligible_plan_codes,
                     exclude_special_targets, public_visible, evidence_reference, proposed_at,
                     approved_at)
                VALUES (?, 'SCHEDULE', ?, ?, ?, 50, ?,
                        ARRAY['PERSONAL', 'PRO', 'BUSINESS'], true, true,
                        'REPRESENTATIVE_DIRECTIVE_20261206',
                        '2026-12-06T00:00:00+09:00', '2026-12-06T00:00:00+09:00')
                """,
                LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM,
                Timestamp.from(opensAt),
                Timestamp.from(opensAt),
                Timestamp.from(closesAt),
                freeMonths));
  }

  private void pauseGeneralWindow() {
    withoutTrigger(
        "billing_launch_promotion_policy_revision",
        "billing_guard_launch_promotion_policy_revision",
        () ->
            jdbcTemplate.update(
                """
                INSERT INTO billing_launch_promotion_policy_revision
                    (action, effective_at, joined_from, joined_through, free_months,
                     evidence_reference, proposed_at, approved_at)
                VALUES ('PAUSE', '2026-12-08T00:00:00+09:00', '2026-12-07', '2027-03-31', 3,
                        'REPRESENTATIVE_DIRECTIVE_20261206',
                        '2026-12-07T00:00:00+09:00', '2026-12-07T00:00:00+09:00')
                """));
  }

  private void withoutTrigger(String table, String trigger, Runnable action) {
    jdbcTemplate.execute("ALTER TABLE " + table + " DISABLE TRIGGER " + trigger);
    try {
      action.run();
    } finally {
      jdbcTemplate.execute("ALTER TABLE " + table + " ENABLE TRIGGER " + trigger);
    }
  }

  private Office office() {
    TestData.Staff owner = verifiedStaff(OfficeMembershipRole.OWNER);
    long officeId = approvedRegistration(owner, JOINED_AT);
    long subscriptionId =
        new BillingFixtures(jdbcTemplate)
            .subscription(officeId)
            .status("PRE_PAYMENT")
            .prePaymentSince(JOINED_AT)
            .insert();
    return new Office(owner, officeId, subscriptionId);
  }

  private long approvedRegistration(TestData.Staff owner, Instant approvedAt) {
    long officeId = owner.office().getId();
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
        Timestamp.from(approvedAt),
        officeId);
    return officeId;
  }

  private String subscriptionStatus(Office office) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, office.subscriptionId());
  }

  private Instant currentPeriodEnd(Office office) {
    return jdbcTemplate
        .queryForObject(
            "SELECT current_period_end FROM subscription WHERE id = ?",
            Timestamp.class,
            office.subscriptionId())
        .toInstant();
  }

  private static void assertBusiness(ThrowingCallable operation, ErrorCode code) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
  }

  private static void assertRefused(ThrowingCallable operation, ErrorCode code, Reason reason) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class,
            failure -> {
              assertThat(failure.getErrorCode()).isEqualTo(code);
              assertThat(failure.getDetails()).containsEntry("reason", reason.name());
            });
  }

  private record Office(TestData.Staff owner, long id, long subscriptionId) {
    StaffPrincipal principal() {
      return owner.principal();
    }
  }
}
