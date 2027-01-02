package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.repository.TermsAgreementRepository;
import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.repository.BillingCustomerRepository;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionPurchaseConsentRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.BillingContextService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.ConsentWithdrawals;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FlatRateContractService;
import com.sairo.be.domain.billing.service.FlatRateContractService.ConfirmRequest;
import com.sairo.be.domain.billing.service.FlatRateContractService.ContractStatus;
import com.sairo.be.domain.billing.service.FlatRateContractService.Offer;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.ConsentRequest;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.Conversion;
import com.sairo.be.domain.billing.service.FlatRatePaidConversionService.State;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence;
import com.sairo.be.domain.billing.service.GeneralFlatRateEvidence.Acknowledgement;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
import com.sairo.be.domain.billing.service.LaunchPromotionEnrollmentService;
import com.sairo.be.domain.billing.service.PromotionService;
import com.sairo.be.domain.billing.service.ResubscriptionAccess;
import com.sairo.be.domain.legal.service.TermsCatalogService;
import com.sairo.be.domain.office.entity.Office;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.StaffPrincipal;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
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
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
@Import(GeneralFirstPaidAndRequoteIntegrationTest.OffsetClockConfig.class)
class GeneralFirstPaidAndRequoteIntegrationTest extends OpsConsoleTestBase {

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

  private static final String CONTRACT = "/api/subscriptions/flat-rate-contract";
  private static final String QUOTES = "/api/subscriptions/flat-rate-quotes";
  private static final String POLICY_VERSION = LaunchPromotionEnrollmentService.POLICY_VERSION;
  private static final String SEAT_LIMIT = "office seat capacity exceeded";

  @Autowired private OffsetClock offsetClock;
  @Autowired private PromotionService promotions;
  @Autowired private BillingJobService billingJob;
  @Autowired private DirectPaymentService directPayment;
  @Autowired private ConsentWithdrawals consentWithdrawals;
  @Autowired private InvoiceIssuer invoiceIssuer;
  @Autowired private SubscriptionRepository subscriptionRepository;
  @Autowired private FlatRatePaidConversionService conversions;
  @Autowired private FlatRateContractService contracts;
  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private LaunchPromotionEnrollmentService enrollments;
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
  @Autowired private ResubscriptionAccess resubscriptions;
  @Autowired private PaymentGatewayRouter gatewayRouter;
  @Autowired private IdempotentRequests idempotentRequests;
  @Autowired private ObjectMapper objectMapper;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  @DynamicPropertySource
  static void enableGeneralFirstPaid(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-promotion-enabled", () -> true);
    properties.add("sairo.billing.launch-promotion-service-available-at", () -> "");
    properties.add("sairo.billing.flat-rate-quote-acceptance-enabled", () -> true);
    properties.add("sairo.billing.launch-trial-entitlement-enabled", () -> true);
    properties.add("sairo.billing.flat-rate-contract-confirmation-enabled", () -> true);
    properties.add("sairo.billing.flat-rate-paid-conversion-enabled", () -> true);
    properties.add("sairo.billing.flat-rate-general-first-paid-enabled", () -> true);
  }

  @AfterEach
  void restore() {
    offsetClock.reset();
    paymentGateway.reset();
    jdbcTemplate.update(
        "UPDATE billing_seat_plan SET monthly_amount_won = 39000 WHERE code = 'PERSONAL'");
  }

  @Test
  void generalOfficePaysOnlyAfterSeparateConsentAndAnExplicitFirstPayment() throws Exception {
    General office = generalOffice();
    StaffPrincipal principal = office.owner().principal();
    String taskBody =
        "{\"title\":\"유료 전 업무\",\"assigneeMembershipId\":"
            + office.owner().membership().getId()
            + ",\"dueDate\":\""
            + java.time.LocalDate.now()
            + "\"}";

    JsonNode offer =
        json(mockMvc
                .perform(get(CONTRACT).param("quoteId", office.quoteId()).cookie(office.session()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.offer.kind").value("GENERAL_FIRST_PAID"))
                .andExpect(jsonPath("$.offer.statementVersion").value("FLAT_RATE_CONTRACT_V2"))
                .andExpect(jsonPath("$.offer.firstChargeEligibleAt").doesNotExist())
                .andExpect(jsonPath("$.offer.currentPriceRequote").value(false))
                .andExpect(jsonPath("$.newQuoteRequired").value(false))
                .andReturn())
            .get("offer");
    assertThat(offer.get("statement").asString())
        .contains("일반 정액제 계약을 확정합니다", "39,000원", "무료 이용 기간이 없습니다", "결제되지는 않습니다", "첫 결제를 직접");
    assertError(
        post(
            CONTRACT,
            confirmation(offer).replace(acknowledgedChecks(offer), "[]"),
            office.session()),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    assertThat(count("SELECT count(*) FROM billing_general_flat_rate_evidence")).isZero();
    post(CONTRACT, confirmation(offer), office.session())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kind").value("GENERAL_FIRST_PAID"))
        .andExpect(jsonPath("$.statementVersion").value("FLAT_RATE_CONTRACT_V2"))
        .andExpect(jsonPath("$.firstChargeEligibleAt").exists());
    long deputy = pendingDeputy(office.officeId());
    assertPostgresRejects(
        () ->
            jdbcTemplate.update(
                "UPDATE office_membership SET status = 'APPROVED', approved_at = now() WHERE id ="
                    + " ?",
                deputy),
        "23P50",
        SEAT_LIMIT);

    Conversion noCard = conversions.status(principal);
    assertThat(noCard.state()).isEqualTo(State.CARD_REQUIRED);
    assertThat(noCard.contractKind()).isEqualTo("GENERAL_FIRST_PAID");
    assertThat(noCard.unavailableReason()).isNull();
    assertBusiness(() -> firstPayment(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertError(post("/api/tasks", taskBody, office.session()), ErrorCode.OFFICE_WRITE_RESTRICTED);

    registerCard(office.officeId());
    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(ready.statementVersion()).isEqualTo("FLAT_RATE_PAID_CONVERSION_V2");
    assertThat(ready.statement()).contains("39,000원", "3,545원", "첫 결제를 직접 승인하고 결제가 성공하면");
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
                    ready.statementHash(),
                    true,
                    ready.termsContentHash(),
                    java.util.List.of(consentRequest(ready).acknowledgedCheckItems().getFirst()),
                    ready.cardRegisteredAt()),
                null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    billingJob.runFirstCharges(offsetClock.instant());
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();

    Conversion consented = conversions.consent(principal, consentRequest(ready), "general-consent");
    assertThat(consented.state()).isEqualTo(State.CONSENTED);
    assertThat(conversions.consent(principal, consentRequest(ready), "general-consent"))
        .isEqualTo(consented);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_general_flat_rate_evidence WHERE"
                    + " check_items->1->>'code' IN"
                    + " ('FLAT_CONTRACT_REFUND_ACK_V2','FLAT_CONVERSION_REFUND_ACK_V2')"))
        .isEqualTo(2);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                office.subscriptionId()))
        .isEqualTo(1);
    assertError(post("/api/tasks", taskBody, office.session()), ErrorCode.OFFICE_WRITE_RESTRICTED);

    firstPayment(principal);
    mockMvc
        .perform(get("/api/subscriptions/seat-capacity").cookie(office.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractStatus").value("ACTIVE"))
        .andExpect(jsonPath("$.planCode").value("PERSONAL"))
        .andExpect(jsonPath("$.occupiedSeats").value(1))
        .andExpect(jsonPath("$.memberLimit").value(1))
        .andExpect(jsonPath("$.remainingSeats").value(0))
        .andExpect(jsonPath("$.monthlyAmountWon").value(39000));
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = 39000"
                    + " AND price_version = 'FLAT-PERSONAL-1'"))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                office.subscriptionId()))
        .isEqualTo(1);
    assertThat(conversions.status(principal).state()).isEqualTo(State.PAID);
    post("/api/tasks", taskBody, office.session()).andExpect(status().isCreated());

    Instant periodEnd = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(periodEnd.plusSeconds(30));
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND"
                    + " billing_period_start = ?",
                Timestamp.from(periodEnd)))
        .isEqualTo(1);

    Instant thirdStart = currentPeriodEnd(office.subscriptionId());
    offsetClock.advanceTo(thirdStart.plusSeconds(30));
    transactionTemplate.executeWithoutResult(
        tx ->
            invoiceIssuer
                .issue(
                    subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                    thirdStart,
                    BillingPeriods.boundary(thirdStart, 1),
                    thirdStart)
                .orElseThrow());
    assertThat(
            consentWithdrawals.record(
                subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                offsetClock.instant()))
        .isTrue();
    billingJob.runRenewals(offsetClock.instant());
    assertThat(paymentGateway.charges()).hasSize(2);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PAST_DUE_GRACE'",
                office.subscriptionId()))
        .isEqualTo(1);

    Conversion again = conversions.status(principal);
    assertThat(again.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(again.statementVersion()).isEqualTo("FLAT_RATE_PAID_RECONSENT_V2");
    assertThat(conversions.consent(principal, consentRequest(again), null).state())
        .isEqualTo(State.PAID);
    directPayment.retryPayment(principal);
    assertThat(paymentGateway.charges()).hasSize(3);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                office.subscriptionId()))
        .isEqualTo(1);
  }

  @Test
  void generalConsentAndFirstInvoiceWaitWhileASpecialBenefitIsUnderReview() throws Exception {
    General office = generalOffice();
    StaffPrincipal principal = office.owner().principal();
    var proposer = operator("Benefit proposer", OperatorRole.OPS);
    JsonNode offer =
        json(mockMvc
                .perform(get(CONTRACT).param("quoteId", office.quoteId()).cookie(office.session()))
                .andReturn())
            .get("offer");
    long early = insertProposedTarget(office.owner().office(), "OUTREACH", proposer.id());
    assertError(
        post(CONTRACT, confirmation(offer), office.session()), ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_contract")).isZero();
    jdbcTemplate.update("DELETE FROM billing_launch_promotion_target WHERE id = ?", early);
    post(CONTRACT, confirmation(offer), office.session()).andExpect(status().isOk());
    registerCard(office.officeId());

    long target = insertProposedTarget(office.owner().office(), "OUTREACH", proposer.id());
    Conversion waiting = conversions.status(principal);
    assertThat(waiting.state()).isEqualTo(State.NOT_AVAILABLE);
    assertThat(waiting.unavailableReason()).isEqualTo("ELIGIBILITY_UNDER_REVIEW");
    assertBusiness(
        () -> conversions.consent(principal, consentRequest(waiting), null),
        ErrorCode.INVALID_TRANSITION);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();

    jdbcTemplate.update("DELETE FROM billing_launch_promotion_target WHERE id = ?", target);
    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(State.READY_FOR_CONSENT);
    conversions.consent(principal, consentRequest(ready), null);

    insertProposedTarget(office.owner().office(), "INTERVIEW", proposer.id());
    assertBusiness(() -> firstPayment(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void replacementCardRequiresCurrentIndependentConsentBeforePayment() throws Exception {
    General office = generalOffice();
    StaffPrincipal principal = office.owner().principal();
    confirmGeneral(office);
    registerCard(office.officeId());
    Conversion original = conversions.status(principal);
    conversions.consent(principal, consentRequest(original), null);
    assertThat(conversions.status(principal).state()).isEqualTo(State.CONSENTED);

    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = billing_key_registered_at"
            + " + interval '1 second' WHERE office_id = ?",
        office.officeId());
    assertBusiness(() -> firstPayment(principal), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();

    Conversion replacement = conversions.status(principal);
    assertThat(replacement.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(replacement.statementHash()).isEqualTo(original.statementHash());
    assertThat(replacement.cardRegisteredAt()).isAfter(original.cardRegisteredAt());
    assertBusiness(
        () -> conversions.consent(principal, consentRequest(original), null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    conversions.consent(principal, consentRequest(replacement), null);
    assertThat(conversions.status(principal).state()).isEqualTo(State.CONSENTED);
    assertThat(
            count(
                "SELECT count(*) FROM billing_general_flat_rate_evidence WHERE paid_consent_id IS"
                    + " NOT NULL"))
        .isEqualTo(2);
  }

  @Test
  void productionRefusesATestCardAndACardFromAnotherEnvironmentBlocksTheFirstInvoice()
      throws Exception {
    General office = generalOffice();
    StaffPrincipal principal = office.owner().principal();
    confirmGeneral(office);
    registerCard(office.officeId());
    FlatRatePaidConversionService production =
        new FlatRatePaidConversionService(
            jdbcClient,
            offsetClock,
            advisoryLock,
            closureMemberships,
            termsCatalog,
            termsAgreements,
            purchaseConsents,
            billingCustomers,
            billingQueries,
            billingContext,
            resubscriptions,
            gatewayRouter,
            idempotentRequests,
            objectMapper,
            new GeneralFlatRateEvidence(jdbcClient, objectMapper),
            true,
            true);

    Conversion refused = transactionTemplate.execute(tx -> production.status(principal));
    assertThat(refused.cardReady()).isFalse();
    assertThat(refused.state()).isEqualTo(State.CARD_REQUIRED);
    assertBusiness(
        () ->
            transactionTemplate.execute(
                tx -> production.consent(principal, consentRequest(refused), null)),
        ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_flat_rate_paid_consent")).isZero();

    conversions.consent(principal, consentRequest(conversions.status(principal)), null);
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = ?, billing_key_pg_environment ="
            + " 'LIVE', billing_key_pg_merchant_id = 'live-merchant', billing_key_pg_credential_ref"
            + " = 'live-credential' WHERE office_id = ?",
        billingKeyCipher.encrypt("plain-billing-key-live"),
        office.officeId());
    assertBusiness(() -> firstPayment(principal), ErrorCode.PAYMENT_METHOD_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void trialOfficeConfirmsTheCurrentPriceAfterAPriceAndTermsRevision() throws Exception {
    Trial trial = issueTrial();
    StaffPrincipal principal = trial.owner().principal();
    revisePersonalPrice(42000, "v-next", false);

    mockMvc
        .perform(get(CONTRACT).cookie(trial.session()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.offer").doesNotExist())
        .andExpect(jsonPath("$.newQuoteRequired").value(true));
    assertError(
        post(CONTRACT, trialQuoteBody(trial), trial.session()), ErrorCode.INVALID_TRANSITION);

    String quoteId = acceptedQuote(trial.session());
    JsonNode offer =
        json(mockMvc
                .perform(get(CONTRACT).param("quoteId", quoteId).cookie(trial.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offer.kind").value("LAUNCH_TRIAL_CONTINUATION"))
                .andExpect(jsonPath("$.offer.quoteId").value(quoteId))
                .andExpect(jsonPath("$.offer.monthlyAmountWon").value(42000))
                .andExpect(jsonPath("$.offer.termsVersion").value("v-next"))
                .andExpect(jsonPath("$.offer.statementVersion").value("FLAT_RATE_CONTRACT_V2"))
                .andExpect(jsonPath("$.offer.currentPriceRequote").value(true))
                .andExpect(jsonPath("$.offer.freePeriodEnded").value(false))
                .andExpect(jsonPath("$.offer.trialQuoteMonthlyAmountWon").value(39000))
                .andReturn())
            .get("offer");
    assertThat(offer.get("statement").asString())
        .contains(
            "현재 시행 중인 가격표", "42,000원", "월 39,000원에서 바뀐 금액", "구독 구매 약관 v-next", "자동으로 전환되거나 결제되지");
    post(CONTRACT, confirmation(offer), trial.session())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kind").value("LAUNCH_TRIAL_CONTINUATION"))
        .andExpect(jsonPath("$.monthlyAmountWon").value(42000));
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ? AND quote_id ="
                    + " ? AND monthly_amount_won = 42000 AND terms_version = 'v-next' AND"
                    + " first_charge_eligible_at = ?",
                trial.officeId(),
                java.util.UUID.fromString(quoteId),
                Timestamp.from(trial.endsAt())))
        .isEqualTo(1);
    registerCard(trial.officeId());
    assertThat(conversions.status(principal).state()).isEqualTo(State.FREE_PERIOD);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();

    endFreePeriod(trial);
    billingJob.runFirstCharges(offsetClock.instant());
    assertThat(paymentGateway.charges()).isEmpty();
    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(ready.statement()).contains("42,000원");
    conversions.consent(principal, consentRequest(ready), null);
    firstPayment(principal);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = 42000"
                    + " AND price_version = 'FLAT-PERSONAL-2'"))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                trial.subscriptionId()))
        .isEqualTo(1);
  }

  @Test
  void trialOfficeThatDidNotConfirmCanStillContinueAfterTheFreePeriodEnds() throws Exception {
    Trial trial = issueTrial();
    StaffPrincipal principal = trial.owner().principal();
    registerCard(trial.officeId());
    endFreePeriod(trial);
    billingJob.runFirstCharges(offsetClock.instant());
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'PRE_PAYMENT'",
                trial.subscriptionId()))
        .isEqualTo(1);
    assertThat(conversions.status(principal).state()).isEqualTo(State.NOT_AVAILABLE);

    ContractStatus current = contracts.status(principal, null);
    assertThat(current.newQuoteRequired()).isFalse();
    Offer offer = current.offer();
    assertThat(offer).isNotNull();
    assertThat(offer.freePeriodEnded()).isTrue();
    assertThat(offer.currentPriceRequote()).isFalse();
    assertThat(offer.trialQuoteMonthlyAmountWon()).isNull();
    assertThat(offer.statementVersion()).isEqualTo("FLAT_RATE_CONTRACT_V2");
    assertThat(offer.statement()).contains("기간은", "끝났습니다", "39,000원", "첫 결제를 직접 승인해야");
    assertThat(offer.firstChargeEligibleAt().toInstant()).isEqualTo(trial.endsAt());
    contracts.confirm(principal, confirmRequest(offer), "after-free");
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?"
                    + " AND statement_version = 'FLAT_RATE_CONTRACT_V2' AND confirmed_at > ?",
                trial.officeId(),
                Timestamp.from(trial.endsAt())))
        .isEqualTo(1);

    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(State.READY_FOR_CONSENT);
    conversions.consent(principal, consentRequest(ready), null);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    firstPayment(principal);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE id = ? AND status = 'ACTIVE'",
                trial.subscriptionId()))
        .isEqualTo(1);
  }

  @Test
  void confirmedContractKeepsItsAmountWhenTermsChangeAndConsentsUnderTheNewTerms()
      throws Exception {
    Trial trial = issueTrial();
    StaffPrincipal principal = trial.owner().principal();
    JsonNode offer =
        json(mockMvc.perform(get(CONTRACT).cookie(trial.session())).andReturn()).get("offer");
    post(CONTRACT, confirmation(offer), trial.session()).andExpect(status().isOk());
    registerCard(trial.officeId());
    revisePersonalPrice(42000, "v-reconsent", true);

    endFreePeriod(trial);
    Conversion ready = conversions.status(principal);
    assertThat(ready.state()).isEqualTo(State.READY_FOR_CONSENT);
    assertThat(ready.termsVersion()).isEqualTo("v-reconsent");
    assertThat(ready.monthlyAmountWon()).isEqualTo(39000);
    assertThat(ready.statement()).contains("39,000원", "구독 구매 약관 v-reconsent");
    assertBusiness(
        () ->
            conversions.consent(
                principal,
                new ConsentRequest(
                    ready.contractId(),
                    BillingFixtures.PURCHASE_TERMS_VERSION,
                    ready.monthlyAmountWon(),
                    ready.vatAmountWon(),
                    ready.memberLimit(),
                    ready.statementHash(),
                    true),
                null),
        ErrorCode.INVALID_TRANSITION);
    conversions.consent(principal, consentRequest(ready), null);
    assertThat(
            count(
                "SELECT count(*) FROM billing_flat_rate_paid_consent pc"
                    + " JOIN terms_agreement ta ON ta.id = pc.terms_agreement_id"
                    + " WHERE ta.terms_version = 'v-reconsent'"))
        .isEqualTo(1);
    firstPayment(principal);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE status = 'PAID' AND amount = 39000"
                    + " AND price_version = 'FLAT-PERSONAL-1'"))
        .isEqualTo(1);
  }

  private void revisePersonalPrice(long amount, String termsVersion, boolean reconsent) {
    Instant now = databaseNow();
    new BillingFixtures(jdbcTemplate)
        .purchaseTermsRevision(termsVersion, now.minusSeconds(3), reconsent);
    jdbcTemplate.update(
        "UPDATE billing_seat_plan SET monthly_amount_won = ? WHERE code = 'PERSONAL'", amount);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at,
             approval_reference)
        SELECT 'PERSONAL', 2, 1, ?, true, 1000, terms_code, terms_version, content_hash,
               ?, 'QA-PRICE-2'
          FROM terms_catalog WHERE terms_code = 'SUBSCRIPTION_PURCHASE' AND terms_version = ?
        """,
        amount,
        Timestamp.from(now.minusSeconds(2)),
        termsVersion);
  }

  private General generalOffice() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    jdbcTemplate.update(
        """
        INSERT INTO billing_launch_promotion_enrollment
            (office_id, registration_authority, real_estate_license_number, policy_version,
             offer, initial_offer, reason, status, joined_at, free_months)
        VALUES (?, ?, ?, ?, 'NONE', 'NONE', 'OUTSIDE_GENERAL_WINDOW', 'INELIGIBLE', ?, 0)
        """,
        officeId,
        owner.office().getRegistrationAuthority(),
        owner.office().getRealEstateLicenseNumber(),
        POLICY_VERSION,
        Timestamp.from(joinedAt));
    long subscriptionId =
        new BillingFixtures(jdbcTemplate)
            .subscription(officeId)
            .status("PRE_PAYMENT")
            .prePaymentSince(joinedAt)
            .insert();
    publishPersonalPrice();
    Cookie session = memberSession(owner);
    return new General(owner, session, officeId, subscriptionId, acceptedQuote(session));
  }

  private void confirmGeneral(General office) throws Exception {
    JsonNode offer =
        json(mockMvc
                .perform(get(CONTRACT).param("quoteId", office.quoteId()).cookie(office.session()))
                .andReturn())
            .get("offer");
    post(CONTRACT, confirmation(offer), office.session()).andExpect(status().isOk());
  }

  private long pendingDeputy(long officeId) {
    var user = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build());
    return jdbcTemplate.queryForObject(
        """
        INSERT INTO office_membership
            (office_id, user_id, role, status, request_source, employment_report_confirmed,
             training_confirmed)
        VALUES (?, ?, 'DEPUTY', 'PENDING', 'REQUEST', true, true) RETURNING id
        """,
        Long.class,
        officeId,
        user.getId());
  }

  private void registerCard(long officeId) {
    new BillingFixtures(jdbcTemplate)
        .billingCustomerWithKey(
            officeId, "customer-key-" + officeId, billingKeyCipher.encrypt("plain-billing-key-1"));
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
            {"totalAmountWon":%d,"termsVersion":%s,"termsContentHash":%s,"agreed":true}
            """
                .formatted(
                    quote.get("totalAmountWon").asLong(),
                    quote(quote.get("termsVersion").asString()),
                    quote(quote.get("termsContentHash").asString())),
            session)
        .andExpect(status().isOk());
    return quoteId;
  }

  private Trial issueTrial() throws Exception {
    var owner = staff(OfficeMembershipRole.OWNER);
    var proposer = operator("Target proposer", OperatorRole.OPS);
    var reviewer = operator("Target reviewer", OperatorRole.BILLING);
    long target = insertProposedTarget(owner.office(), "OUTREACH", proposer.id());
    jdbcTemplate.update(
        "UPDATE billing_launch_promotion_target SET approved_by_operator_id = ? WHERE id = ?",
        reviewer.id(),
        target);
    Instant joinedAt = databaseNow();
    recordVerifiedRegistration(owner, joinedAt);
    long officeId = owner.office().getId();
    long subscriptionId =
        new BillingFixtures(jdbcTemplate)
            .subscription(officeId)
            .status("PRE_PAYMENT")
            .prePaymentSince(joinedAt)
            .insert();
    publishPersonalPrice();
    jdbcTemplate.update(
        """
        INSERT INTO promotion_campaign
            (name, code, application_starts_at, application_ends_at, free_months, status,
             created_by_operator_id, activated_by_operator_id, self_redeemable)
        VALUES ('QA release benefit', 'LAUNCH_DEC_2026_OUTREACH',
                now() - interval '2 days', now() - interval '1 day',
                3, 'ACTIVE', ?, ?, false)
        """,
        proposer.id(),
        reviewer.id());
    assertThat(enrollments.observeVerifiedOffice(officeId, null)).isPresent();
    var ready =
        new LaunchPromotionEnrollmentService(
            jdbcClient, Clock.fixed(joinedAt, ZoneOffset.UTC), true, joinedAt.toString());
    transactionTemplate.executeWithoutResult(tx -> ready.activateDue(joinedAt));
    Cookie session = memberSession(owner);
    String quoteId = acceptedQuote(session);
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
    return new Trial(owner, session, officeId, subscriptionId, quoteId, endsAt);
  }

  private String trialQuoteBody(Trial trial) {
    return """
    {"quoteId":%s,"termsVersion":%s,"termsContentHash":"x","monthlyAmountWon":39000,"vatAmountWon":3545,"memberLimit":1,"firstChargeEligibleAt":null,"statementHash":"x","confirmed":true}
    """
        .formatted(quote(trial.quoteId()), quote(BillingFixtures.PURCHASE_TERMS_VERSION));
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

  private Instant currentPeriodEnd(long subscriptionId) {
    return jdbcTemplate
        .queryForObject(
            "SELECT current_period_end FROM subscription WHERE id = ?",
            Timestamp.class,
            subscriptionId)
        .toInstant();
  }

  private static ConsentRequest consentRequest(Conversion conversion) {
    return new ConsentRequest(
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

  private static ConfirmRequest confirmRequest(Offer offer) {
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
            acknowledgedChecks(offer));
  }

  static String acknowledgedChecks(JsonNode offer) {
    java.util.StringJoiner items = new java.util.StringJoiner(",", "[", "]");
    for (JsonNode check : offer.path("checkItems")) {
      items.add(
          "{\"code\":"
              + quote(check.get("code").asString())
              + ",\"sha256\":"
              + quote(check.get("sha256").asString())
              + "}");
    }
    return items.toString();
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

  private long insertProposedTarget(Office office, String offer, long proposerId) {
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
        offer,
        proposerId);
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

  private record General(
      TestData.Staff owner, Cookie session, long officeId, long subscriptionId, String quoteId) {}

  private record Trial(
      TestData.Staff owner,
      Cookie session,
      long officeId,
      long subscriptionId,
      String quoteId,
      Instant endsAt) {}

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
