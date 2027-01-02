package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.billing.service.BillingChargeService;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingPeriods;
import com.sairo.be.domain.billing.service.ConsentWithdrawals;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.InvoiceIssuer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.Offer;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.PromotionStatus;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.State;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.billing.service.SubscriptionCurrentService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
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
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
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
      "sairo.billing.flat-rate-quote-acceptance-enabled=false",
      "sairo.billing.revoked-office-settlement-enabled=false"
    })
@Import(OneMonthContractIntegrationTest.OffsetClockConfig.class)
class OneMonthContractIntegrationTest extends OpsConsoleTestBase {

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

  static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final String EARLY_IN_THE_MONTH = "01-04T10:00:00+09:00";
  static final String LAST_DAY = "01-31T12:00:00+09:00";
  private static final List<Long> NOTICE_DAYS = List.of(30L, 14L, 7L, 1L);

  @Autowired OffsetClock offsetClock;
  @Autowired LaunchPaidPromotionService promotions;
  @Autowired DirectPaymentService directPayment;
  @Autowired BillingJobService billingJob;
  @Autowired BillingChargeService chargeService;
  @Autowired StubPaymentGateway paymentGateway;
  @Autowired private SubscriptionCurrentService subscriptionCurrent;
  @Autowired private SubscriptionRepository subscriptionRepository;
  @Autowired private BillingQueryRepository billingQueries;
  @Autowired private InvoiceIssuer invoiceIssuer;
  @Autowired private ConsentWithdrawals consentWithdrawals;
  @Autowired private LiveChargingGuard liveChargingGuard;
  @Autowired private TransactionTemplate transactionTemplate;

  @Autowired
  @Qualifier("billingKeyCipher") private TextCipher billingKeyCipher;

  private Object originalLiveKey;

  record Owner(TestData.Staff staff, long officeId, long subscriptionId) {
    StaffPrincipal principal() {
      return staff.principal();
    }
  }

  record Paid(Owner office, ZonedDateTime startsAt) {
    Instant paidEnd() {
      return startsAt.plusMonths(1).toInstant();
    }

    Instant freeEnd() {
      return startsAt.plusMonths(2).toInstant();
    }

    Instant monthsAfterStart(int months) {
      return startsAt.plusMonths(months).toInstant();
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
  @CsvSource({"PERSONAL,39000,19500", "PRO,59000,29500", "BUSINESS,79000,39500"})
  void anAgreedContractIsChargedTheNormalPriceOnceWhenTheFreeMonthEnds(
      PlanCode plan, long monthly, long first) {
    Paid paid = paidOn(EARLY_IN_THE_MONTH, plan);
    Owner office = paid.office();
    assertThat(amounts()).containsExactly(first);
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_paid_promotion_benefit WHERE office_id = ?"
                    + " AND first_payment_amount_won = ? AND normal_monthly_amount_won = ?"
                    + " AND free_months = 1 AND free_benefit_amount_won = ?"
                    + " AND paid_period_starts_at = ? AND paid_period_ends_at = ?"
                    + " AND free_period_ends_at = ?",
                office.officeId(),
                first,
                monthly,
                monthly,
                Timestamp.from(paid.startsAt().toInstant()),
                Timestamp.from(paid.paidEnd()),
                Timestamp.from(paid.freeEnd())))
        .isOne();
    assertThat(periodEnd(office)).isEqualTo(paid.freeEnd());

    runJobsAt(paid.startsAt().plusDays(10).toInstant());
    assertThat(state(office)).isEqualTo(State.PAID_PERIOD);
    runJobsAt(paid.paidEnd().minusSeconds(60));
    assertThat(state(office)).isEqualTo(State.PAID_PERIOD);
    runJobsAt(paid.paidEnd());
    assertThat(state(office)).isEqualTo(State.FREE_PERIOD);
    assertThat(amounts()).containsExactly(first);

    offsetClock.moveTo(paid.freeEnd().minus(7, ChronoUnit.DAYS));
    PromotionStatus renewal = promotions.status(office.principal(), null);
    assertThat(renewal.reconsentRequired()).isTrue();
    assertThat(renewal.consent().statementVersion()).isEqualTo("LAUNCH_RENEWAL_CONSENT_V2");
    assertThat(renewal.consent().statement())
        .contains("직전 이용료 0원에서 정상 월 이용료 " + String.format("%,d원", monthly));
    assertThat(
            promotions
                .consent(office.principal(), consentRequest(renewal), null)
                .schedule()
                .renewalConsentRecorded())
        .isTrue();
    var agreed = subscriptionCurrent.current(office.principal());
    assertThat(agreed.nextChargeAt().toInstant()).isEqualTo(paid.freeEnd());
    assertThat(agreed.nextChargeAmount()).isEqualTo(monthly);

    runJobsAt(paid.freeEnd().minusSeconds(60));
    assertThat(amounts()).containsExactly(first);
    assertThat(invoices(office)).hasSize(1);

    runJobsAt(paid.freeEnd());
    assertThat(amounts()).containsExactly(first, monthly);
    runJobsAt(paid.freeEnd().plusSeconds(1));
    runJobsAt(paid.freeEnd().plusSeconds(300));
    runJobsAt(paid.freeEnd().plus(1, ChronoUnit.DAYS));
    runJobsAt(paid.monthsAfterStart(3).minusSeconds(60));
    assertThat(amounts()).containsExactly(first, monthly);
    assertThat(invoices(office)).hasSize(2);
    Map<String, Object> normal = invoices(office).getLast();
    assertThat(normal.get("status")).isEqualTo("PAID");
    assertThat(normal.get("amount")).isEqualTo(monthly);
    assertThat(normal.get("price_version")).isEqualTo("FLAT-" + plan + "-1");
    assertThat(instant(normal, "billing_period_start")).isEqualTo(paid.freeEnd());
    assertThat(instant(normal, "billing_period_end")).isEqualTo(paid.monthsAfterStart(3));
    assertThat(periodEnd(office)).isEqualTo(paid.monthsAfterStart(3));
    assertThat(state(office)).isEqualTo(State.NORMAL_BILLING);
  }

  @ParameterizedTest
  @EnumSource(
      value = PlanCode.class,
      names = {"PERSONAL", "PRO", "BUSINESS"})
  void aContractWithoutConsentEndsWithTheFreeMonthAndIsNeverCharged(PlanCode plan) {
    Paid paid = paidOn(EARLY_IN_THE_MONTH, plan);
    Owner office = paid.office();
    List<Long> onlyTheFirst = amounts();
    assertThat(onlyTheFirst).hasSize(1);

    runJobsAt(paid.freeEnd().minusSeconds(60));
    assertThat(subscription(office).get("status")).isEqualTo("ACTIVE");
    assertThat(subscriptionCurrent.current(office.principal()).nextChargeAt()).isNull();

    runJobsAt(paid.freeEnd());
    assertEndedWithoutACharge(paid, onlyTheFirst);
    assertThat(invoices(office)).hasSize(1);
  }

  @Test
  void anInvoiceAlreadyIssuedForTheNormalPriceIsCancelledWhenItsConsentIsWithdrawn() {
    Paid paid = paidOn(EARLY_IN_THE_MONTH, PlanCode.PRO);
    Owner office = paid.office();
    List<Long> onlyTheFirst = amounts();
    offsetClock.moveTo(paid.freeEnd().minus(7, ChronoUnit.DAYS));
    agree(office);

    offsetClock.moveTo(paid.freeEnd());
    transactionTemplate.executeWithoutResult(
        tx ->
            assertThat(
                    invoiceIssuer.issue(
                        subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                        paid.freeEnd(),
                        BillingPeriods.boundary(paid.freeEnd(), 1),
                        paid.freeEnd()))
                .isPresent());
    Map<String, Object> issued = invoices(office).getLast();
    assertThat(issued.get("status")).isEqualTo("UNBILLED");
    assertThat(issued.get("amount")).isEqualTo(59000L);

    offsetClock.moveTo(paid.freeEnd().plusSeconds(20));
    transactionTemplate.executeWithoutResult(
        tx ->
            consentWithdrawals.record(
                subscriptionRepository.findById(office.subscriptionId()).orElseThrow(),
                offsetClock.instant()));
    runJobsAt(paid.freeEnd().plusSeconds(40));

    assertEndedWithoutACharge(paid, onlyTheFirst);
    assertThat(invoices(office)).hasSize(2);
    assertThat(invoices(office).getLast().get("status")).isEqualTo("CANCELLED");
  }

  @ParameterizedTest
  @ValueSource(strings = {EARLY_IN_THE_MONTH, LAST_DAY})
  void consentIsRefusedBeforeItOpensAndAfterTheFreeMonthEnds(String firstPaidOn) {
    Paid paid = paidOn(firstPaidOn, PlanCode.PRO);
    Owner office = paid.office();
    Instant opensAt = paid.freeEnd().minus(30, ChronoUnit.DAYS);

    offsetClock.moveTo(opensAt);
    PromotionStatus opened = promotions.status(office.principal(), null);
    assertThat(opened.reconsentRequired()).isTrue();
    assertThat(opened.schedule().renewalConsentOpensAt().toInstant()).isEqualTo(opensAt);
    assertThat(opened.schedule().renewalConsentExpiresAt().toInstant()).isEqualTo(paid.freeEnd());
    ConsentRequest conversion = consentRequest(opened);

    for (Instant early : List.of(opensAt.minus(1, ChronoUnit.DAYS), opensAt.minusSeconds(60))) {
      offsetClock.moveTo(early);
      PromotionStatus notOpen = promotions.status(office.principal(), null);
      assertThat(notOpen.reconsentRequired()).isFalse();
      assertBusiness(
          () -> promotions.consent(office.principal(), conversion, null),
          ErrorCode.CONSENT_TERMS_MISMATCH);
      assertThat(
              promotions
                  .consent(office.principal(), consentRequest(notOpen), null)
                  .schedule()
                  .renewalConsentRecorded())
          .isFalse();
      assertThat(conversionConsents(office)).isZero();
    }

    offsetClock.moveTo(paid.freeEnd());
    assertBusiness(
        () -> promotions.consent(office.principal(), conversion, null),
        ErrorCode.CONSENT_TERMS_MISMATCH);
    runJobsAt(paid.freeEnd().plusSeconds(30));
    assertThat(subscription(office).get("status")).isEqualTo("ENDED");
    assertBusiness(
        () -> promotions.consent(office.principal(), conversion, null),
        ErrorCode.INVALID_TRANSITION);
    assertThat(conversionConsents(office)).isZero();
    assertThat(amounts()).hasSize(1);
  }

  @Test
  void consentGivenInsideTheDiscountedMonthIsKeptUntilTheFreeMonthEnds() {
    Paid paid = paidOn(EARLY_IN_THE_MONTH, PlanCode.PRO);
    Owner office = paid.office();
    Instant opensAt = paid.freeEnd().minus(30, ChronoUnit.DAYS);
    assertThat(opensAt).isBefore(paid.paidEnd());

    runJobsAt(opensAt);
    assertThat(state(office)).isEqualTo(State.PAID_PERIOD);
    assertThat(consentNotices(office)).isOne();
    agree(office);
    assertThat(conversionConsents(office)).isOne();

    for (long days : NOTICE_DAYS) {
      runJobsAt(paid.freeEnd().minus(days, ChronoUnit.DAYS).plusSeconds(60));
    }
    assertThat(consentNotices(office)).isOne();
    assertThat(amounts()).containsExactly(29500L);
    runJobsAt(paid.freeEnd());
    assertThat(amounts()).containsExactly(29500L, 59000L);
  }

  @ParameterizedTest
  @ValueSource(strings = {EARLY_IN_THE_MONTH, LAST_DAY})
  void theFourNoticesAreSentOnceEachOnTheirOwnDay(String firstPaidOn) {
    Paid paid = paidOn(firstPaidOn, PlanCode.PRO);
    Owner office = paid.office();
    assertThat(ReflectionTestUtils.getField(billingJob, "launchConversionNoticeEnabled"))
        .isEqualTo(false);
    List<Long> sentOn = new ArrayList<>();
    for (long days = 32; days >= 1; days--) {
      Instant due = paid.freeEnd().minus(days, ChronoUnit.DAYS);
      long before = consentNotices(office);
      runJobsAt(due.minusSeconds(60));
      assertThat(consentNotices(office)).as("%d일 전이 되기 1분 전", days).isEqualTo(before);
      runJobsAt(due);
      long after = consentNotices(office);
      runJobsAt(due.plusSeconds(300));
      runJobsAt(due.plus(12, ChronoUnit.HOURS));
      assertThat(consentNotices(office)).as("%d일 전 반복 실행", days).isEqualTo(after);
      for (long sent = before; sent < after; sent++) {
        sentOn.add(days);
      }
    }
    assertThat(sentOn).isEqualTo(NOTICE_DAYS);
    List<Instant> scheduled =
        jdbcTemplate
            .queryForList(
                "SELECT scheduled_at FROM system_job_run WHERE office_id = ? AND status = 'SUCCESS'"
                    + " AND job_name = 'billing-launch-renewal-consent-notice' ORDER BY id",
                Timestamp.class,
                office.officeId())
            .stream()
            .map(Timestamp::toInstant)
            .toList();
    assertThat(scheduled)
        .isEqualTo(
            NOTICE_DAYS.stream().map(d -> paid.freeEnd().minus(d, ChronoUnit.DAYS)).toList());

    runJobsAt(paid.freeEnd());
    runJobsAt(paid.freeEnd().plus(1, ChronoUnit.DAYS));
    assertThat(consentNotices(office)).isEqualTo(4);
  }

  @Test
  void noticesDependOnTheOfficeBeingOpenWhileTheNoticeSwitchIsOff() {
    Paid paid = paidOn(EARLY_IN_THE_MONTH, PlanCode.PRO);
    Owner office = paid.office();
    recordOpening(office.officeId(), "CLOSE");
    runJobsAt(paid.freeEnd().minus(30, ChronoUnit.DAYS));
    runJobsAt(paid.freeEnd().minus(14, ChronoUnit.DAYS));
    assertThat(consentNotices(office)).isZero();

    recordOpening(office.officeId(), "OPEN");
    runJobsAt(paid.freeEnd().minus(7, ChronoUnit.DAYS));
    runJobsAt(paid.freeEnd().minus(7, ChronoUnit.DAYS).plusSeconds(300));
    assertThat(consentNotices(office)).isOne();
  }

  @Test
  void aContractPaidOnTheLastDayOfJanuaryFollowsTheLastDayOfEachMonth() {
    Paid paid = paidOn(LAST_DAY, PlanCode.PRO);
    Owner office = paid.office();
    int year = paid.startsAt().getYear();
    assertThat(day(paid.startsAt().toInstant())).isEqualTo(LocalDate.of(year, 1, 31));
    var schedule = promotions.status(office.principal(), null).schedule();
    assertThat(day(schedule.paidPeriodEndsAt().toInstant()))
        .isEqualTo(YearMonth.of(year, 2).atEndOfMonth());
    assertThat(day(schedule.freePeriodEndsAt().toInstant())).isEqualTo(LocalDate.of(year, 3, 31));
    assertThat(day(schedule.normalBillingStartsAt().toInstant()))
        .isEqualTo(LocalDate.of(year, 3, 31));
    assertThat(day(schedule.renewalConsentOpensAt().toInstant()))
        .isEqualTo(LocalDate.of(year, 3, 1));
    assertThat(periodEnd(office)).isEqualTo(paid.freeEnd());

    runJobsAt(paid.paidEnd().minusSeconds(60));
    assertThat(state(office)).isEqualTo(State.PAID_PERIOD);
    runJobsAt(paid.paidEnd());
    assertThat(state(office)).isEqualTo(State.FREE_PERIOD);
    runJobsAt(LocalDate.of(year, 3, 1).atStartOfDay(SEOUL).toInstant());
    assertThat(state(office)).isEqualTo(State.FREE_PERIOD);
    assertThat(amounts()).containsExactly(29500L);

    offsetClock.moveTo(paid.freeEnd().minus(7, ChronoUnit.DAYS));
    assertThat(promotions.status(office.principal(), null).consent().statement())
        .contains("3월 31일", "31일(그 날짜가 없는 달은 그달 말일)");
    agree(office);
    runJobsAt(LocalDate.of(year, 3, 30).atTime(23, 59).atZone(SEOUL).toInstant());
    runJobsAt(paid.freeEnd().minusSeconds(60));
    assertThat(amounts()).containsExactly(29500L);
    runJobsAt(paid.freeEnd());
    assertThat(amounts()).containsExactly(29500L, 59000L);
    Instant april = periodEnd(office);
    assertThat(april).isEqualTo(paid.monthsAfterStart(3));
    assertThat(day(april)).isEqualTo(LocalDate.of(year, 4, 30));

    runJobsAt(april.minusSeconds(60));
    assertThat(amounts()).containsExactly(29500L, 59000L);
    runJobsAt(april);
    runJobsAt(april.plusSeconds(300));
    assertThat(amounts()).containsExactly(29500L, 59000L, 59000L);
    assertThat(periodEnd(office)).isEqualTo(paid.monthsAfterStart(4));
    assertThat(day(periodEnd(office))).isEqualTo(LocalDate.of(year, 5, 31));
  }

  Instant pay(Owner office) {
    directPayment.firstPayment(office.principal(), firstPaymentRequest(office));
    return instant(invoices(office).getLast(), "billing_period_start");
  }

  FirstPaymentRequest firstPaymentRequest(Owner office) {
    var terms = billingQueries.findFlatRateTerms(office.officeId()).orElseThrow();
    var promotion = billingQueries.findLaunchPaidPromotionTerms(office.officeId()).orElseThrow();
    return new FirstPaymentRequest(
        terms.contractId(), terms.priceRevision(), promotion.firstPaymentAmountWon());
  }

  Paid paidOn(String monthDayAndTime, PlanCode plan) {
    seedOneMonthPolicy();
    publishPrices();
    Owner office = office();
    StaffPrincipal principal = office.principal();
    offsetClock.moveTo(upcoming(monthDayAndTime));
    Offer offer = promotions.status(principal, plan).offer();
    assertThat(offer.freeMonths()).isOne();
    PromotionStatus contracted = promotions.contract(principal, contractRequest(offer), null);
    assertThat(contracted.contract().freeMonths()).isOne();
    assertThat(promotions.consent(principal, consentRequest(contracted), null).state())
        .isEqualTo(State.READY_FOR_FIRST_PAYMENT);
    assertThat(amounts()).isEmpty();
    return new Paid(office, pay(office).atZone(SEOUL));
  }

  void agree(Owner office) {
    PromotionStatus renewal = promotions.status(office.principal(), null);
    assertThat(renewal.reconsentRequired()).isTrue();
    assertThat(
            promotions
                .consent(office.principal(), consentRequest(renewal), null)
                .schedule()
                .renewalConsentRecorded())
        .isTrue();
  }

  void runJobsAt(Instant at) {
    offsetClock.moveTo(at);
    billingJob.runAll(at);
  }

  List<Long> amounts() {
    return paymentGateway.charges().stream().map(charge -> charge.amount()).toList();
  }

  State state(Owner office) {
    return promotions.status(office.principal(), null).state();
  }

  List<Map<String, Object>> invoices(Owner office) {
    return jdbcTemplate.queryForList(
        "SELECT id, status, amount, price_version, billing_period_start, billing_period_end"
            + " FROM billing_invoice WHERE subscription_id = ? ORDER BY id",
        office.subscriptionId());
  }

  Instant periodEnd(Owner office) {
    return instant(subscription(office), "current_period_end");
  }

  static LocalDate day(Instant at) {
    return at.atZone(SEOUL).toLocalDate();
  }

  static Instant instant(Map<String, Object> row, String column) {
    return ((Timestamp) row.get(column)).toInstant();
  }

  private Map<String, Object> subscription(Owner office) {
    return jdbcTemplate.queryForMap(
        "SELECT status, current_period_end, ended_at FROM subscription WHERE id = ?",
        office.subscriptionId());
  }

  private long conversionConsents(Owner office) {
    return count(
        "SELECT count(*) FROM billing_flat_rate_paid_consent WHERE office_id = ?"
            + " AND statement_version = 'LAUNCH_RENEWAL_CONSENT_V2'",
        office.officeId());
  }

  private long consentNotices(Owner office) {
    return notices(office, "PLAN_CHANGED", "%그 전에 구독 화면에서 동의해%");
  }

  private long notices(Owner office, String type, String message) {
    return count(
        "SELECT count(*) FROM notification WHERE office_id = ? AND recipient_user_id = ?"
            + " AND notification_type = ? AND message LIKE ?",
        office.officeId(),
        office.staff().user().getId(),
        type,
        message);
  }

  private void assertEndedWithoutACharge(Paid paid, List<Long> charged) {
    Owner office = paid.office();
    for (Duration later : List.of(Duration.ofMinutes(5), Duration.ofDays(1), Duration.ofDays(31))) {
      assertThat(subscription(office).get("status")).isEqualTo("ENDED");
      assertThat(instant(subscription(office), "ended_at")).isEqualTo(paid.freeEnd());
      assertThat(amounts()).isEqualTo(charged);
      assertThat(billingQueries.outstandingAmount(office.officeId())).isZero();
      assertThat(notices(office, "PAYMENT", "%정상 요금은 청구하지 않았습니다%")).isOne();
      var current = subscriptionCurrent.current(office.principal());
      assertThat(current.nextChargeAt()).isNull();
      assertThat(current.canRetryPayment()).isFalse();
      runJobsAt(paid.freeEnd().plus(later));
    }
    assertThat(amounts()).isEqualTo(charged);
    assertThat(subscription(office).get("status")).isEqualTo("ENDED");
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

  private static void assertBusiness(ThrowingCallable operation, ErrorCode code) {
    assertThatThrownBy(operation)
        .isInstanceOfSatisfying(
            BusinessException.class, failure -> assertThat(failure.getErrorCode()).isEqualTo(code));
  }

  private void seedOneMonthPolicy() {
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
                  now() + interval '2 years', 50, 1, ARRAY['PERSONAL', 'PRO', 'BUSINESS'], true,
                  true, '출시 유료 혜택', '첫 달 반값, 이후 1개월 무료', ?, now(), now())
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
}
