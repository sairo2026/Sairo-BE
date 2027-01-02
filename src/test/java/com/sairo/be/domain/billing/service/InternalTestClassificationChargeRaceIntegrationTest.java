package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.domain.ops.dto.request.OpsBillingRequests.ReconciliationResolveRequest;
import com.sairo.be.domain.ops.dto.request.OpsInternalTestRequests.InternalTestOfficeRequest;
import com.sairo.be.domain.ops.service.OpsBillingService;
import com.sairo.be.domain.ops.service.OpsInternalTestService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.PaymentGateway.ChargeCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentResult;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.PaymentGateway.TransactionSnapshot;
import com.sairo.be.global.port.PgEnvironment;
import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PaymentSendLock;
import com.sairo.be.global.support.TextCipher;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.TokenGenerator;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.BillingFixtures.SubscriptionSeed;
import com.sairo.be.support.fixture.TestData;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class InternalTestClassificationChargeRaceIntegrationTest extends AuthIntegrationTestBase {

  private static final int LOOKUPS_BEFORE_ASKING_AGAIN = 3;

  private static final long WAIT_SECONDS = 20;

  @Autowired private BillingJobService jobService;
  @Autowired private DirectPaymentService directPayments;
  @Autowired private OpsBillingService opsBilling;
  @Autowired private BillingReconciliationService dailyReconciliation;
  @Autowired private HeldChargeOrders heldChargeOrders;
  @Autowired private PaymentSendLock paymentSendLock;
  @Autowired private HeldChargeOrders heldOrders;
  @Autowired private ReconciliationAlertService alerts;
  @Autowired private RefundProcessingService refunds;
  @Autowired private OpsInternalTestService internalTests;
  @Autowired private OperatorStepUpState operatorStepUp;
  @Autowired private AdvisoryLock advisoryLock;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;
  @MockitoSpyBean private BillingChargeService chargeService;
  @MockitoSpyBean private BillingQueryRepository billingQueries;
  @MockitoSpyBean private InternalTestOffices internalTestOffices;
  @MockitoSpyBean private StubPaymentGateway gateway;
  @MockitoSpyBean private SubscriptionTransitions transitions;
  @MockitoSpyBean private TokenGenerator tokenGenerator;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher cipher;

  private BillingFixtures fixtures;
  private ExecutorService executor;
  private Object originalClassifiable;
  private long operatorId;
  private long billingOperatorId;

  private record Due(TestData.Staff owner, long officeId, long subscriptionId, long consentId) {}

  @BeforeEach
  void seed() {
    fixtures = new BillingFixtures(jdbcTemplate);
    gateway.reset();
    fixtures.standardPrice("2026-12-STD", Instant.now().minus(400, ChronoUnit.DAYS));
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    operatorId = fixtures.creatorOperator();
    billingOperatorId = fixtures.approverOperator();
    jdbcTemplate.update(
        "INSERT INTO operator_role_assignment (operator_account_id, role) VALUES (?, 'BILLING')",
        billingOperatorId);
    originalClassifiable = ReflectionTestUtils.getField(internalTests, "classifiableOfficeIds");
    executor = Executors.newFixedThreadPool(6);
  }

  @AfterEach
  void shutdown() {
    executor.shutdownNow();
    ReflectionTestUtils.setField(internalTests, "classifiableOfficeIds", originalClassifiable);
    ReflectionTestUtils.setField(opsBilling, "heldOrderReleaseEnabled", true);
    ReflectionTestUtils.setField(opsBilling, "heldAutoChargeReleaseEnabled", true);
    gateway.reset();
  }

  private static Instant daysFromNow(long days) {
    return Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS);
  }

  private Due due(UnaryOperator<SubscriptionSeed> seed) {
    TestData.Staff owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long subscriptionId = seed.apply(fixtures.subscription(officeId)).insert();
    long consentId =
        fixtures.consent(
            subscriptionId, owner.user().getId(), officeId, 39_900, 3_627, 39_900, Instant.now());
    fixtures.billingCustomerWithKey(
        officeId, "customer-" + officeId, cipher.encrypt("billing-key"));
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_registered_at = now() - interval '30 days'"
            + " WHERE office_id = ?",
        officeId);
    ReflectionTestUtils.setField(internalTests, "classifiableOfficeIds", Set.of(officeId));
    return new Due(owner, officeId, subscriptionId, consentId);
  }

  private Due renewalDue() {
    Instant end = daysFromNow(-1);
    return due(seed -> seed.status("ACTIVE").period(BillingPeriods.boundary(end, -1), end));
  }

  private Due pastDue(int days) {
    Instant since = daysFromNow(-days);
    return due(
        seed ->
            seed.status("PAST_DUE_GRACE")
                .period(since.minus(30, ChronoUnit.DAYS), since)
                .pastDueSince(since));
  }

  private long invoice(Due due, String status) {
    Instant start = daysFromNow(-1);
    return fixtures
        .invoice(due.officeId(), due.subscriptionId(), due.consentId())
        .status(status)
        .period(start, start.plus(30, ChronoUnit.DAYS))
        .insert();
  }

  private void classify(Due due) {
    MockHttpSession session = new MockHttpSession();
    operatorStepUp.grant(session);
    internalTests.classify(
        operatorId, due.officeId(), new InternalTestOfficeRequest("시험 분류"), session);
  }

  private void release(Due due) {
    MockHttpSession session = new MockHttpSession();
    operatorStepUp.grant(session);
    internalTests.release(
        operatorId, due.officeId(), new InternalTestOfficeRequest("시험 해제"), session);
  }

  private static ErrorCode errorOf(Runnable work) {
    try {
      work.run();
      return null;
    } catch (BusinessException e) {
      return e.getErrorCode();
    }
  }

  private boolean classified(Due due) {
    return Boolean.TRUE.equals(
        jdbcTemplate.queryForObject(
            "SELECT billing_internal_test_office(?)", Boolean.class, due.officeId()));
  }

  private long count(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private String text(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, String.class, args);
  }

  private String subscriptionStatus(Due due) {
    return text("SELECT status FROM subscription WHERE id = ?", due.subscriptionId());
  }

  private String invoiceStatus(long invoiceId) {
    return text("SELECT status FROM billing_invoice WHERE id = ?", invoiceId);
  }

  private long onlyInvoice() {
    return count("SELECT id FROM billing_invoice");
  }

  private String orderOf(long invoiceId) {
    return text(
        "SELECT pg_order_id FROM billing_charge_attempt WHERE invoice_id = ?"
            + " ORDER BY attempt_no DESC LIMIT 1",
        invoiceId);
  }

  private long waitingAdvisoryLocks() {
    return count(
        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted"
            + " AND database = (SELECT oid FROM pg_database WHERE datname = current_database())");
  }

  private void awaitDoneOrBlocked(Future<?> work) {
    await()
        .atMost(Duration.ofSeconds(WAIT_SECONDS))
        .until(() -> work.isDone() || waitingAdvisoryLocks() > 0);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private void classifyAfterTargetsAreRead(Due due) {
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              Object targets = invocation.callRealMethod();
              if (once.compareAndSet(false, true)) {
                classify(due);
              }
              return targets;
            })
        .when(internalTestOffices)
        .ids();
  }

  private ErrorCode duringCharge(Runnable charging, Runnable meanwhile) throws Exception {
    CountDownLatch sent = new CountDownLatch(1);
    CountDownLatch answer = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              sent.countDown();
              awaitLatch(answer);
              return invocation.callRealMethod();
            })
        .when(gateway)
        .charge(any());
    Future<?> charge = executor.submit(charging);
    ErrorCode refused;
    try {
      awaitLatch(sent);
      refused = errorOf(meanwhile);
    } finally {
      answer.countDown();
    }
    charge.get(WAIT_SECONDS, TimeUnit.SECONDS);
    return refused;
  }

  @Test
  void 갱신_대상을_고른_뒤_분류되면_청구하지_않고_해제하면_한_번만_청구한다() {
    Due due = renewalDue();
    classifyAfterTargetsAreRead(due);

    jobService.runRenewals(Instant.now());

    assertThat(classified(due)).isTrue();
    assertThat(gateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");

    release(due);
    jobService.runRenewals(Instant.now());
    jobService.runRenewals(Instant.now());

    assertThat(gateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
  }

  @Test
  void 첫_자동_청구_대상을_고른_뒤_분류되면_청구하지_않는다() {
    long event =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
    Due due = due(seed -> seed.status("TRIAL").trial(event, daysFromNow(-61), daysFromNow(-1)));
    classifyAfterTargetsAreRead(due);

    jobService.runFirstCharges(Instant.now());

    assertThat(gateway.charges()).isEmpty();
    assertThat(subscriptionStatus(due)).isEqualTo("TRIAL");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
  }

  @Test
  void 재시도_대상을_고른_뒤_분류되면_다시_청구하지_않는다() {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    jdbcTemplate.update("UPDATE billing_invoice SET next_retry_at = now() - interval '1 minute'");
    classifyAfterTargetsAreRead(due);

    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
  }

  @Test
  void 연체_대상을_고른_뒤_분류되면_이용을_제한하지_않는다() {
    Due due = pastDue(9);
    classifyAfterTargetsAreRead(due);

    jobService.runDelinquency(Instant.now());

    assertThat(subscriptionStatus(due)).isEqualTo("PAST_DUE_GRACE");
  }

  @Test
  void 청구서를_만든_뒤_시도를_저장하기_전에_분류되면_보내지_않고_해제하면_같은_청구서로_한_번_청구한다() {
    Due due = renewalDue();
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                classify(due);
              }
              return invocation.callRealMethod();
            })
        .when(chargeService)
        .chargeScheduledRenewal(any());

    jobService.runRenewals(Instant.now());

    long invoiceId = onlyInvoice();
    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("UNBILLED");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();

    release(due);
    jobService.runRenewals(Instant.now());

    assertThat(onlyInvoice()).isEqualTo(invoiceId);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(gateway.charges()).hasSize(1);
  }

  @Test
  void 결제_요청을_보낸_동안에는_분류를_거절하고_결과가_확정되면_분류한다() throws Exception {
    Due due = renewalDue();

    ErrorCode refused =
        duringCharge(() -> jobService.runRenewals(Instant.now()), () -> classify(due));

    assertThat(refused).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(classified(due)).isFalse();
    assertThat(invoiceStatus(onlyInvoice())).isEqualTo("PAID");
    assertThat(gateway.charges()).hasSize(1);
    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    ageAttempts(Duration.ofMinutes(5));
    classify(due);
    assertThat(classified(due)).isTrue();
  }

  @Test
  void 분류된_사무소의_직접_첫_결제를_보낸_동안에는_해제를_거절한다() throws Exception {
    Due due = due(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)));
    classify(due);

    ErrorCode refused =
        duringCharge(
            () -> directPayments.firstPayment(due.owner().principal(), null), () -> release(due));

    assertThat(refused).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(classified(due)).isTrue();
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
    assertThat(gateway.charges()).hasSize(1);
    ageAttempts(Duration.ofMinutes(5));
    release(due);
    assertThat(classified(due)).isFalse();
  }

  @Test
  void 결과를_모르는_결제가_있으면_분류를_거절하고_원래_주문_조회로_확정된_뒤에만_분류한다() {
    Due due = renewalDue();
    gateway.respondWith(PaymentStatus.VERIFYING);
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    String order = orderOf(invoiceId);

    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    jobService.runRenewals(Instant.now());
    jobService.runRetries(Instant.now());
    jobService.runReconciliation();
    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    gateway.resolve(order, PaymentStatus.SUCCEEDED);
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    ageAttempts(Duration.ofMinutes(5));
    jobService.runReconciliation();
    jobService.runReconciliation();
    classify(due);

    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(orderOf(invoiceId)).isEqualTo(order);
    assertThat(gateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(1);
  }

  @Test
  void 승인_뒤_저장_전에_멈추면_분류를_거절하고_재시작_뒤_원래_주문으로_확정한다() {
    Due due = renewalDue();
    doThrow(new IllegalStateException("반영 전 중단"))
        .doCallRealMethod()
        .when(transitions)
        .onPaid(any(), any());
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PROCESSING");

    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = now() - interval '20 minutes'");
    jobService.recoverInterruptedCharges(Instant.now());
    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    jobService.runReconciliation();
    classify(due);

    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(gateway.charges()).hasSize(1);
  }

  @Test
  void 구독_잠금만_쓰는_이전_이미지가_시도를_저장하는_중이면_분류는_기다렸다가_거절한다() throws Exception {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    CountDownLatch stored = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    Future<?> preparing =
        executor.submit(
            () ->
                transactionTemplate.executeWithoutResult(
                    status -> {
                      advisoryLock.lockForTransaction(
                          "billing:subscription:" + due.subscriptionId());
                      jdbcTemplate.update(
                          "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id,"
                              + " pg_credential_ref, invoice_id, attempt_no, result, pg_order_id,"
                              + " idempotency_key) VALUES ('TEST', 'sairo-stub',"
                              + " 'sairo-stub-credential', ?, 1, 'PROCESSING', ?, ?)",
                          invoiceId,
                          "ORDER-" + invoiceId,
                          UUID.randomUUID().toString());
                      jdbcTemplate.update(
                          "UPDATE billing_invoice SET status = 'PROCESSING' WHERE id = ?",
                          invoiceId);
                      stored.countDown();
                      awaitLatch(commit);
                    }));
    Future<ErrorCode> classification;
    try {
      awaitLatch(stored);
      classification = executor.submit(() -> errorOf(() -> classify(due)));
      awaitDoneOrBlocked(classification);
    } finally {
      commit.countDown();
    }
    preparing.get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(classification.get(WAIT_SECONDS, TimeUnit.SECONDS))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(classified(due)).isFalse();
  }

  @Test
  void 분류_잠금만_쓰는_이전_이미지가_분류하는_중이면_자동_청구는_기다렸다가_보내지_않는다() throws Exception {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    CountDownLatch recorded = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    Future<?> classification =
        executor.submit(
            () ->
                transactionTemplate.executeWithoutResult(
                    status -> {
                      jdbcTemplate.update(
                          "INSERT INTO billing_internal_test_office_event (office_id, action,"
                              + " operator_id, reason) VALUES (?, 'CLASSIFY', ?, '시험')",
                          due.officeId(),
                          operatorId);
                      recorded.countDown();
                      awaitLatch(commit);
                    }));
    Future<ErrorCode> charge;
    try {
      awaitLatch(recorded);
      charge =
          executor.submit(() -> errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)));
      awaitDoneOrBlocked(charge);
    } finally {
      commit.countDown();
    }
    classification.get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(charge.get(WAIT_SECONDS, TimeUnit.SECONDS)).isEqualTo(ErrorCode.FEATURE_NOT_OPEN);
    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("UNBILLED");
  }

  @Test
  void 조회가_끝나지_않은_주문은_해소도_새_결제도_하지_않고_조회가_끝난_뒤_한_번만_다시_보낸다() {
    Due due = renewalDue();
    gateway.respondWith(PaymentStatus.VERIFYING);
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    String firstOrder = orderOf(invoiceId);
    gateway.forgetOrder(firstOrder);
    AtomicBoolean once = new AtomicBoolean();
    List<String> releaseRefusals = new CopyOnWriteArrayList<>();
    List<String> statusWhileInquiring = new CopyOnWriteArrayList<>();
    List<Integer> chargesWhileInquiring = new CopyOnWriteArrayList<>();
    doAnswer(
            invocation -> {
              Object late = invocation.callRealMethod();
              if (once.compareAndSet(false, true)) {
                try {
                  releaseOrder();
                } catch (BusinessException e) {
                  releaseRefusals.add(String.valueOf(e.getDetails().get("reason")));
                }
                makeRetryDue();
                jobService.runRetries(Instant.now());
                statusWhileInquiring.add(invoiceStatus(invoiceId));
                chargesWhileInquiring.add(gateway.charges().size());
              }
              return late;
            })
        .when(gateway)
        .inquire(any());

    ageAttempts(Duration.ofHours(2));
    chargeService.reconcile(invoiceId);

    assertThat(releaseRefusals).containsExactly("INQUIRY_UNFINISHED");
    assertThat(statusWhileInquiring).containsExactly("VERIFYING");
    assertThat(chargesWhileInquiring).containsExactly(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(gateway.charges()).hasSize(1);

    makeRetryDue();
    jobService.runRetries(Instant.now());
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).hasSize(2);
    String secondOrder = orderOf(invoiceId);
    assertThat(secondOrder).isNotEqualTo(firstOrder);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(text("SELECT result FROM billing_charge_attempt WHERE pg_order_id = ?", secondOrder))
        .isEqualTo("VERIFYING");

    gateway.resolve(secondOrder, PaymentStatus.SUCCEEDED);
    ageAttempts(Duration.ofMinutes(5));
    jobService.runReconciliation();
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(gateway.charges()).hasSize(2);
  }

  @Test
  void 시도를_저장하고_오래_멈춘_요청은_회수_작업이_지나간_뒤_깨어나면_보내지_않고_시도를_닫는다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        recoverInAnotherWorker();
                      }
                    });
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();

    ErrorCode stopped = errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId));

    assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  private void assertClosedUnsentAndChargedOnceLater(long invoiceId) {
    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("UNBILLED");
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .isEqualTo("FAILED " + FailureCategories.NOT_SENT);
    jobService.recoverInterruptedCharges(Instant.now().plus(Duration.ofHours(1)));
    jobService.runReconciliation();
    assertThat(unresolvedEntries()).isEmpty();
    assertThat(ordersOnHold()).isEmpty();

    chargeService.chargeScheduledRenewal(invoiceId);

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(2);
  }

  private void recoverInAnotherWorker() {
    inAnotherWorker(
        () -> {
          ageAttempts(Duration.ofMinutes(20));
          jobService.recoverInterruptedCharges(Instant.now());
        });
  }

  private void ageAttempts(Duration age) {
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = ?",
        Timestamp.from(Instant.now().minus(age)));
  }

  private void inAnotherWorker(Runnable work) {
    try {
      executor.submit(work).get(WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private void beforeFirstChargeIsSent(Runnable meanwhile) {
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                inAnotherWorker(meanwhile);
              }
              return invocation.callRealMethod();
            })
        .when(gateway)
        .charge(any());
  }

  @Test
  void 전송_직전에_오래_멈춘_요청이_살아_있으면_회수도_404_확정도_미루고_한_번만_승인한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicReference<String> whileStopped = new AtomicReference<>();
    AtomicReference<Optional<ErrorCode>> refused = new AtomicReference<>();
    beforeFirstChargeIsSent(
        () -> {
          ageAttempts(Duration.ofHours(2));
          jobService.recoverInterruptedCharges(Instant.now());
          jobService.runReconciliation();
          whileStopped.set(invoiceStatus(invoiceId));
          jdbcTemplate.update(
              "UPDATE billing_invoice SET next_retry_at = now() - interval '1 minute'"
                  + " WHERE status = 'FAILED'");
          jobService.runRetries(Instant.now());
          refused.set(Optional.ofNullable(errorOf(() -> classify(due))));
        });

    chargeService.chargeScheduledRenewal(invoiceId);

    assertThat(gateway.charges()).hasSize(1);
    assertThat(whileStopped.get()).isEqualTo("PROCESSING");
    assertThat(refused.get()).contains(ErrorCode.PAYMENT_VERIFYING);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(1);
    classify(due);
    assertThat(classified(due)).isTrue();
  }

  @Test
  void 이전_이미지가_이미_회수한_시도도_보내는_작업자가_살아_있으면_404로_실패_확정하지_않는다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicReference<String> whileStopped = new AtomicReference<>();
    beforeFirstChargeIsSent(
        () -> {
          ageAttempts(Duration.ofHours(2));
          jdbcTemplate.update("UPDATE billing_charge_attempt SET result = 'VERIFYING'");
          jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");
          jobService.runReconciliation();
          whileStopped.set(invoiceStatus(invoiceId));
        });

    chargeService.chargeScheduledRenewal(invoiceId);

    assertThat(whileStopped.get()).isEqualTo("VERIFYING");
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(gateway.charges()).hasSize(1);
  }

  @Test
  void 보내지_못한_시도는_작업자가_끝난_뒤_회수되고_주문이_없다고_확인될_때까지_분류를_거절한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    doThrow(new AssertionError("프로세스 중단")).doCallRealMethod().when(gateway).charge(any());

    assertThatThrownBy(() -> chargeService.chargeScheduledRenewal(invoiceId))
        .isInstanceOf(AssertionError.class);
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    jobService.runReconciliation();

    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(gateway.charges()).isEmpty();
    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(classified(due)).isFalse();

    ageAttempts(Duration.ofHours(2));
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    classify(due);
    assertThat(classified(due)).isTrue();
  }

  private void afterCommitOfCurrentTransaction(Runnable meanwhile) {
    onCommitOfCurrentTransaction(() -> inAnotherWorker(meanwhile));
  }

  private static void onCommitOfCurrentTransaction(Runnable work) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            work.run();
          }
        });
  }

  private void loseSendLock(long invoiceId) {
    String key = PaymentSendLock.billingInvoice(invoiceId);
    List<Boolean> terminated =
        jdbcTemplate.queryForList(
            "SELECT pg_terminate_backend(pid) FROM pg_locks WHERE locktype = 'advisory'"
                + " AND granted AND objsubid = 1"
                + " AND ((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0)",
            Boolean.class,
            key);
    assertThat(terminated).containsExactly(true);
    await()
        .atMost(Duration.ofSeconds(WAIT_SECONDS))
        .until(
            () ->
                Boolean.TRUE.equals(
                    transactionTemplate.execute(
                        status -> advisoryLock.tryLockForTransaction(key))));
  }

  @Test
  void 전송_직전에_잠금_접속이_끊긴_요청은_회수와_재결제가_끝난_뒤_깨어나도_보내지_않는다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    Clock clock = (Clock) ReflectionTestUtils.getField(chargeService, "clock");
    AtomicInteger reads = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (reads.incrementAndGet() == 3) {
                afterCommitOfCurrentTransaction(
                    () -> {
                      ReflectionTestUtils.setField(
                          chargeService, "clock", Clock.offset(clock, Duration.ofMinutes(20)));
                      loseLockAndHoldTheOrder(invoiceId);
                      ageAttempts(Duration.ofHours(2));
                      releaseOrder();
                      makeRetryDue();
                      jobService.runRetries(Instant.now());
                    });
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    ErrorCode stopped;
    try {
      stopped = errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId));
    } finally {
      ReflectionTestUtils.setField(chargeService, "clock", clock);
    }

    assertThat(gateway.charges()).hasSize(1);
    assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(2);
    assertThat(count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'SUCCESS'"))
        .isEqualTo(1);
  }

  @Test
  void 시도를_저장한_뒤_잠금_접속이_끊기면_보내지_않고_시도를_닫아_다음에_한_번만_결제한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                afterCommitOfCurrentTransaction(() -> loseSendLock(invoiceId));
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();

    ErrorCode stopped = errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId));

    assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 회수_기준보다_짧아도_시도를_저장하고_오래_지나면_보내지_않고_시도를_닫아_다음에_한_번만_결제한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                afterCommitOfCurrentTransaction(() -> ageAttempts(Duration.ofMinutes(1)));
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();

    ErrorCode stopped = errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId));

    assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 마지막_확인이_오류로_끝나면_보내지_않고_시도를_닫아_다음에_한_번만_결제한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (reads.incrementAndGet() == 3) {
                throw new IllegalStateException("마지막 확인 오류");
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    assertThat(errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);

    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 보내지_않은_시도를_바로_닫지_못하면_처리_중으로_남겼다가_회수_작업이_닫아_다음에_한_번만_결제한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    AtomicBoolean closingFails = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              int read = reads.incrementAndGet();
              if (read == 2) {
                afterCommitOfCurrentTransaction(() -> loseSendLock(invoiceId));
              }
              if (read >= 3 && closingFails.get()) {
                throw new IllegalStateException("닫는 기록 실패");
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    ErrorCode stopped = errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId));

    closingFails.set(false);
    assertThat(gateway.charges()).isEmpty();
    assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    jobService.recoverInterruptedCharges(Instant.now());
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PROCESSING");
    jobService.recoverInterruptedCharges(Instant.now().plus(Duration.ofMinutes(20)));
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 보내지_않은_시도를_닫은_응답만_잃으면_다시_확인해_닫힌_것으로_보고_다음에_한_번만_결제한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    doAnswer(
            invocation -> {
              int read = reads.incrementAndGet();
              if (read == 2) {
                afterCommitOfCurrentTransaction(() -> loseSendLock(invoiceId));
              }
              if (read == 3) {
                onCommitOfCurrentTransaction(
                    () -> {
                      throw new IllegalStateException("저장 결과를 모름");
                    });
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    assertThat(errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);

    assertThat(reads.get()).isEqualTo(4);
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 닫기를_다시_시도하는_사이_승인_기록이_생기면_닫지_않고_보류한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    doAnswer(
            invocation -> {
              int read = reads.incrementAndGet();
              if (read == 2) {
                afterCommitOfCurrentTransaction(() -> loseSendLock(invoiceId));
              }
              if (read == 3) {
                inAnotherWorker(() -> recordEntry(due, invoiceId, "PG_ONLY", 39_900L));
                throw new IllegalStateException("닫는 기록 실패");
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    assertThat(errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    assertThat(reads.get()).isEqualTo(4);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PROCESSING");
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 보내지_않고_닫은_시도는_대사_조회_불명으로_보류하지_않고_승인이_발견될_때만_보류한다(boolean approved) {
    Due due = renewalDue();
    long invoiceId = savedButNeverSent(due, false);
    jobService.recoverInterruptedCharges(Instant.now());
    String order = orderOf(invoiceId);
    if (approved) {
      gateway.recordApproval(order, "found-payment-key", 39_900);
    } else {
      gateway.resolve(order, PaymentStatus.VERIFYING);
    }

    assertThat(dailyReconciliation.run(TimeRules.displayDate(Instant.now()))).isTrue();

    if (!approved) {
      assertClosedUnsentAndChargedOnceLater(invoiceId);
      return;
    }
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"NOT_SENT_YET UNBILLED null null", "NOT_SENT_YET UNKNOWN null null"})
  void 실패로_끝난_시도의_사유가_보내지_않은_기록과_같아도_보류_항목을_만든다(String reason) {
    Due due = renewalDue();
    long invoiceId = savedButNeverSent(due, false);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'FAILED', failure_category = 'OTHER',"
            + " failure_reason = ?, resolved_at = now()",
        reason);
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED'");

    jobService.recoverInterruptedCharges(Instant.now());

    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  private void recordEntry(Due due, long invoiceId, String status, Long approvedAmount) {
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, pg_amount, status)"
            + " VALUES (current_date, 'PG_QUERY', ?, ?, ?, 39900, ?, ?)",
        orderOf(invoiceId),
        invoiceId,
        due.officeId(),
        approvedAmount,
        status);
  }

  private void stopRightAfterTheAttemptIsSaved() {
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                onCommitOfCurrentTransaction(
                    () -> {
                      throw new AssertionError("프로세스 중단");
                    });
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 시도를_저장한_직후_서버가_꺼지면_회수_작업이_보내기_전_상태로_되돌려_다음에_한_번만_결제한다(boolean seenByPreviousServer) {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDueNow();
    String scheduled = text("SELECT next_retry_at::text FROM billing_invoice");
    stopRightAfterTheAttemptIsSaved();

    assertThatThrownBy(() -> chargeService.charge(invoiceId)).isInstanceOf(AssertionError.class);
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .startsWith("PROCESSING " + BeforeSend.MARK);
    if (seenByPreviousServer) {
      jdbcTemplate.update("UPDATE billing_charge_attempt SET result = 'VERIFYING'");
      jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");
    }
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());

    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(text("SELECT next_retry_at::text FROM billing_invoice")).isEqualTo(scheduled);
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .isEqualTo("FAILED " + FailureCategories.NOT_SENT);
    assertThat(unresolvedEntries()).isEmpty();
    assertThat(ordersOnHold()).isEmpty();
    assertThat(gateway.charges()).isEmpty();
    chargeService.charge(invoiceId);
    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 회수를_기다리다_놓친_재시도는_예정일_뒤에_새로_동의했으면_대표가_누를_때만_결제한다(boolean consentedAnew) {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDueNow();
    stopRightAfterTheAttemptIsSaved();
    assertThatThrownBy(() -> chargeService.charge(invoiceId)).isInstanceOf(AssertionError.class);
    jobService.runRetries(Instant.now());
    if (consentedAnew) {
      newConsent(due);
    }
    ageAttempts(Duration.ofMinutes(20));

    jobService.recoverInterruptedCharges(Instant.now());
    jobService.runRetries(Instant.now());

    if (consentedAnew) {
      assertThat(gateway.charges()).isEmpty();
      assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
      assertThat(count("SELECT count(*) FROM billing_invoice WHERE next_retry_at IS NULL"))
          .isEqualTo(1);
      directPayments.retryPayment(due.owner().principal());
    }
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 회수를_기다리는_예약_청구는_작업을_성공으로_끝내지_않고_회수된_뒤_한_번만_청구한다(boolean seenByPreviousServer) {
    renewalDue();
    AtomicInteger reads = new AtomicInteger();
    AtomicBoolean closable = new AtomicBoolean();
    doAnswer(
            invocation -> {
              int read = reads.incrementAndGet();
              if (read == 2) {
                afterCommitOfCurrentTransaction(() -> loseSendLock(onlyInvoice()));
              }
              if (read >= 3 && !closable.get()) {
                throw new IllegalStateException("닫는 기록 실패");
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    jobService.runRenewals(Instant.now());
    closable.set(true);
    if (seenByPreviousServer) {
      jdbcTemplate.update("UPDATE billing_charge_attempt SET result = 'VERIFYING'");
      jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");
    }
    assertThat(renewalJob()).isEqualTo("FAILED PAYMENT_VERIFYING");
    jobService.runRenewals(Instant.now());

    assertThat(renewalJob()).isEqualTo("FAILED PAYMENT_VERIFYING");
    assertThat(gateway.charges()).isEmpty();
    jobService.recoverInterruptedCharges(Instant.now().plus(Duration.ofMinutes(20)));
    jobService.runRenewals(Instant.now());
    jobService.runRenewals(Instant.now());

    assertThat(renewalJob()).isEqualTo("SUCCESS");
    assertThat(gateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice")).isEqualTo(1);
    assertThat(invoiceStatus(onlyInvoice())).isEqualTo("PAID");
  }

  @ParameterizedTest
  @ValueSource(strings = {FailureCategories.NOT_SENT, FailureCategories.RELEASED_BY_OPERATOR})
  void 결제사가_내부_종료_코드와_같은_문자열로_거절해도_거절로_보지_않고_보류한다(String code) {
    renewalDue();
    gateway.respondWith(PaymentStatus.FAILED);
    gateway.failWithCode(code);

    jobService.runRenewals(Instant.now());

    assertThat(invoiceStatus(onlyInvoice())).isEqualTo("VERIFYING");
    assertThat(ordersOnHold()).hasSize(1);
    assertThat(gateway.charges()).hasSize(1);
  }

  private String renewalJob() {
    return text(
        "SELECT concat_ws(' ', status, error_code) FROM system_job_run"
            + " WHERE job_name = 'billing-renewal'");
  }

  private long savedButNeverSent(Due due, boolean seenByPreviousServer) {
    long invoiceId = invoice(due, "UNBILLED");
    stopRightAfterTheAttemptIsSaved();
    assertThatThrownBy(() -> chargeService.chargeScheduledRenewal(invoiceId))
        .isInstanceOf(AssertionError.class);
    if (seenByPreviousServer) {
      jdbcTemplate.update("UPDATE billing_charge_attempt SET result = 'VERIFYING'");
      jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");
    }
    ageAttempts(Duration.ofMinutes(20));
    return invoiceId;
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 회수하는_도중에_보내던_작업자의_잠금이_풀려도_보내지_않은_시도를_보류하지_않고_다음_회차에_닫는다(boolean seenByPreviousServer) {
    Due due = renewalDue();
    long invoiceId = savedButNeverSent(due, seenByPreviousServer);
    AtomicReference<PaymentSendLock.Held> sender =
        new AtomicReference<>(paymentSendLock.hold(PaymentSendLock.billingInvoice(invoiceId)));
    AtomicInteger reads = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (reads.incrementAndGet() == 2) {
                sender.getAndSet(null).close();
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    jobService.recoverInterruptedCharges(Instant.now());

    assertThat(reads.get()).isEqualTo(seenByPreviousServer ? 1 : 2);
    assertThat(invoiceStatus(invoiceId))
        .isEqualTo(seenByPreviousServer ? "VERIFYING" : "PROCESSING");
    assertThat(unresolvedEntries()).isEmpty();
    if (sender.get() != null) {
      sender.get().close();
    }
    jobService.recoverInterruptedCharges(Instant.now());
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 이미_보류한_시도도_보내지_않은_기록이_있으면_풀되_승인_기록이_있으면_그대로_막는다(boolean approved) {
    Due due = renewalDue();
    long invoiceId = savedButNeverSent(due, true);
    recordEntry(
        due, invoiceId, approved ? "PG_ONLY" : "VERIFYING", approved ? Long.valueOf(39_900) : null);

    jobService.recoverInterruptedCharges(Instant.now());

    if (!approved) {
      assertClosedUnsentAndChargedOnceLater(invoiceId);
      return;
    }
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 마지막_확인_전에_전송_시간이_지나고_닫지도_못하면_보내지_않은_기록이_남아_회수_작업이_닫는다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    AtomicBoolean closingFails = new AtomicBoolean(true);
    doAnswer(
            invocation -> {
              int read = reads.incrementAndGet();
              if (read == 2) {
                afterCommitOfCurrentTransaction(() -> ageAttempts(Duration.ofMinutes(1)));
              }
              if (read >= 4 && closingFails.get()) {
                throw new IllegalStateException("닫는 기록 실패");
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    assertThat(errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    closingFails.set(false);
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .startsWith("PROCESSING " + BeforeSend.MARK);
    jobService.recoverInterruptedCharges(Instant.now().plus(Duration.ofMinutes(20)));
    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 첫_결제_시도를_저장한_직후_서버가_꺼져도_회수된_뒤_다시_결제할_수_있다() {
    Due due = due(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)));
    Runnable pay = () -> directPayments.firstPayment(due.owner().principal(), null);
    stopRightAfterTheAttemptIsSaved();

    assertThatThrownBy(pay::run).isInstanceOf(AssertionError.class);
    assertThat(errorOf(pay)).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());
    jobService.runReconciliation();
    assertThat(gateway.charges()).isEmpty();
    pay.run();

    assertThat(gateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  @Test
  void 시도를_저장한_직후_서버가_꺼지고_구독이_끝났으면_회수할_때_청구서를_취소한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    stopRightAfterTheAttemptIsSaved();

    assertThatThrownBy(() -> chargeService.chargeScheduledRenewal(invoiceId))
        .isInstanceOf(AssertionError.class);
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'ENDED', ended_at = now() WHERE id = ?",
        due.subscriptionId());
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());

    assertThat(invoiceStatus(invoiceId)).isEqualTo("CANCELLED");
    assertThat(ordersOnHold()).isEmpty();
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, Integer.MAX_VALUE})
  void 마지막_확인이_저장된_뒤_응답을_받지_못하면_보내지_않고_닫기를_다시_시도해도_못_닫을_때만_보류한다(int failures) {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    AtomicInteger closingFailures = new AtomicInteger(failures);
    doAnswer(
            invocation -> {
              int read = reads.incrementAndGet();
              if (read == 3) {
                onCommitOfCurrentTransaction(
                    () -> {
                      throw new IllegalStateException("저장 결과를 모름");
                    });
              }
              if (read >= 4 && closingFailures.getAndDecrement() > 0) {
                throw new IllegalStateException("닫는 기록 실패");
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    ErrorCode stopped = errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId));

    closingFailures.set(0);
    assertThat(gateway.charges()).isEmpty();
    if (failures <= 1) {
      assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
      assertClosedUnsentAndChargedOnceLater(invoiceId);
      return;
    }
    assertThat(stopped).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_charge_attempt WHERE failure_reason IS NULL"))
        .isEqualTo(1);
    jobService.recoverInterruptedCharges(Instant.now().plus(Duration.ofMinutes(20)));
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(ordersOnHold()).hasSize(1);

    ageAttempts(Duration.ofHours(2));
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  private void assertClosedByInquiry(Due due, long invoiceId) {
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(subscriptionStatus(due)).isEqualTo("PAST_DUE_GRACE");
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .isEqualTo("FAILED " + FailureCategories.CLOSED_BY_INQUIRY);
    assertThat(unresolvedEntries()).isEmpty();
    assertThat(ordersOnHold()).isEmpty();
  }

  private void assertPaidByANewOrder(Due due, long invoiceId) {
    String closed = orderOf(invoiceId);
    int sent = gateway.charges().size();
    chargeService.charge(invoiceId);
    assertThat(gateway.charges()).hasSize(sent + 1);
    assertThat(orderOf(invoiceId)).isNotEqualTo(closed);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'SUCCESS'"))
        .isEqualTo(1);
  }

  private enum Interrupted {
    UNMARKED_BY_THE_PREVIOUS_SERVER,
    AFTER_THE_FINAL_CHECK,
    DECLINE_NOT_SAVED,
    DECLINE_NOT_SAVED_AND_ORDER_MISSING,
    DECLINE_NOT_SAVED_AND_ORDER_ABORTED
  }

  private long interrupted(Due due, Interrupted how) {
    if (how == Interrupted.UNMARKED_BY_THE_PREVIOUS_SERVER) {
      long invoiceId = savedButNeverSent(due, false);
      jdbcTemplate.update("UPDATE billing_charge_attempt SET failure_reason = NULL");
      return invoiceId;
    }
    long invoiceId = invoice(due, "UNBILLED");
    if (how == Interrupted.AFTER_THE_FINAL_CHECK) {
      doThrow(new AssertionError("프로세스 중단")).doCallRealMethod().when(gateway).charge(any());
      assertThatThrownBy(() -> chargeService.chargeScheduledRenewal(invoiceId))
          .isInstanceOf(AssertionError.class);
      return invoiceId;
    }
    gateway.respondWith(PaymentStatus.FAILED);
    gateway.failWithCode("REJECT_CARD_PAYMENT");
    doThrow(new OptimisticLockingFailureException("카드 변경과 충돌"))
        .doCallRealMethod()
        .when(transitions)
        .onFailed(any(), any(), any());
    assertThatThrownBy(() -> chargeService.chargeScheduledRenewal(invoiceId))
        .isInstanceOf(OptimisticLockingFailureException.class);
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    if (how == Interrupted.DECLINE_NOT_SAVED_AND_ORDER_MISSING) {
      gateway.forgetOrder(orderOf(invoiceId));
    } else if (how == Interrupted.DECLINE_NOT_SAVED_AND_ORDER_ABORTED) {
      doReturn(new PaymentResult(PaymentStatus.FAILED, null, "ABORTED"))
          .when(gateway)
          .inquire(any(), anyLong());
    }
    return invoiceId;
  }

  @ParameterizedTest
  @CsvSource({
    "UNMARKED_BY_THE_PREVIOUS_SERVER,false",
    "UNMARKED_BY_THE_PREVIOUS_SERVER,true",
    "AFTER_THE_FINAL_CHECK,false",
    "AFTER_THE_FINAL_CHECK,true",
    "DECLINE_NOT_SAVED,false",
    "DECLINE_NOT_SAVED,true",
    "DECLINE_NOT_SAVED_AND_ORDER_MISSING,false",
    "DECLINE_NOT_SAVED_AND_ORDER_MISSING,true",
    "DECLINE_NOT_SAVED_AND_ORDER_ABORTED,false",
    "DECLINE_NOT_SAVED_AND_ORDER_ABORTED,true"
  })
  void 결과를_저장하지_못한_시도는_주문_조회로_승인이_없다고_확인되면_닫고_늦은_승인이_없을_때만_다시_결제한다(
      Interrupted how, boolean approvedLater) {
    Due due = renewalDue();
    long invoiceId = interrupted(due, how);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PROCESSING");
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    jobService.runReconciliation();
    if (how != Interrupted.DECLINE_NOT_SAVED
        && how != Interrupted.DECLINE_NOT_SAVED_AND_ORDER_ABORTED) {
      assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
      assertThat(unresolvedEntries()).hasSize(1);
      ageAttempts(Duration.ofHours(1));
      jobService.runReconciliation();
      assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
      ageAttempts(Duration.ofMinutes(61));
      jobService.runReconciliation();
    }
    assertClosedByInquiry(due, invoiceId);

    if (!approvedLater) {
      assertPaidByANewOrder(due, invoiceId);
      return;
    }
    int sent = gateway.charges().size();
    doCallRealMethod().when(gateway).inquire(any(), anyLong());
    gateway.recordApproval(orderOf(invoiceId), "late-payment-key", 39_900);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    makeRetryDue();
    jobService.runRetries(Instant.now());
    jobService.runReconciliation();
    assertThat(gateway.charges()).hasSize(sent);
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "NEVER_SENT_MARK",
        "VERIFYING",
        "CLOSED",
        "FAILED_BY_THE_PREVIOUS_SERVER",
        "DECLINED"
      })
  void 승인_기록이_있어도_조회로_전액_취소가_확인되면_보류를_풀고_취소_사실을_남긴다(String attempt) {
    Due due = renewalDue();
    boolean neverSent = attempt.equals("NEVER_SENT_MARK");
    long invoiceId = neverSent ? savedButNeverSent(due, false) : heldAfterCrash(due);
    ageAttempts(Duration.ofHours(2));
    if (!neverSent && !attempt.equals("VERIFYING")) {
      jobService.runReconciliation();
      assertClosedByInquiry(due, invoiceId);
    }
    if (attempt.equals("FAILED_BY_THE_PREVIOUS_SERVER")) {
      jdbcTemplate.update("UPDATE billing_charge_attempt SET failure_reason = 'CANCELED'");
    } else if (attempt.equals("DECLINED")) {
      jdbcTemplate.update(
          "UPDATE billing_charge_attempt SET failure_reason = 'REJECT_CARD_PAYMENT'");
    }
    recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    gateway.recordCanceledApproval(orderOf(invoiceId), 39_900);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    jobService.runReconciliation();

    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .isEqualTo(
            "FAILED "
                + (attempt.equals("DECLINED")
                    ? "REJECT_CARD_PAYMENT"
                    : FailureCategories.CLOSED_BY_INQUIRY));
    assertThat(unresolvedEntries()).isEmpty();
    assertThat(ordersOnHold()).isEmpty();
    assertThat(
            text(
                "SELECT pg_amount || ' ' || difference_reason || ' ' || resolution_evidence"
                    + " FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"))
        .contains("39900", "전액 취소", "CANCELED", "남은 금액 0원");
    assertPaidByANewOrder(due, invoiceId);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "PARTLY_CANCELED",
        "ANOTHER_AMOUNT",
        "AMOUNT_UNKNOWN",
        "UNDETERMINED",
        "MISSING",
        "ABORTED",
        "REJECT_CARD_PAYMENT"
      })
  void 승인_기록이_있으면_전액_취소가_확인되지_않는_한_보류를_풀지_않는다(String found) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    switch (found) {
      case "PARTLY_CANCELED" -> {
        gateway.recordCanceledApproval(order, 39_900);
        doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L))
            .when(gateway)
            .lookup(any());
      }
      case "ANOTHER_AMOUNT" -> gateway.recordCanceledApproval(order, 30_000);
      case "AMOUNT_UNKNOWN" -> {
        gateway.recordCanceledApproval(order, 39_900);
        doThrow(new IllegalStateException("조회 실패")).when(gateway).lookup(any());
      }
      case "UNDETERMINED" -> gateway.resolve(order, PaymentStatus.VERIFYING);
      case "MISSING" -> gateway.forgetOrder(order);
      default ->
          doReturn(new PaymentResult(PaymentStatus.FAILED, null, found))
              .when(gateway)
              .inquire(any(), anyLong());
    }

    jobService.runReconciliation();

    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(openApprovalAmounts())
        .isEqualTo("PARTLY_CANCELED".equals(found) ? List.of(39_900L, 29_900L) : List.of(39_900L));
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 승인_기록의_남은_금액이_달라지면_앞_기록은_두고_최신_금액을_한_번만_더_남긴다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    gateway.recordCanceledApproval(order, 39_900);
    doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L))
        .when(gateway)
        .lookup(any());

    jobService.runReconciliation();
    jobService.runReconciliation();
    assertThat(dailyReconciliation.run(TimeRules.displayDate(Instant.now()))).isTrue();

    assertThat(openApprovalAmounts()).containsExactly(39_900L, 29_900L);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);
    assertThat(heldChargeOrders.byOrder(order).orElseThrow().entryId())
        .isEqualTo(count("SELECT max(id) FROM billing_reconciliation_entry"));

    doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 20_000L))
        .when(gateway)
        .lookup(any());
    jobService.runReconciliation();
    assertThat(openApprovalAmounts()).containsExactly(39_900L, 29_900L, 19_900L);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();

    doCallRealMethod().when(gateway).lookup(any());
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  @Test
  void 일부만_취소됐다는_조회도_남은_금액을_기록하고_보류를_유지한다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    gateway.recordCanceledApproval(order, 39_900);
    doReturn(new PaymentResult(PaymentStatus.VERIFYING, null, PaymentGateway.PARTIAL_CANCELED))
        .when(gateway)
        .inquire(any(), anyLong());
    doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L))
        .when(gateway)
        .lookup(any());

    jobService.runReconciliation();
    jobService.runReconciliation();

    assertThat(openApprovalAmounts()).containsExactly(39_900L, 29_900L);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    doThrow(new IllegalStateException("조회 실패")).when(gateway).lookup(any());
    jobService.runReconciliation();
    assertThat(openApprovalAmounts()).containsExactly(39_900L, 29_900L);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"true,false", "true,true", "false,false", "false,true"})
  void 조회로_닫은_주문이_일부만_취소됐으면_전액_취소가_확인될_때까지_새_결제를_보내지_않는다(
      boolean foundWhilePaying, boolean amountUnknownAtFirst) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    doReturn(new PaymentResult(PaymentStatus.VERIFYING, null, PaymentGateway.PARTIAL_CANCELED))
        .when(gateway)
        .inquire(any(), anyLong());
    TransactionSnapshot partlyCancelled =
        new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L);
    if (amountUnknownAtFirst) {
      doThrow(new IllegalStateException("조회 실패"))
          .doReturn(partlyCancelled)
          .when(gateway)
          .lookup(any());
    } else {
      doReturn(partlyCancelled).when(gateway).lookup(any());
    }

    if (foundWhilePaying) {
      assertThat(errorOf(() -> chargeService.charge(invoiceId)))
          .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    } else {
      jobService.runReconciliation();
    }
    assertThat(openApprovals()).isEqualTo(1);
    jobService.runReconciliation();
    assertThat(openApprovalAmounts().getLast()).isEqualTo(29_900L);

    doCallRealMethod().when(gateway).inquire(any(), anyLong());
    doCallRealMethod().when(gateway).lookup(any());
    jobService.runReconciliation();
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    jobService.runRetries(Instant.now().plus(Duration.ofDays(3)));
    assertThat(gateway.charges()).isEmpty();

    gateway.recordCanceledApproval(order, 39_900);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  private enum PartlyCancelledSeenBy {
    RECHECK_OF_CLOSED_ORDER,
    INQUIRY_OF_HELD_ORDER,
    OPERATOR_RELEASE
  }

  @ParameterizedTest
  @CsvSource({
    "RECHECK_OF_CLOSED_ORDER,false",
    "RECHECK_OF_CLOSED_ORDER,true",
    "INQUIRY_OF_HELD_ORDER,false",
    "INQUIRY_OF_HELD_ORDER,true",
    "OPERATOR_RELEASE,false",
    "OPERATOR_RELEASE,true"
  })
  void 일부_취소를_본_쪽이_잔액을_조회하는_사이_먼저_물은_없음_응답이_늦게_와도_새_결제를_보내지_않는다(
      PartlyCancelledSeenBy seenBy, boolean amountUnknown) throws Exception {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    boolean closed = seenBy == PartlyCancelledSeenBy.RECHECK_OF_CLOSED_ORDER;
    if (closed) {
      jobService.runReconciliation();
      assertClosedByInquiry(due, invoiceId);
    }
    CountDownLatch askingAmount = new CountDownLatch(1);
    CountDownLatch amountAnswered = new CountDownLatch(1);
    AtomicReference<Future<?>> other = new AtomicReference<>();
    AtomicInteger inquiries = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (inquiries.incrementAndGet() > 1) {
                return new PaymentResult(
                    PaymentStatus.VERIFYING, null, PaymentGateway.PARTIAL_CANCELED);
              }
              other.set(
                  executor.submit(
                      () -> {
                        if (seenBy == PartlyCancelledSeenBy.OPERATOR_RELEASE) {
                          assertReleaseRefused("LOOKUP_UNDETERMINED");
                        } else {
                          chargeService.reconcileHeldOrders();
                        }
                      }));
              awaitLatch(askingAmount);
              return new PaymentResult(PaymentStatus.FAILED, null, PaymentGateway.ORDER_NOT_FOUND);
            })
        .when(gateway)
        .inquire(any(), anyLong());
    doAnswer(
            invocation -> {
              askingAmount.countDown();
              awaitLatch(amountAnswered);
              if (amountUnknown) {
                throw new IllegalStateException("조회 실패");
              }
              return new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L);
            })
        .when(gateway)
        .lookup(any());

    try {
      if (closed) {
        assertThat(errorOf(() -> chargeService.charge(invoiceId)))
            .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
      } else {
        chargeService.reconcile(invoiceId);
        assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
      }
      assertThat(gateway.charges()).isEmpty();
      assertThat(openApprovals()).isEqualTo(1);
    } finally {
      amountAnswered.countDown();
    }
    other.get().get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(openApprovals()).isEqualTo(1);
    assertThat(openApprovalAmounts().getFirst()).isEqualTo(amountUnknown ? null : 29_900L);
    assertThat(unfinishedInquiries()).isZero();
    doCallRealMethod().when(gateway).inquire(any(), anyLong());
    doCallRealMethod().when(gateway).lookup(any());
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  private void afterNextAttemptIsSaved(Runnable meanwhile) {
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                onCommitOfCurrentTransaction(meanwhile);
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();
  }

  private enum LateAnswer {
    APPROVED(new PaymentResult(PaymentStatus.SUCCEEDED, "late-payment-key", null)),
    PARTLY_CANCELLED(
        new PaymentResult(PaymentStatus.VERIFYING, null, PaymentGateway.PARTIAL_CANCELED)),
    NOT_FOUND(new PaymentResult(PaymentStatus.FAILED, null, PaymentGateway.ORDER_NOT_FOUND));

    private final PaymentResult result;

    LateAnswer(PaymentResult result) {
      this.result = result;
    }
  }

  @ParameterizedTest
  @EnumSource(LateAnswer.class)
  void 새_시도를_저장한_뒤_시작된_이전_주문의_조회가_끝나지_않았으면_보내지_않고_끝나면_그_결과를_따른다(LateAnswer late) throws Exception {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    CountDownLatch asked = new CountDownLatch(1);
    CountDownLatch answered = new CountDownLatch(1);
    AtomicReference<Future<?>> other = new AtomicReference<>();
    afterNextAttemptIsSaved(
        () -> {
          duringNextInquiry(
              () -> {
                asked.countDown();
                awaitLatch(answered);
              },
              late.result);
          other.set(executor.submit(chargeService::reconcileHeldOrders));
          awaitLatch(asked);
        });

    try {
      assertThat(errorOf(() -> chargeService.charge(invoiceId)))
          .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
      assertThat(gateway.charges()).isEmpty();
      assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    } finally {
      answered.countDown();
    }
    other.get().get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(unfinishedInquiries()).isZero();
    if (late == LateAnswer.NOT_FOUND) {
      assertPaidByANewOrder(due, invoiceId);
      return;
    }
    assertThat(openApprovals()).isEqualTo(1);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 보내려는_주문을_다른_작업자가_조회하고_있어도_그_주문은_보낸다() throws Exception {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    CountDownLatch asked = new CountDownLatch(1);
    CountDownLatch answered = new CountDownLatch(1);
    AtomicReference<Future<?>> other = new AtomicReference<>();
    afterNextAttemptIsSaved(
        () -> {
          duringNextInquiry(
              () -> {
                asked.countDown();
                awaitLatch(answered);
              },
              LateAnswer.NOT_FOUND.result);
          other.set(executor.submit(() -> chargeService.reconcile(invoiceId)));
          awaitLatch(asked);
        });

    try {
      chargeService.chargeScheduledRenewal(invoiceId);
    } finally {
      answered.countDown();
    }
    other.get().get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertPaidOnce(due, invoiceId);
    assertThat(unfinishedInquiries()).isZero();
  }

  @Test
  void 이전_주문의_조회는_보내도_되는지_확인하는_동안_기다렸다가_확인이_저장된_뒤에_시작한다() throws Exception {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    AtomicBoolean asked = new AtomicBoolean();
    AtomicBoolean askedBeforeSaved = new AtomicBoolean();
    AtomicReference<Future<?>> other = new AtomicReference<>();
    afterNextAttemptIsSaved(
        () -> {
          doAnswer(
                  invocation -> {
                    asked.set(true);
                    return invocation.callRealMethod();
                  })
              .when(gateway)
              .inquire(any(), anyLong());
          doAnswer(
                  invocation -> {
                    if (other.get() == null) {
                      other.set(executor.submit(chargeService::reconcileHeldOrders));
                      awaitDoneOrBlocked(other.get());
                      askedBeforeSaved.set(asked.get());
                    }
                    return invocation.callRealMethod();
                  })
              .when(billingQueries)
              .chargeRefusedByUnapprovedOffice(anyLong());
        });

    chargeService.charge(invoiceId);
    other.get().get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(askedBeforeSaved).isFalse();
    assertThat(asked).isTrue();
    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(unfinishedInquiries()).isZero();
  }

  @Test
  void 남은_금액을_늦게_알아도_그사이_전액_취소로_닫은_보류를_다시_만들지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    duringNextInquiry(() -> {}, LateAnswer.PARTLY_CANCELLED.result);
    duringNextLookup(
        () -> {
          gateway.recordCanceledApproval(order, 39_900);
          chargeService.reconcileHeldOrders();
        },
        new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L));

    chargeService.reconcile(invoiceId);

    assertThat(openApprovals()).isZero();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 먼저_물은_남은_금액이_늦게_와도_나중에_확인한_금액을_바꾸지_않는다(boolean amountRecorded) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    if (amountRecorded) {
      recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    }
    doReturn(LateAnswer.PARTLY_CANCELLED.result).when(gateway).inquire(any(), anyLong());
    AtomicInteger lookups = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (lookups.incrementAndGet() > 1) {
                return new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 20_000L);
              }
              inAnotherWorker(chargeService::reconcileHeldOrders);
              return new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L);
            })
        .when(gateway)
        .lookup(any());

    chargeService.reconcile(invoiceId);

    assertThat(lookups).hasValue(2);
    assertThat(openApprovalAmounts())
        .isEqualTo(amountRecorded ? List.of(39_900L, 19_900L) : List.of(19_900L));
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(PartlyCancelledSeenBy.class)
  void 금액을_확인하지_못한_취소_응답은_일부_취소를_보고_기록하려는_다른_조회를_지우지_않는다(PartlyCancelledSeenBy cancelledSeenBy)
      throws Exception {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    boolean closed = cancelledSeenBy == PartlyCancelledSeenBy.RECHECK_OF_CLOSED_ORDER;
    if (closed) {
      jobService.runReconciliation();
      assertClosedByInquiry(due, invoiceId);
    }
    doThrow(new IllegalStateException("조회 실패")).when(gateway).lookup(any());
    AtomicReference<Future<?>> other = new AtomicReference<>();
    AtomicInteger inquiries = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (inquiries.incrementAndGet() > 1) {
                return new PaymentResult(PaymentStatus.FAILED, null, "CANCELED");
              }
              other.set(
                  executor.submit(
                      () -> {
                        switch (cancelledSeenBy) {
                          case RECHECK_OF_CLOSED_ORDER ->
                              assertThat(errorOf(() -> chargeService.charge(invoiceId)))
                                  .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
                          case INQUIRY_OF_HELD_ORDER -> chargeService.reconcileHeldOrders();
                          case OPERATOR_RELEASE -> assertReleaseRefused("INQUIRY_UNFINISHED");
                        }
                        assertThat(unfinishedInquiries()).isEqualTo(1);
                        assertThat(invoiceStatus(invoiceId))
                            .isEqualTo(closed ? "FAILED" : "VERIFYING");
                      }));
              awaitDoneOrBlocked(other.get());
              return LateAnswer.PARTLY_CANCELLED.result;
            })
        .when(gateway)
        .inquire(any(), anyLong());

    if (closed) {
      chargeService.reconcileHeldOrders();
    } else {
      chargeService.reconcile(invoiceId);
    }
    other.get().get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(openApprovals()).isEqualTo(1);
    assertThat(unfinishedInquiries()).isZero();
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 닫은_주문이_취소됐어도_승인액이_남아_있으면_새_결제를_보내지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    gateway.recordCanceledApproval(orderOf(invoiceId), 39_900);
    doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L))
        .when(gateway)
        .lookup(any());

    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);

    assertThat(gateway.charges()).isEmpty();
    assertThat(openApprovalAmounts()).containsExactly(29_900L);
    doCallRealMethod().when(gateway).lookup(any());
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  private void ageInquiries(Duration age) {
    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = ? WHERE job_name = 'billing-charge-inquiry'",
        Timestamp.from(Instant.now().minus(age)));
  }

  @Test
  void 전액_취소를_확인하고_새로_결제한_뒤_늦게_온_일부_취소_응답은_보류를_만들지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    String closed = orderOf(invoiceId);
    duringNextInquiry(
        () ->
            inAnotherWorker(
                () -> {
                  gateway.recordCanceledApproval(closed, 39_900);
                  chargeService.charge(invoiceId);
                }),
        LateAnswer.PARTLY_CANCELLED.result);

    chargeService.reconcileHeldOrders();

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(openApprovals()).isZero();
    assertThat(ordersOnHold()).isEmpty();
    assertThat(unfinishedInquiries()).isZero();
  }

  @ParameterizedTest
  @CsvSource({"false,APPROVED", "false,PARTLY_CANCELLED", "true,APPROVED", "true,PARTLY_CANCELLED"})
  void 기록이_지워진_조회가_남은_승인을_알려_주면_다시_물은_결과를_몰라도_버리지_않고_보류한다(boolean held, LateAnswer late) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    if (!held) {
      jobService.runReconciliation();
      assertClosedByInquiry(due, invoiceId);
    }
    AtomicInteger inquiries = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (inquiries.incrementAndGet() > 1) {
                return new PaymentResult(PaymentStatus.VERIFYING, null, null);
              }
              forgetInquiries();
              return late.result;
            })
        .when(gateway)
        .inquire(any(), anyLong());
    doReturn(new TransactionSnapshot(PaymentStatus.VERIFYING, null, null))
        .when(gateway)
        .lookup(any());

    chargeService.reconcileHeldOrders();

    assertThat(openApprovalAmounts())
        .containsExactly(late == LateAnswer.APPROVED ? Long.valueOf(39_900) : null);
    assertThat(unfinishedInquiries()).isZero();
    assertThat(errorOf(() -> chargeService.charge(invoiceId))).isNotNull();
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 일일_대사가_조회하다_멈추면_조회_한_번이_끝날_시간이_지난_뒤에는_새_결제를_보낸다() {
    Due due = renewalDue();
    gateway.respondWith(PaymentStatus.FAILED);
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    doThrow(new AssertionError("프로세스 중단")).doCallRealMethod().when(gateway).lookup(any());
    LocalDate today = TimeRules.displayDate(Instant.now());
    assertThatThrownBy(() -> dailyReconciliation.run(today)).isInstanceOf(AssertionError.class);
    assertThat(unfinishedInquiries()).isEqualTo(1);

    ageInquiries(Duration.ofMinutes(9));
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertThat(gateway.charges()).hasSize(1);

    ageInquiries(Duration.ofMinutes(11));
    chargeService.charge(invoiceId);

    assertThat(
            count(
                "SELECT count(*) FROM system_job_run WHERE job_name = 'billing-reconciliation'"
                    + " AND status = 'RUNNING'"))
        .isEqualTo(1);
    assertThat(gateway.charges()).hasSize(2);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  @Test
  void 대사가_멈춘_지_십_분이_지나면_예정된_재시도가_미납_종료보다_먼저_결제한다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    doThrow(new AssertionError("프로세스 중단")).doCallRealMethod().when(gateway).lookup(any());
    LocalDate today = TimeRules.displayDate(Instant.now());
    assertThatThrownBy(() -> dailyReconciliation.run(today)).isInstanceOf(AssertionError.class);
    assertThat(unfinishedInquiries()).isEqualTo(1);
    ageInquiries(Duration.ofMinutes(11));
    makeRetryDue();

    jobService.runRetries(Instant.now());
    jobService.runDelinquency(daysFromNow(31));

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
    assertThat(unfinishedInquiries()).isZero();
  }

  private void forgetInquiries() {
    jdbcTemplate.update("DELETE FROM system_job_run WHERE job_name = 'billing-charge-inquiry'");
  }

  private void setReconciliationClock(Clock clock) {
    ReflectionTestUtils.setField(dailyReconciliation, "clock", clock);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 오래_도는_일일_대사가_찾은_승인은_기록할_때까지_다른_조회가_지우지_않고_새_결제를_막는다(boolean held) {
    if (held) {
      chargeService.chargeScheduledRenewal(invoice(renewalDue(), "UNBILLED"));
    }
    int sent = gateway.charges().size();
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    if (!held) {
      jobService.runReconciliation();
      assertClosedByInquiry(due, invoiceId);
    }
    gateway.recordApproval(order, "late-payment-key", 39_900);
    gateway.recordListedTransaction(order, "DONE", 39_900, Instant.now());
    doReturn(LateAnswer.NOT_FOUND.result).when(gateway).inquire(any(), anyLong());
    AtomicInteger lookups = new AtomicInteger();
    AtomicReference<Long> expired = new AtomicReference<>();
    AtomicReference<ErrorCode> refused = new AtomicReference<>();
    doAnswer(
            invocation -> {
              if (lookups.incrementAndGet() == 1) {
                ageInquiries(Duration.ofMinutes(11));
                setReconciliationClock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(2)));
              } else if (expired.get() == null) {
                expired.set(
                    count(
                        "SELECT count(*) FROM system_job_run WHERE job_name ="
                            + " 'billing-charge-inquiry'"
                            + " AND started_at < now() - interval '10 minutes'"));
                inAnotherWorker(
                    () -> {
                      chargeService.reconcileHeldOrders();
                      refused.set(errorOf(() -> chargeService.charge(invoiceId)));
                    });
              }
              return invocation.callRealMethod();
            })
        .when(gateway)
        .lookup(any());

    try {
      assertThat(dailyReconciliation.run(TimeRules.displayDate(Instant.now()))).isTrue();
    } finally {
      setReconciliationClock(Clock.systemUTC());
    }

    assertThat(expired).hasValue(0L);
    assertThat(refused)
        .hasValue(held ? ErrorCode.PAYMENT_VERIFYING : ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertThat(gateway.charges()).hasSize(sent);
    assertThat(invoiceStatus(invoiceId)).isEqualTo(held ? "VERIFYING" : "FAILED");
    assertThat(openApprovalAmounts()).containsExactly(39_900L);
    assertThat(unfinishedInquiries()).isZero();
  }

  @Test
  void 일일_대사는_찾은_승인들의_조회_시각을_일_분에_한_번만_한꺼번에_새로_적는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    gateway.recordApproval(order, "late-payment-key", 39_900);
    gateway.recordListedTransaction(order, "DONE", 39_900, Instant.now());
    AtomicInteger lookups = new AtomicInteger();
    List<Long> aged = new CopyOnWriteArrayList<>();
    doAnswer(
            invocation -> {
              if (lookups.incrementAndGet() > 1) {
                aged.add(
                    count(
                        "SELECT count(*) FROM system_job_run WHERE job_name ="
                            + " 'billing-charge-inquiry'"
                            + " AND started_at < now() - interval '4 minutes'"));
              }
              ageInquiries(Duration.ofMinutes(5));
              if (lookups.get() == 2) {
                setReconciliationClock(Clock.offset(Clock.systemUTC(), Duration.ofMinutes(2)));
              }
              return invocation.callRealMethod();
            })
        .when(gateway)
        .lookup(any());

    try {
      assertThat(dailyReconciliation.run(TimeRules.displayDate(Instant.now()))).isTrue();
    } finally {
      setReconciliationClock(Clock.systemUTC());
    }

    assertThat(aged).containsExactly(1L, 0L);
    assertThat(openApprovalAmounts()).containsExactly(39_900L);
    assertThat(unfinishedInquiries()).isZero();
  }

  @Test
  void 대사하는_사이_조회_기록이_지워지고_다시_물은_결과를_몰라도_처음_찾은_승인을_보류로_남긴다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    gateway.recordApproval(order, "late-payment-key", 39_900);
    Instant closedAt = closedAt();
    gateway.recordListedTransaction(order, "DONE", 39_900, closedAt);
    AtomicInteger lookups = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (lookups.incrementAndGet() == 1) {
                return invocation.callRealMethod();
              }
              if (lookups.get() <= LOOKUPS_BEFORE_ASKING_AGAIN) {
                forgetInquiries();
              }
              return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
            })
        .when(gateway)
        .lookup(any());

    assertThat(dailyReconciliation.run(TimeRules.displayDate(closedAt))).isTrue();

    assertThat(lookups).hasValue(LOOKUPS_BEFORE_ASKING_AGAIN + 1);
    assertThat(openApprovalAmounts()).containsExactly(39_900L);
    assertThat(errorOf(() -> chargeService.charge(invoiceId))).isNotNull();
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"true,COMPLETED", "false,VERIFYING"})
  void 취소_누계를_몰라도_본인_참조와_금액이_맞는_취소는_환불을_완료하고_아니면_확인_중으로_둔다(boolean ownReference, String expected) {
    Due due = renewalDue();
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    String key = UUID.randomUUID().toString();
    jdbcTemplate.update(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount, pg_idempotency_key, pg_requested_at)"
            + " VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', 1, 'VERIFYING', 10000, ?, ?)",
        due.officeId(),
        invoiceId,
        key,
        Timestamp.from(Instant.now().minus(Duration.ofHours(2))));
    long refundId = count("SELECT id FROM refund_request");
    String reason =
        RefundProcessingService.cancelReason(ownReference ? refundId : refundId + 1, key);
    doReturn(
            new TransactionSnapshot(
                PaymentStatus.SUCCEEDED,
                39_900L,
                null,
                List.of(new PaymentGateway.CancelRecord(10_000L, "cancel-1", reason))))
        .when(gateway)
        .lookup(any());

    refunds.confirmVerifying(refundId);

    assertThat(text("SELECT status FROM refund_request")).isEqualTo(expected);
    assertThat(invoiceStatus(invoiceId)).isEqualTo(ownReference ? "PARTIALLY_REFUNDED" : "PAID");
    assertThat(gateway.cancels()).isEmpty();
  }

  @Test
  void 대사하는_사이_전액_취소로_닫힌_주문은_다시_물어_확인하고_앞선_금액을_기록하지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    gateway.recordApproval(order, "late-payment-key", 39_900);
    Instant closedAt = closedAt();
    gateway.recordListedTransaction(order, "PARTIAL_CANCELED", 39_900, closedAt);
    Thread reconciling = Thread.currentThread();
    AtomicInteger lookups = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (Thread.currentThread() != reconciling
                  || lookups.incrementAndGet() > LOOKUPS_BEFORE_ASKING_AGAIN) {
                return invocation.callRealMethod();
              }
              if (lookups.get() == 2) {
                inAnotherWorker(
                    () -> {
                      gateway.recordCanceledApproval(order, 39_900);
                      chargeService.reconcileHeldOrders();
                    });
              }
              return new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L);
            })
        .when(gateway)
        .lookup(any());

    assertThat(dailyReconciliation.run(TimeRules.displayDate(closedAt))).isTrue();

    assertThat(lookups).hasValue(LOOKUPS_BEFORE_ASKING_AGAIN + 1);
    assertThat(openApprovals()).isZero();
    assertThat(unfinishedInquiries()).isZero();
    assertClosedByInquiry(due, invoiceId);
  }

  @Test
  void 대사가_기록하기_직전에_전액_취소되고_새로_결제된_주문은_빼고_실패로_끝내_다음_주기에_다시_본다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    Instant closedAt = closedAt();
    gateway.recordApproval(order, "late-payment-key", 39_900);
    gateway.recordListedTransaction(order, "PARTIAL_CANCELED", 39_900, closedAt);
    Runnable cancelInFull = partlyCancelledUntilCancelledInFull(order);
    LocalDate date = TimeRules.displayDate(closedAt);

    assertThat(
            runReconciliationAfterAsking(
                date,
                LOOKUPS_BEFORE_ASKING_AGAIN,
                () -> {
                  cancelInFull.run();
                  assertPaidByANewOrder(due, invoiceId);
                }))
        .isFalse();

    assertThat(openApprovals()).isZero();
    assertThat(dailyReconciliation.run(date)).isTrue();
    assertThat(openApprovals()).isZero();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  @Test
  void 한_주문의_조회_기록이_지워져도_다른_주문에서_찾은_승인은_남기고_다시_돈_대사가_두_번_만들지_않는다() {
    chargeService.chargeScheduledRenewal(invoice(renewalDue(), "UNBILLED"));
    long found = heldAfterCrash(renewalDue());
    jobService.runReconciliation();
    long cancelled = heldAfterCrash(renewalDue());
    jobService.runReconciliation();
    assertThat(invoiceStatus(found)).isEqualTo("FAILED");
    assertThat(invoiceStatus(cancelled)).isEqualTo("FAILED");
    int sent = gateway.charges().size();
    Instant closedAt = closedAt();
    resolveAllAt(closedAt);
    LocalDate date = TimeRules.displayDate(closedAt);
    String foundOrder = orderOf(found);
    String cancelledOrder = orderOf(cancelled);
    gateway.recordApproval(foundOrder, "late-payment-key", 39_900);
    gateway.recordApproval(cancelledOrder, "another-payment-key", 39_900);
    gateway.recordListedTransaction(cancelledOrder, "PARTIAL_CANCELED", 39_900, closedAt);
    Runnable cancelInFull = partlyCancelledUntilCancelledInFull(cancelledOrder);

    assertThat(
            runReconciliationAfterAsking(
                date,
                LOOKUPS_BEFORE_ASKING_AGAIN + 2,
                () -> {
                  cancelInFull.run();
                  chargeService.charge(cancelled);
                  resolveAllAt(closedAt);
                }))
        .isFalse();

    assertThat(reconciliationOf(date)).isEqualTo("FAILED INQUIRY_SUPERSEDED");
    assertThat(openApprovalAmounts()).containsExactly(39_900L);
    assertThat(heldOrders.openEntryIds(foundOrder)).hasSize(1);
    assertThat(unfinishedInquiries()).isZero();
    assertThat(reconciledAsPaid()).isZero();
    gateway.forgetOrder(foundOrder);
    assertThat(errorOf(() -> chargeService.charge(found))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    alerts.scan(Instant.now());
    List<Map<String, Object>> incidents = incidents();
    List<Map<String, Object>> mismatches = openMismatchIncidents();
    assertThat(mismatches).hasSize(1);
    gateway.recordApproval(foundOrder, "late-payment-key", 39_900);
    AtomicInteger lookups = new AtomicInteger();
    doAnswer(
            invocation ->
                foundOrder.equals(invocation.getArgument(0)) && lookups.incrementAndGet() == 1
                    ? new TransactionSnapshot(PaymentStatus.VERIFYING, null, null)
                    : invocation.callRealMethod())
        .when(gateway)
        .lookup(any());

    assertThat(dailyReconciliation.run(date)).isTrue();

    assertThat(lookups).hasValueGreaterThan(1);
    assertThat(reconciliationOf(date)).isEqualTo("SUCCESS");
    assertThat(openApprovalAmounts()).containsExactly(39_900L);
    assertThat(heldOrders.openEntryIds(foundOrder)).hasSize(1);
    assertThat(reconciledAsPaid()).isEqualTo(2);
    assertThat(incidents()).isEqualTo(incidents);
    alerts.scan(Instant.now());
    assertThat(openMismatchIncidents()).isEqualTo(mismatches);
    assertThat(unfinishedInquiries()).isZero();
    assertThat(errorOf(() -> chargeService.charge(found))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).hasSize(sent + 1);
  }

  @Test
  void 대사가_다시_물은_주문은_앞선_조회_기록이_지워져도_새_조회_기록만_보고_보류를_남긴다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    Instant closedAt = closedAt();
    gateway.recordApproval(order, "late-payment-key", 39_900);
    gateway.recordListedTransaction(order, "PARTIAL_CANCELED", 39_900, closedAt);
    AtomicInteger lookups = new AtomicInteger();
    doAnswer(
            invocation -> {
              int asked = lookups.incrementAndGet();
              if (asked == LOOKUPS_BEFORE_ASKING_AGAIN) {
                assertThat(forgetInquiries("min")).isEqualTo(1);
              }
              if (asked > LOOKUPS_BEFORE_ASKING_AGAIN) {
                assertThat(forgetInquiries("max")).isEqualTo(2);
                return new TransactionSnapshot(PaymentStatus.VERIFYING, null, null);
              }
              return new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L);
            })
        .when(gateway)
        .lookup(any());

    assertThat(dailyReconciliation.run(TimeRules.displayDate(closedAt))).isTrue();

    assertThat(lookups).hasValue(LOOKUPS_BEFORE_ASKING_AGAIN + 1);
    assertThat(openApprovalAmounts()).containsExactly(29_900L);
    assertThat(unfinishedInquiries()).isZero();
  }

  private int forgetInquiries(String edge) {
    return jdbcTemplate.update(
        "DELETE FROM system_job_run WHERE job_name = 'billing-charge-inquiry' AND id "
            + ("min".equals(edge) ? "=" : "<")
            + " (SELECT "
            + edge
            + "(id) FROM system_job_run WHERE job_name = 'billing-charge-inquiry')");
  }

  private Runnable partlyCancelledUntilCancelledInFull(String order) {
    AtomicBoolean cancelled = new AtomicBoolean();
    doAnswer(
            invocation ->
                cancelled.get() || !order.equals(invocation.getArgument(0))
                    ? invocation.callRealMethod()
                    : new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L))
        .when(gateway)
        .lookup(any());
    return () -> {
      cancelled.set(true);
      gateway.recordCanceledApproval(order, 39_900);
    };
  }

  private boolean runReconciliationAfterAsking(LocalDate date, int inquiries, Runnable meanwhile) {
    AdvisoryLock locks =
        (AdvisoryLock) ReflectionTestUtils.getField(dailyReconciliation, "advisoryLock");
    AdvisoryLock watched = spy(locks);
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (unfinishedInquiries() == inquiries && once.compareAndSet(false, true)) {
                inAnotherWorker(meanwhile);
              }
              return invocation.callRealMethod();
            })
        .when(watched)
        .lockForTransaction(any());
    ReflectionTestUtils.setField(dailyReconciliation, "advisoryLock", watched);
    try {
      boolean completed = dailyReconciliation.run(date);
      assertThat(once).isTrue();
      return completed;
    } finally {
      ReflectionTestUtils.setField(dailyReconciliation, "advisoryLock", locks);
    }
  }

  private String reconciliationOf(LocalDate date) {
    return text(
        "SELECT concat_ws(' ', status, error_code) FROM system_job_run WHERE idempotency_key ="
            + " 'billing-reconciliation:"
            + date
            + "'");
  }

  private long reconciledAsPaid() {
    return count(
        "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'MATCHED'"
            + " AND internal_amount IS NOT NULL");
  }

  private List<Map<String, Object>> incidents() {
    return jdbcTemplate.queryForList("SELECT id, status, summary FROM incident_log ORDER BY id");
  }

  private List<Map<String, Object>> openMismatchIncidents() {
    return jdbcTemplate.queryForList(
        "SELECT id, title, summary FROM incident_log WHERE title LIKE '%PG_ONLY_TRANSACTION%'"
            + " AND status IN ('DETECTED','CONFIRMED','RESPONDING') ORDER BY id");
  }

  private void resolveAllAt(Instant instant) {
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET resolved_at = ?", Timestamp.from(instant));
  }

  private Instant closedAt() {
    return jdbcTemplate
        .queryForObject("SELECT max(resolved_at) FROM billing_charge_attempt", Timestamp.class)
        .toInstant();
  }

  @Test
  void 취소_응답에_남은_금액이_없으면_이미_기록한_보류_금액을_유지한다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    recordEntry(due, invoiceId, "PG_ONLY", 29_900L);
    gateway.recordCanceledApproval(orderOf(invoiceId), 39_900);
    doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, null))
        .when(gateway)
        .lookup(any());

    jobService.runReconciliation();

    assertThat(openApprovalAmounts()).containsExactly(29_900L);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  private void duringNextLookup(Runnable meanwhile, TransactionSnapshot answer) {
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                inAnotherWorker(meanwhile);
                return answer;
              }
              return invocation.callRealMethod();
            })
        .when(gateway)
        .lookup(any());
  }

  @Test
  void 조회로_확인하지_못한_목록_금액은_이미_있는_승인_기록의_금액을_바꾸지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    gateway.recordCanceledApproval(order, 39_900);
    Instant tomorrow = Instant.now().plus(Duration.ofDays(1));
    gateway.recordListedTransaction(order, "CANCELED", 39_900, tomorrow);
    doThrow(new IllegalStateException("조회 실패")).when(gateway).lookup(any());

    assertThat(dailyReconciliation.run(TimeRules.displayDate(tomorrow))).isTrue();

    assertThat(openApprovalAmounts()).containsExactly(39_900L);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
  }

  @ParameterizedTest
  @CsvSource({"true,true", "false,true", "false,false"})
  void 일일_대사가_전액_취소된_주문에_승인_기록을_남겨도_다음_조회에서_보류가_풀린다(boolean closed, boolean lookupFails) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    gateway.recordCanceledApproval(order, 39_900);
    if (closed) {
      jobService.runReconciliation();
      assertClosedByInquiry(due, invoiceId);
    }
    Instant tomorrow = Instant.now().plus(Duration.ofDays(1));
    gateway.recordListedTransaction(order, "CANCELED", 39_900, tomorrow);
    if (lookupFails) {
      doThrow(new IllegalStateException("조회 실패")).doCallRealMethod().when(gateway).lookup(any());
    }

    assertThat(dailyReconciliation.run(TimeRules.displayDate(tomorrow))).isTrue();

    assertThat(openApprovals()).isEqualTo(closed ? 0 : 1);
    if (!closed) {
      assertThat(errorOf(() -> chargeService.charge(invoiceId)))
          .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    }
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertThat(openApprovals()).isZero();
    assertPaidByANewOrder(due, invoiceId);
  }

  @Test
  void 취소된_주문에_승인액이_남아_있으면_승인_기록을_남기고_보류하다가_전액_취소되면_푼다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    gateway.recordCanceledApproval(orderOf(invoiceId), 39_900);
    doReturn(new TransactionSnapshot(PaymentStatus.SUCCEEDED, 39_900L, 10_000L))
        .when(gateway)
        .lookup(any());

    jobService.runReconciliation();
    jobService.runReconciliation();

    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(openApprovals()).isEqualTo(1);
    assertThat(count("SELECT pg_amount FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"))
        .isEqualTo(29_900);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();

    doCallRealMethod().when(gateway).lookup(any());
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  @Test
  void 승인_기록이_없고_취소된_주문의_금액을_조회하지_못하면_지금처럼_닫는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    gateway.recordCanceledApproval(orderOf(invoiceId), 39_900);
    doThrow(new IllegalStateException("조회 실패")).when(gateway).lookup(any());

    jobService.runReconciliation();

    assertClosedByInquiry(due, invoiceId);
  }

  private enum Reconciled {
    SAME_DAY,
    AFTER_IT_WAS_CLOSED,
    LISTED
  }

  @ParameterizedTest
  @CsvSource({
    "SAME_DAY,39900",
    "SAME_DAY,30000",
    "AFTER_IT_WAS_CLOSED,39900",
    "AFTER_IT_WAS_CLOSED,30000",
    "LISTED,39900",
    "LISTED,30000"
  })
  void 일일_대사는_닫은_주문의_승인액과_취소액이_청구액과_같을_때만_승인_기록을_남기지_않는다(Reconciled reconciled, long amount) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    gateway.recordCanceledApproval(order, amount);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    Instant day =
        reconciled == Reconciled.SAME_DAY ? Instant.now() : Instant.now().plus(Duration.ofDays(1));
    if (reconciled == Reconciled.LISTED) {
      gateway.recordListedTransaction(order, "CANCELED", amount, day);
    }

    assertThat(dailyReconciliation.run(TimeRules.displayDate(day))).isTrue();

    if (amount == 39_900) {
      assertThat(openApprovals()).isZero();
      assertPaidByANewOrder(due, invoiceId);
      return;
    }
    assertThat(openApprovals()).isEqualTo(1);
    jobService.runReconciliation();
    assertThat(openApprovals()).isEqualTo(1);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  private enum Payment {
    FIRST_BY_HAND,
    FIRST_AUTOMATIC,
    RENEWAL,
    PAST_DUE_RETRY,
    PAST_DUE_BY_HAND,
    AFTER_THE_END
  }

  private Due dueFor(Payment payment) {
    return switch (payment) {
      case FIRST_BY_HAND ->
          due(seed -> seed.status("PRE_PAYMENT").prePaymentSince(daysFromNow(-2)));
      case FIRST_AUTOMATIC -> {
        long event =
            fixtures.trialEvent(
                "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
        yield due(seed -> seed.status("TRIAL").trial(event, daysFromNow(-61), daysFromNow(-1)));
      }
      case RENEWAL -> renewalDue();
      case PAST_DUE_RETRY, PAST_DUE_BY_HAND -> {
        Due due = pastDue(1);
        invoice(due, "FAILED");
        makeRetryDue();
        yield due;
      }
      case AFTER_THE_END ->
          due(
              seed ->
                  seed.status("ENDED")
                      .period(daysFromNow(-60), daysFromNow(-30))
                      .endedAt(daysFromNow(-1)));
    };
  }

  private void start(Payment payment, Due due) {
    switch (payment) {
      case FIRST_BY_HAND -> directPayments.firstPayment(due.owner().principal(), null);
      case FIRST_AUTOMATIC -> jobService.runFirstCharges(Instant.now());
      case RENEWAL -> jobService.runRenewals(Instant.now());
      case PAST_DUE_RETRY -> jobService.runRetries(Instant.now());
      default -> directPayments.retryPayment(due.owner().principal());
    }
  }

  @ParameterizedTest
  @EnumSource(Payment.class)
  void 모든_결제는_최종_확인에서_같은_조건을_다시_보고도_한_번에_결제된다(Payment payment) {
    Due due = dueFor(payment);

    start(payment, due);

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(onlyInvoice())).isEqualTo("PAID");
    assertThat(text("SELECT result FROM billing_charge_attempt")).isEqualTo("SUCCESS");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
    assertThat(unresolvedEntries()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = Payment.class,
      names = {"FIRST_AUTOMATIC", "RENEWAL", "PAST_DUE_RETRY"})
  void 시도를_저장한_뒤_분류된_자동_청구는_보내지_않고_재시도_횟수와_안내와_이용_상태를_그대로_둔다(Payment payment) {
    Due due = dueFor(payment);
    String status = subscriptionStatus(due);
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                afterCommitOfCurrentTransaction(() -> recordClassification(due, "CLASSIFY"));
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();

    start(payment, due);

    long invoiceId = onlyInvoice();
    assertThat(classified(due)).isTrue();
    assertThat(gateway.charges()).isEmpty();
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .isEqualTo("FAILED " + FailureCategories.NOT_SENT);
    assertThat(invoiceStatus(invoiceId))
        .isEqualTo(payment == Payment.PAST_DUE_RETRY ? "FAILED" : "UNBILLED");
    assertThat(subscriptionStatus(due)).isEqualTo(status);
    assertThat(paymentNotices(due)).isZero();

    recordClassification(due, "RELEASE");
    start(payment, due);
    start(payment, due);
    assertThat(gateway.charges()).hasSize(1);
    assertThat(onlyInvoice()).isEqualTo(invoiceId);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  private void recordClassification(Due due, String action) {
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, ?, ?, 'QA')",
        due.officeId(),
        action,
        operatorId);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 승인_기록이_있거나_조회_결과를_모르면_한_시간이_지나도_닫지_않는다(boolean approved) {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    if (approved) {
      recordEntry(due, invoiceId, "PG_ONLY", 39_900L);
    } else {
      gateway.resolve(orderOf(invoiceId), PaymentStatus.VERIFYING);
    }

    jobService.runReconciliation();

    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(unresolvedEntries()).isNotEmpty();
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 회수_작업이_보내지_않은_시도를_닫은_뒤_깨어난_요청은_보내지_않는다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicInteger reads = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (reads.incrementAndGet() == 3) {
                inAnotherWorker(
                    () -> {
                      loseSendLock(invoiceId);
                      ageAttempts(Duration.ofMinutes(20));
                      jobService.recoverInterruptedCharges(Instant.now());
                    });
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    assertThat(errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    assertClosedUnsentAndChargedOnceLater(invoiceId);
  }

  @Test
  void 재시도가_동의나_카드_때문에_거절되면_자동으로_다시_보내지_않고_대표가_누를_때_한_번만_결제한다() {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDue();
    doThrow(new BusinessException(ErrorCode.PAYMENT_METHOD_REQUIRED))
        .doCallRealMethod()
        .when(chargeService)
        .chargeScheduledRetry(anyLong(), any());

    jobService.runRetries(Instant.now());
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).isEmpty();
    assertThat(retryJob()).isEqualTo("SUCCESS");

    directPayments.retryPayment(due.owner().principal());
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 보내지_않고_닫은_재시도는_같은_예정일로_이어_가되_그사이_동의가_없었으면_대표가_누를_때만_결제한다(boolean consentMissing) {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDue();
    String scheduled = text("SELECT next_retry_at::text FROM billing_invoice");
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                afterCommitOfCurrentTransaction(() -> loseSendLock(invoiceId));
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();

    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(text("SELECT next_retry_at::text FROM billing_invoice")).isEqualTo(scheduled);
    assertThat(text("SELECT result || ' ' || failure_reason FROM billing_charge_attempt"))
        .isEqualTo("FAILED " + FailureCategories.NOT_SENT);
    assertThat(retryJob()).isEqualTo("FAILED PAYMENT_SYSTEM_UNAVAILABLE");

    if (consentMissing) {
      jdbcTemplate.update(
          "UPDATE subscription_purchase_consent SET agreed = false WHERE id = ?", newConsent(due));
      jobService.runRetries(Instant.now());
      newConsent(due);
      jobService.runRetries(Instant.now());
      assertThat(gateway.charges()).isEmpty();
      directPayments.retryPayment(due.owner().principal());
    }
    jobService.runRetries(Instant.now());
    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
    assertThat(retryJob()).isEqualTo("SUCCESS");
  }

  private long newConsent(Due due) {
    return fixtures.consent(
        due.subscriptionId(),
        due.owner().user().getId(),
        due.officeId(),
        39_900,
        3_627,
        39_900,
        Instant.now());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 결제_단추와_재시도_배치_가운데_하나가_보내는_동안_다른_쪽은_보내지_않는다(boolean buttonFirst) throws Exception {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDue();
    Runnable button = () -> directPayments.retryPayment(due.owner().principal());
    Runnable batch = () -> jobService.runRetries(Instant.now());

    ErrorCode refused = duringCharge(buttonFirst ? button : batch, buttonFirst ? batch : button);

    assertThat(refused).isEqualTo(buttonFirst ? null : ErrorCode.PAYMENT_VERIFYING);
    assertPaidOnce(due, invoiceId);
  }

  @Test
  void 재시도_배치가_청구서를_고른_뒤_대표가_먼저_결제하면_배치는_보내지_않는다() {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDue();
    doAnswer(
            invocation -> {
              directPayments.retryPayment(due.owner().principal());
              return invocation.callRealMethod();
            })
        .when(chargeService)
        .chargeScheduledRetry(anyLong(), any());

    jobService.runRetries(Instant.now());

    assertPaidOnce(due, invoiceId);
  }

  @Test
  void 결제_단추와_재시도_배치를_동시에_실행해도_한_번만_결제한다() throws Exception {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDue();
    gateway.delayCharges(200);
    CountDownLatch start = new CountDownLatch(1);
    Future<?> button =
        executor.submit(
            () -> {
              awaitLatch(start);
              errorOf(() -> directPayments.retryPayment(due.owner().principal()));
            });
    Future<?> batch =
        executor.submit(
            () -> {
              awaitLatch(start);
              jobService.runRetries(Instant.now());
            });

    start.countDown();
    button.get(WAIT_SECONDS, TimeUnit.SECONDS);
    batch.get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertPaidOnce(due, invoiceId);
  }

  private void assertPaidOnce(Due due, long invoiceId) {
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  private String retryJob() {
    return text(
        "SELECT concat_ws(' ', status, error_code) FROM system_job_run"
            + " WHERE job_name = 'billing-retry'");
  }

  private void loseLockAndHoldTheOrder(long invoiceId) {
    loseSendLock(invoiceId);
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(unresolvedEntries()).hasSize(1);
  }

  private List<Long> unresolvedEntries() {
    return jdbcTemplate.queryForList(
        "SELECT id FROM billing_reconciliation_entry WHERE status IN ('PG_ONLY', 'VERIFYING')"
            + " AND resolved_at IS NULL",
        Long.class);
  }

  private void releaseOrder() {
    List<Long> open = unresolvedEntries();
    assertThat(open).hasSize(1);
    opsBilling.resolve(
        billingOperatorId,
        open.getFirst(),
        new ReconciliationResolveRequest("승인 여부를 알 수 없었음", "결제대행사 거래 조회 확인", null));
  }

  private void closeOrder(boolean released) {
    if (released) {
      releaseOrder();
    } else {
      jobService.runReconciliation();
    }
    assertThat(unresolvedEntries()).isEmpty();
  }

  private void makeRetryDue() {
    jdbcTemplate.update("UPDATE billing_invoice SET next_retry_at = now() - interval '1 minute'");
  }

  private void makeRetryDueNow() {
    jdbcTemplate.update("UPDATE billing_invoice SET next_retry_at = now()");
  }

  private long sentOrders() {
    return gateway.charges().stream().map(ChargeCommand::orderId).distinct().count();
  }

  private long sentIdempotencyKeys() {
    return gateway.charges().stream().map(ChargeCommand::idempotencyKey).distinct().count();
  }

  @Test
  void 마지막_확인_뒤_멈추고_잠금까지_잃은_요청이_있으면_다시_보내지_않고_그_주문으로만_확정한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    beforeFirstChargeIsSent(
        () -> {
          loseLockAndHoldTheOrder(invoiceId);
          makeRetryDue();
          jobService.runRetries(Instant.now());
          assertThat(errorOf(() -> chargeService.charge(invoiceId)))
              .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
        });

    chargeService.chargeScheduledRenewal(invoiceId);

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(unresolvedEntries()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'SUCCESS'"))
        .isEqualTo(1);
  }

  @Test
  void 확인_중으로_바뀐_뒤_늦게_온_거절은_주문_조회로_확인된_뒤에만_보류를_푼다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    gateway.respondWith(PaymentStatus.FAILED);
    gateway.failWithCode("REJECT_CARD_COMPANY");
    beforeFirstChargeIsSent(() -> loseLockAndHoldTheOrder(invoiceId));

    chargeService.chargeScheduledRenewal(invoiceId);
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    makeRetryDue();
    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);

    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  @Test
  void 해소한_뒤_늦게_도착한_승인은_버리지_않고_미해소로_남겨_새_주문을_막는다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    beforeFirstChargeIsSent(
        () -> {
          loseLockAndHoldTheOrder(invoiceId);
          ageAttempts(Duration.ofHours(2));
          releaseOrder();
        });

    chargeService.chargeScheduledRenewal(invoiceId);
    makeRetryDue();
    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
    assertThat(errorOf(() -> classify(due))).isEqualTo(ErrorCode.PAYMENT_VERIFYING);
  }

  @Test
  void 승인을_조회한_작업이_기록하기_전에는_다른_운영자가_해소할_수_없다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    AtomicReference<PaymentSendLock.Held> nextSender = new AtomicReference<>();
    duringNextInquiry(
        () -> {
          inAnotherWorker(() -> assertReleaseRefused("INQUIRY_UNFINISHED"));
          nextSender.set(paymentSendLock.hold(PaymentSendLock.billingInvoice(invoiceId)));
        },
        new PaymentResult(PaymentStatus.SUCCEEDED, "late-payment-key", null));

    chargeService.reconcile(invoiceId);
    nextSender.get().close();

    assertThat(openApprovals()).isEqualTo(1);
    assertThat(unfinishedInquiries()).isZero();
    makeRetryDue();
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 두_운영자가_함께_해소할_때_한쪽이_승인을_봤으면_둘_다_해소하지_못한다() {
    Due due = renewalDue();
    heldAfterCrash(due);
    duringNextInquiry(
        () -> inAnotherWorker(() -> assertReleaseRefused("INQUIRY_UNFINISHED")),
        new PaymentResult(PaymentStatus.SUCCEEDED, "late-payment-key", null));

    assertReleaseRefused("APPROVAL_FOUND");

    assertThat(openApprovals()).isEqualTo(1);
    assertThat(unfinishedInquiries()).isZero();
  }

  @Test
  void 조회하다_꺼진_기록이_남으면_십_분_안의_없음_응답으로는_닫지_않고_전액_취소가_확인되면_닫는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    stopDuringNextInquiry();
    assertThatThrownBy(this::releaseOrder).isInstanceOf(AssertionError.class);

    assertReleaseRefused("INQUIRY_UNFINISHED");
    chargeService.reconcileHeldOrders();
    assertReleaseRefused("INQUIRY_UNFINISHED");
    assertThat(unfinishedInquiries()).isEqualTo(1);

    gateway.recordCanceledApproval(order, 39_900);
    chargeService.reconcileHeldOrders();
    assertThat(unfinishedInquiries()).isZero();
    assertClosedByInquiry(due, invoiceId);
  }

  @Test
  void 해소한_주문을_조회하다_꺼진_기록이_남으면_새_결제를_보내지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    releaseOrder();
    stopDuringNextInquiry();
    assertThatThrownBy(() -> chargeService.charge(invoiceId)).isInstanceOf(AssertionError.class);

    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertThat(gateway.charges()).isEmpty();

    gateway.recordCanceledApproval(order, 39_900);
    chargeService.charge(invoiceId);
    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
  }

  @Test
  void 오래_쌓인_미완료_조회는_가장_처음_것만_남기고_주문이_없다고_확인되면_함께_정리한다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    for (int stopped = 0; stopped < 3; stopped++) {
      stopDuringNextInquiry();
      assertThatThrownBy(() -> chargeService.reconcile(invoiceId))
          .isInstanceOf(AssertionError.class);
    }
    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = now() - interval '2 hours'"
            + " WHERE job_name = 'billing-charge-inquiry'");

    String order = orderOf(invoiceId);
    gateway.resolve(order, PaymentStatus.VERIFYING);
    chargeService.reconcile(invoiceId);

    assertThat(unfinishedInquiries()).isEqualTo(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");

    gateway.forgetOrder(order);
    chargeService.reconcile(invoiceId);

    assertThat(unfinishedInquiries()).isZero();
    assertThat(text("SELECT resolution_evidence FROM billing_reconciliation_entry"))
        .contains("NOT_FOUND", "결과를 남기지 않은 조회의 시작 시각");
    assertClosedByInquiry(due, invoiceId);
    assertPaidByANewOrder(due, invoiceId);
  }

  @Test
  void 다른_조회가_진행_중이면_주문이_없다는_응답으로_닫지_않고_그_조회가_찾은_승인을_반영한다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    AtomicReference<String> whileInquiring = new AtomicReference<>();
    duringNextInquiry(
        () ->
            inAnotherWorker(
                () -> {
                  chargeService.reconcile(invoiceId);
                  whileInquiring.set(invoiceStatus(invoiceId));
                }),
        new PaymentResult(PaymentStatus.SUCCEEDED, "late-payment-key", null));

    chargeService.reconcile(invoiceId);

    assertThat(whileInquiring.get()).isEqualTo("VERIFYING");
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(unfinishedInquiries()).isZero();
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 승인_기록이_있으면_오래된_미완료_조회를_지우지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    stopDuringNextInquiry();
    assertThatThrownBy(() -> chargeService.reconcile(invoiceId)).isInstanceOf(AssertionError.class);
    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = now() - interval '2 hours'"
            + " WHERE job_name = 'billing-charge-inquiry'");
    recordEntry(due, invoiceId, "PG_ONLY", 39_900L);

    chargeService.reconcile(invoiceId);

    assertThat(unfinishedInquiries()).isEqualTo(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
  }

  @Test
  void 조회로_닫은_주문을_다시_조회하다_꺼져도_십_분_뒤에는_새_결제를_보낼_수_있다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    jobService.runReconciliation();
    assertClosedByInquiry(due, invoiceId);
    stopDuringNextInquiry();
    assertThatThrownBy(() -> chargeService.charge(invoiceId)).isInstanceOf(AssertionError.class);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);

    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = now() - interval '11 minutes'"
            + " WHERE job_name = 'billing-charge-inquiry'");
    assertPaidByANewOrder(due, invoiceId);
  }

  @Test
  void 대사가_전액_취소를_읽은_뒤_해소된_주문은_옛_결과로_다시_보류하지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'FAILED', failure_category = 'OTHER',"
            + " failure_reason = 'NOT_FOUND', resolved_at = now()");
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED'");
    gateway.recordCanceledApproval(order, 39_900);
    gateway.recordListedTransaction(order, "DONE", 39_900, Instant.now());
    AtomicInteger lookups = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (lookups.incrementAndGet() == 2) {
                inAnotherWorker(() -> assertReleaseRefused("INQUIRY_UNFINISHED"));
                jdbcTemplate.update(
                    "UPDATE billing_charge_attempt SET failure_reason = ?",
                    FailureCategories.RELEASED_BY_OPERATOR);
                jdbcTemplate.update(
                    "UPDATE billing_reconciliation_entry SET resolved_at = now(),"
                        + " difference_reason = 'x', resolution_evidence = 'y'");
              }
              return invocation.callRealMethod();
            })
        .when(gateway)
        .lookup(any());

    assertThat(dailyReconciliation.run(TimeRules.displayDate(Instant.now()))).isTrue();

    assertThat(lookups.get()).isGreaterThanOrEqualTo(2);
    assertThat(openApprovals()).isZero();
    assertThat(ordersOnHold()).isEmpty();
    assertThat(unfinishedInquiries()).isZero();
  }

  private void assertReleaseRefused(String reason) {
    assertThatThrownBy(this::releaseOrder)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused -> assertThat(refused.getDetails()).containsEntry("reason", reason));
  }

  private void stopDuringNextInquiry() {
    duringNextInquiry(
        () -> {
          throw new AssertionError("프로세스 중단");
        },
        null);
  }

  private List<Long> openApprovalAmounts() {
    return jdbcTemplate.queryForList(
        "SELECT pg_amount FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
            + " AND resolved_at IS NULL ORDER BY id",
        Long.class);
  }

  private long openApprovals() {
    return count(
        "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
            + " AND resolved_at IS NULL");
  }

  private long unfinishedInquiries() {
    return count("SELECT count(*) FROM system_job_run WHERE job_name = 'billing-charge-inquiry'");
  }

  @Test
  void 해소_조회_뒤에_발견된_승인은_함께_닫지_않고_해소를_거절한다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'FAILED', failure_category = 'OTHER',"
            + " failure_reason = 'NOT_FOUND', resolved_at = now()");
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED'");
    duringNextInquiry(
        () -> {
          gateway.recordApproval(order, "late-payment-key", 39_900);
          inAnotherWorker(() -> dailyReconciliation.run(TimeRules.displayDate(Instant.now())));
        },
        new PaymentResult(PaymentStatus.FAILED, null, "NOT_FOUND"));

    assertThatThrownBy(this::releaseOrder)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused -> assertThat(refused.getDetails()).containsEntry("reason", "ENTRIES_CHANGED"));

    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'PG_ONLY'"
                    + " AND resolved_at IS NULL"))
        .isEqualTo(1);
    makeRetryDue();
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).isEmpty();
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
  }

  private void duringNextInquiry(Runnable meanwhile, PaymentResult answer) {
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                meanwhile.run();
                return answer;
              }
              return invocation.callRealMethod();
            })
        .when(gateway)
        .inquire(any(), anyLong());
  }

  @Test
  void 새_시도를_저장한_뒤_발견된_이전_주문의_승인이_있으면_전송_직전에_멈춘다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String released = orderOf(invoiceId);
    releaseOrder();
    makeRetryDue();
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                afterCommitOfCurrentTransaction(
                    () -> {
                      gateway.recordApproval(released, "late-payment-key", 39_900);
                      jobService.runReconciliation();
                    });
              }
              return invocation.callRealMethod();
            })
        .when(tokenGenerator)
        .uuid();

    assertThat(errorOf(() -> chargeService.chargeScheduledRenewal(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    assertThat(once.get()).isTrue();
    assertThat(gateway.charges()).isEmpty();
    assertThat(text("SELECT failure_reason FROM billing_charge_attempt ORDER BY id DESC LIMIT 1"))
        .isEqualTo(FailureCategories.NOT_SENT);
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
  }

  @Test
  void 조회가_시간_초과되면_해소도_새_전송도_하지_않는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    doThrow(new IllegalStateException("조회 시간 초과")).when(gateway).inquire(any(), anyLong());
    assertThatThrownBy(this::releaseOrder)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused ->
                assertThat(refused.getDetails()).containsEntry("reason", "LOOKUP_UNDETERMINED"));

    doCallRealMethod().when(gateway).inquire(any(), anyLong());
    releaseOrder();
    doThrow(new IllegalStateException("조회 시간 초과")).when(gateway).inquire(any(), anyLong());

    assertThat(errorOf(() -> chargeService.charge(invoiceId)))
        .isEqualTo(ErrorCode.PAYMENT_SYSTEM_UNAVAILABLE);
    assertThat(gateway.charges()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 해소를_꺼_둬도_갱신과_종료_뒤_결제는_한_시간_뒤_주문이_없다고_확인될_때만_한_번_다시_보낸다(boolean ended) {
    ReflectionTestUtils.setField(opsBilling, "heldOrderReleaseEnabled", false);
    Due due =
        ended
            ? due(
                seed ->
                    seed.status("ENDED")
                        .period(daysFromNow(-60), daysFromNow(-30))
                        .endedAt(daysFromNow(-1)))
            : renewalDue();
    gateway.respondWith(PaymentStatus.VERIFYING);
    if (ended) {
      directPayments.retryPayment(due.owner().principal());
    } else {
      jobService.runRenewals(Instant.now());
    }
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    long invoiceId = onlyInvoice();
    String order = orderOf(invoiceId);
    gateway.forgetOrder(order);
    ageAttempts(Duration.ofMinutes(30));

    for (long days : new long[] {0, 2, 8, 40}) {
      Instant at = Instant.now().plus(days, ChronoUnit.DAYS);
      jobService.recoverInterruptedCharges(at);
      jobService.runReconciliation();
      jobService.runFirstCharges(at);
      jobService.runRenewals(at);
      jobService.runRetries(at);
      jobService.runDelinquency(at);
      assertThat(errorOf(() -> directPayments.retryPayment(due.owner().principal()))).isNotNull();
      assertThat(errorOf(() -> chargeService.charge(invoiceId)))
          .isEqualTo(ErrorCode.PAYMENT_VERIFYING);
      assertThatThrownBy(this::releaseOrder)
          .isInstanceOfSatisfying(
              BusinessException.class,
              refused ->
                  assertThat(refused.getDetails()).containsEntry("reason", "RELEASE_DISABLED"));
    }
    assertThat(gateway.charges()).hasSize(1);
    assertThat(onlyInvoice()).isEqualTo(invoiceId);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");

    ageAttempts(Duration.ofHours(2));
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(unresolvedEntries()).isEmpty();
    if (ended) {
      directPayments.retryPayment(due.owner().principal());
    } else {
      makeRetryDue();
      jobService.runRetries(Instant.now());
    }
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).hasSize(2);
    assertThat(gateway.charges().getLast().orderId()).isNotEqualTo(order);
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt WHERE result = 'SUCCESS'"))
        .isEqualTo(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"PRE_PAYMENT", "ENDED", "TRIAL"})
  void 결제_전이거나_종료된_구독의_보류는_해소해도_자동으로_결제하지_않고_대표가_누를_때_한_번만_결제한다(String status) {
    ReflectionTestUtils.setField(opsBilling, "heldAutoChargeReleaseEnabled", false);
    boolean trial = status.equals("TRIAL");
    boolean ended = trial || status.equals("ENDED");
    Due due =
        switch (status) {
          case "PRE_PAYMENT" -> due(seed -> seed.status(status).prePaymentSince(daysFromNow(-2)));
          case "ENDED" ->
              due(
                  seed ->
                      seed.status(status)
                          .period(daysFromNow(-60), daysFromNow(-30))
                          .endedAt(daysFromNow(-1)));
          default -> {
            long event =
                fixtures.trialEvent(
                    "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
            yield due(seed -> seed.status(status).trial(event, daysFromNow(-61), daysFromNow(-1)));
          }
        };
    Runnable pay =
        () -> {
          if (ended) {
            directPayments.retryPayment(due.owner().principal());
          } else {
            directPayments.firstPayment(due.owner().principal(), null);
          }
        };
    gateway.respondWith(PaymentStatus.VERIFYING);
    if (trial) {
      runChargeJobs(Instant.now());
    } else {
      pay.run();
    }
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    gateway.forgetOrder(orderOf(onlyInvoice()));
    ageAttempts(Duration.ofHours(2));
    assertThat(subscriptionStatus(due)).isEqualTo(ended ? "ENDED" : status);
    assertThat(errorOf(pay)).isEqualTo(ErrorCode.PAYMENT_VERIFYING);

    releaseOrder();
    for (long days : new long[] {0, 2, 8, 20}) {
      runChargeJobs(Instant.now().plus(days, ChronoUnit.DAYS));
    }

    assertThat(gateway.charges()).hasSize(1);
    assertThat(subscriptionStatus(due)).isEqualTo(ended ? "ENDED" : status);
    pay.run();
    assertThat(gateway.charges()).hasSize(2);
    assertThat(sentOrders()).isEqualTo(2);
    assertThat(subscriptionStatus(due)).isEqualTo("ACTIVE");
  }

  @ParameterizedTest
  @ValueSource(strings = {"ACTIVE", "PAST_DUE_GRACE"})
  void 자동_결제로_이어질_수_있는_구독의_보류는_이유를_알려_해소를_거절하고_보류를_그대로_둔다(String status) {
    ReflectionTestUtils.setField(opsBilling, "heldAutoChargeReleaseEnabled", false);
    Due due = status.equals("ACTIVE") ? renewalDue() : pastDue(1);
    if (status.equals("PAST_DUE_GRACE")) {
      invoice(due, "FAILED");
      makeRetryDue();
    }
    gateway.respondWith(PaymentStatus.VERIFYING);
    runChargeJobs(Instant.now());
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    long invoiceId = onlyInvoice();
    gateway.forgetOrder(orderOf(invoiceId));
    ageAttempts(Duration.ofHours(2));
    String before = subscriptionStatus(due);

    assertThatThrownBy(this::releaseOrder)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused ->
                assertThat(refused.getDetails())
                    .containsEntry("reason", "AUTOMATIC_CHARGE_MAY_FOLLOW"));
    runChargeJobs(Instant.now());

    assertThat(gateway.charges()).hasSize(1);
    assertThat(unresolvedEntries()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(subscriptionStatus(due)).isEqualTo(before);
  }

  private void runChargeJobs(Instant at) {
    jobService.runFirstCharges(at);
    jobService.runRenewals(at);
    jobService.runRetries(at);
    jobService.runDelinquency(at);
  }

  @Test
  void 카드사가_거절한_뒤의_재시도는_새_주문과_새_멱등키로_보낸다() {
    Due due = renewalDue();
    gateway.respondWith(PaymentStatus.FAILED);
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    makeRetryDue();
    gateway.respondWith(PaymentStatus.SUCCEEDED);

    jobService.runRetries(Instant.now());

    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(sentOrders()).isEqualTo(2);
    assertThat(sentIdempotencyKeys()).isEqualTo(2);
    assertThat(classified(due)).isFalse();
  }

  @Test
  void 승인_요청에_직접_받은_없음_응답도_보류하고_해소한_뒤에만_새_주문으로_보낸다() {
    renewalDue();
    gateway.respondWith(PaymentStatus.FAILED);
    gateway.failWithCode("NOT_FOUND");
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    gateway.respondWith(PaymentStatus.SUCCEEDED);
    makeRetryDue();
    jobService.runRetries(Instant.now());
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(gateway.charges()).hasSize(1);

    gateway.forgetOrder(orderOf(invoiceId));
    ageAttempts(Duration.ofHours(2));
    releaseOrder();
    makeRetryDue();
    jobService.runRetries(Instant.now());

    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(sentOrders()).isEqualTo(2);
    assertThat(sentIdempotencyKeys()).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 해소하거나_조회로_닫은_결제를_다시_보내도_자동_재시도_간격과_횟수는_그대로다(boolean released) {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    gateway.respondWith(PaymentStatus.VERIFYING);
    chargeService.chargeScheduledRenewal(invoiceId);
    int round = 0;
    for (Duration afterDue : List.of(Duration.ofHours(1), Duration.ofDays(3), Duration.ofDays(7))) {
      assertThat(pendingNotices(due)).isEqualTo(++round);
      gateway.forgetOrder(orderOf(invoiceId));
      ageAttempts(Duration.ofHours(2));
      closeOrder(released);
      assertThat(
              count(
                  "SELECT EXTRACT(EPOCH FROM next_retry_at - due_at)::bigint"
                      + " FROM billing_invoice WHERE id = ?",
                  invoiceId))
          .isEqualTo(afterDue.toSeconds());
      assertThat(paymentNotices(due) - pendingNotices(due)).isEqualTo(1);
      jobService.runRetries(Instant.now().plus(Duration.ofDays(10)));
      assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    }
    gateway.forgetOrder(orderOf(invoiceId));
    ageAttempts(Duration.ofHours(2));
    closeOrder(released);

    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE next_retry_at IS NOT NULL"))
        .isZero();
    assertThat(gateway.charges()).hasSize(4);
    assertThat(gateway.approvals()).isZero();
    assertThat(sentOrders()).isEqualTo(4);
    assertThat(sentIdempotencyKeys()).isEqualTo(4);
    assertThat(pendingNotices(due)).isEqualTo(4);
    assertThat(paymentNotices(due) - pendingNotices(due)).isEqualTo(1);
  }

  private long paymentNotices(Due due) {
    return count(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ?"
            + " AND notification_type = 'PAYMENT'",
        due.owner().user().getId());
  }

  private long pendingNotices(Due due) {
    return count(
        "SELECT count(*) FROM notification WHERE recipient_user_id = ?"
            + " AND notification_type = 'PAYMENT' AND message LIKE '%결제 결과를 확인하고 있습니다%'",
        due.owner().user().getId());
  }

  private long heldAfterCrash(Due due) {
    long invoiceId = invoice(due, "UNBILLED");
    doThrow(new AssertionError("프로세스 중단")).doCallRealMethod().when(gateway).charge(any());
    assertThatThrownBy(() -> chargeService.chargeScheduledRenewal(invoiceId))
        .isInstanceOf(AssertionError.class);
    ageAttempts(Duration.ofMinutes(20));
    jobService.recoverInterruptedCharges(Instant.now());
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    ageAttempts(Duration.ofHours(2));
    return invoiceId;
  }

  private List<String> ordersOnHold() {
    return alerts.detect(Instant.now()).stream()
        .filter(alert -> alert.severity() == ReconciliationAlertService.Severity.CRITICAL)
        .map(alert -> alert.type().name() + ":" + alert.subject())
        .filter(alert -> alert.startsWith("CHARGE_ORDER_ON_HOLD:"))
        .toList();
  }

  @Test
  void 보낸_상점이나_자격_증명이_바뀐_주문은_조회로_닫지_않고_해소를_거절하고_경보에_이유를_남긴다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    assertThat(ordersOnHold()).containsExactly("CHARGE_ORDER_ON_HOLD:invoice:" + invoiceId);
    doReturn(new PgProvenance(PgEnvironment.TEST, StubPaymentGateway.MERCHANT_ID, "rotated"))
        .when(gateway)
        .provenance();

    assertThatThrownBy(this::releaseOrder)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused -> assertThat(refused.getDetails()).containsEntry("reason", "SOURCE_CHANGED"));
    jobService.runReconciliation();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    doReturn(new PaymentResult(PaymentStatus.FAILED, null, "ABORTED"))
        .doCallRealMethod()
        .when(gateway)
        .inquire(any(), anyLong());
    jobService.runReconciliation();
    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("VERIFYING");
    assertThat(alerts.detect(Instant.now()))
        .anySatisfy(alert -> assertThat(alert.detail()).contains("보낸 상점·자격 증명이 지금과 달라"));

    doReturn(StubPaymentGateway.PROVENANCE).when(gateway).provenance();
    releaseOrder();
    assertThat(ordersOnHold()).isEmpty();
    makeRetryDue();
    jobService.runRetries(Instant.now());
    assertThat(gateway.charges()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
  }

  @Test
  void 해소한_뒤_카드를_바꾸면_새_주문을_바꾼_카드로_보내고_이전_시도를_남긴다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    String order = orderOf(invoiceId);
    releaseOrder();
    jdbcTemplate.update(
        "UPDATE billing_customer SET billing_key_encrypted = ?, billing_key_registered_at = now()",
        cipher.encrypt("replaced-billing-key"));
    makeRetryDue();

    jobService.runRetries(Instant.now());

    assertThat(gateway.charges())
        .singleElement()
        .satisfies(
            sent -> {
              assertThat(sent.billingKey()).isEqualTo("replaced-billing-key");
              assertThat(sent.orderId()).isNotEqualTo(order);
            });
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT result FROM billing_charge_attempt ORDER BY attempt_no", String.class))
        .containsExactly("FAILED", "SUCCESS");
  }

  @Test
  void 보류한_주문의_승인이_나중에_확인되면_그_승인으로_확정하고_대사_행을_닫는다() {
    Due due = renewalDue();
    long invoiceId = heldAfterCrash(due);
    gateway.recordApproval(orderOf(invoiceId), "late-payment-key", 39_900);

    assertThatThrownBy(this::releaseOrder)
        .isInstanceOfSatisfying(
            BusinessException.class,
            refused -> assertThat(refused.getDetails()).containsEntry("reason", "APPROVAL_FOUND"));
    jobService.runReconciliation();

    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(unresolvedEntries()).isEmpty();
    assertThat(ordersOnHold()).isEmpty();
  }

  @Test
  void 재시도_대상을_고른_뒤_다음_예정일이_바뀌면_보내지_않는다() {
    Due due = pastDue(1);
    long invoiceId = invoice(due, "FAILED");
    makeRetryDue();
    AtomicBoolean once = new AtomicBoolean();
    doAnswer(
            invocation -> {
              if (once.compareAndSet(false, true)) {
                inAnotherWorker(
                    () ->
                        jdbcTemplate.update(
                            "UPDATE billing_invoice SET next_retry_at = now() + interval '3"
                                + " days'"));
              }
              return invocation.callRealMethod();
            })
        .when(billingQueries)
        .findInvoiceSubscriptionId(anyLong());

    jobService.runRetries(Instant.now());

    assertThat(gateway.charges()).isEmpty();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FAILED");
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isZero();
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE next_retry_at > now()"))
        .isEqualTo(1);
  }

  @Test
  void 승인_응답을_기다리는_동안_잠금_접속이_끊기면_조회된_성공도_확정하지_않고_분류도_거절한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicReference<String> whileSending = new AtomicReference<>();
    AtomicReference<Optional<ErrorCode>> refused = new AtomicReference<>();
    beforeFirstChargeIsSent(
        () -> {
          loseSendLock(invoiceId);
          gateway.resolve(orderOf(invoiceId), PaymentStatus.SUCCEEDED);
          chargeService.reconcile(invoiceId);
          whileSending.set(invoiceStatus(invoiceId));
          refused.set(Optional.ofNullable(errorOf(() -> classify(due))));
        });

    chargeService.chargeScheduledRenewal(invoiceId);

    assertThat(whileSending.get()).isEqualTo("PROCESSING");
    assertThat(refused.get()).contains(ErrorCode.PAYMENT_VERIFYING);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(classified(due)).isFalse();
  }

  @Test
  void 승인_요청이_끝나기_전에_조회된_성공은_요청이_끝난_뒤에_확정한다() {
    Due due = renewalDue();
    long invoiceId = invoice(due, "UNBILLED");
    AtomicReference<String> whileSending = new AtomicReference<>();
    AtomicInteger recordedWhileSending = new AtomicInteger();
    beforeFirstChargeIsSent(
        () -> {
          jdbcTemplate.update("UPDATE billing_charge_attempt SET result = 'VERIFYING'");
          jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");
          gateway.resolve(orderOf(invoiceId), PaymentStatus.SUCCEEDED);
          jobService.runReconciliation();
          whileSending.set(invoiceStatus(invoiceId));
          recordedWhileSending.set(unresolvedEntries().size());
        });

    chargeService.chargeScheduledRenewal(invoiceId);

    assertThat(whileSending.get()).isEqualTo("VERIFYING");
    assertThat(recordedWhileSending.get()).isEqualTo(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    assertThat(unresolvedEntries()).isEmpty();
  }

  private long refund(Due due, long invoiceId) {
    return count(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount) VALUES (?, ?, 'SERVICE_FAILURE',"
            + " 'SERVICE_INCIDENT', 1, 'APPROVED', 1000) RETURNING id",
        due.officeId(),
        invoiceId);
  }

  @Test
  void 환불_준비를_저장하기_전부터_분류가_바뀌지_않게_잠그고_분류를_거절한다() throws Exception {
    Due due = renewalDue();
    jobService.runRenewals(Instant.now());
    long refundId = refund(due, onlyInvoice());
    CountDownLatch prepared = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              prepared.countDown();
              awaitLatch(commit);
              return invocation.callRealMethod();
            })
        .doCallRealMethod()
        .when(tokenGenerator)
        .uuid();
    Future<?> refunding = executor.submit(() -> refunds.execute(refundId, operatorId));
    Boolean changeable;
    Future<ErrorCode> classification;
    try {
      awaitLatch(prepared);
      changeable =
          transactionTemplate.execute(
              status ->
                  advisoryLock.tryLockForTransaction(
                      InternalTestOffices.LOCK_PREFIX + due.officeId()));
      classification = executor.submit(() -> errorOf(() -> classify(due)));
      awaitDoneOrBlocked(classification);
    } finally {
      commit.countDown();
    }
    refunding.get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(changeable).isFalse();
    assertThat(classification.get(WAIT_SECONDS, TimeUnit.SECONDS))
        .isEqualTo(ErrorCode.REFUND_VERIFICATION_PENDING);
    assertThat(gateway.cancels()).hasSize(1);
  }

  @Test
  void 청구서_잠금만_쓰는_이전_이미지가_환불을_저장하는_중이면_분류를_거절한다() throws Exception {
    Due due = renewalDue();
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    long refundId = refund(due, invoiceId);
    CountDownLatch stored = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    Future<?> preparing =
        executor.submit(
            () ->
                transactionTemplate.executeWithoutResult(
                    status -> {
                      advisoryLock.lockForTransaction("billing:invoice:" + invoiceId);
                      jdbcTemplate.update(
                          "UPDATE refund_request SET status = 'PROCESSING',"
                              + " pg_idempotency_key = ?, pg_requested_at = now() WHERE id = ?",
                          UUID.randomUUID().toString(),
                          refundId);
                      stored.countDown();
                      awaitLatch(commit);
                    }));
    Future<ErrorCode> classification;
    try {
      awaitLatch(stored);
      classification = executor.submit(() -> errorOf(() -> classify(due)));
      awaitDoneOrBlocked(classification);
    } finally {
      commit.countDown();
    }
    preparing.get(WAIT_SECONDS, TimeUnit.SECONDS);

    assertThat(classification.get(WAIT_SECONDS, TimeUnit.SECONDS))
        .isEqualTo(ErrorCode.REFUND_VERIFICATION_PENDING);
    assertThat(classified(due)).isFalse();
  }

  @Test
  void 환불_취소를_보낸_동안에는_분류를_거절한다() {
    Due due = renewalDue();
    jobService.runRenewals(Instant.now());
    long invoiceId = onlyInvoice();
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");
    long refundId = refund(due, invoiceId);
    AtomicReference<Optional<ErrorCode>> refused = new AtomicReference<>();
    gateway.beforeNextCancel(
        () -> {
          try {
            refused.set(
                Optional.ofNullable(
                    executor
                        .submit(() -> errorOf(() -> classify(due)))
                        .get(WAIT_SECONDS, TimeUnit.SECONDS)));
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        });

    refunds.execute(refundId, operatorId);

    assertThat(gateway.cancels()).hasSize(1);
    assertThat(refused.get()).contains(ErrorCode.REFUND_VERIFICATION_PENDING);
    assertThat(classified(due)).isFalse();
    ageAttempts(Duration.ofMinutes(5));
    classify(due);
    assertThat(classified(due)).isTrue();
  }

  @Test
  void 두_배치와_분류가_동시에_실행돼도_한_번만_청구하고_분류_뒤에는_새_시도가_없다() throws Exception {
    for (int round = 0; round < 6; round++) {
      Due due = renewalDue();
      CyclicBarrier barrier = new CyclicBarrier(3);
      List<Future<?>> work = new ArrayList<>();
      for (int worker = 0; worker < 2; worker++) {
        work.add(
            executor.submit(
                () -> {
                  barrier.await();
                  jobService.runRenewals(Instant.now());
                  return null;
                }));
      }
      Future<ErrorCode> classification =
          executor.submit(
              () -> {
                barrier.await();
                return errorOf(() -> classify(due));
              });
      for (Future<?> running : work) {
        running.get(WAIT_SECONDS, TimeUnit.SECONDS);
      }
      ErrorCode refused = classification.get(WAIT_SECONDS, TimeUnit.SECONDS);

      assertThat(refused).isIn(null, ErrorCode.PAYMENT_VERIFYING);
      assertThat(classified(due)).isEqualTo(refused == null);
      assertThat(
              count(
                  "SELECT count(*) FROM billing_charge_attempt a JOIN billing_invoice i"
                      + " ON i.id = a.invoice_id WHERE i.office_id = ?",
                  due.officeId()))
          .isLessThanOrEqualTo(1);
      assertThat(
              count(
                  "SELECT count(*) FROM billing_charge_attempt a"
                      + " JOIN billing_invoice i ON i.id = a.invoice_id"
                      + " JOIN billing_internal_test_office_event e ON e.office_id = i.office_id"
                      + " WHERE i.office_id = ? AND (a.resolved_at IS NULL"
                      + " OR a.resolved_at > e.recorded_at)",
                  due.officeId()))
          .isZero();
    }
  }
}
