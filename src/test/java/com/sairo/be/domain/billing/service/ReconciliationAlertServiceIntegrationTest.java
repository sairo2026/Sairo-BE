package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Channel;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Decision;
import com.sairo.be.domain.billing.repository.LegalWithdrawalRepository.Determination;
import com.sairo.be.domain.billing.service.ReconciliationAlertService.Alert;
import com.sairo.be.domain.billing.service.ReconciliationAlertService.ScanResult;
import com.sairo.be.domain.billing.service.ReconciliationAlertService.Severity;
import com.sairo.be.domain.billing.service.ReconciliationAlertService.Type;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.port.stub.StubMailSender;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/** 거래 대사 경보의 탐지·심각도·중복 방지·재발송·해결 흐름이다. 외부 PG는 쓰지 않고 내부 원장 상태만 본다. */
@IntegrationTest
class ReconciliationAlertServiceIntegrationTest extends AuthIntegrationTestBase {

  // KST 2027-01-06 14:00. 전일 영업일은 2027-01-05다.
  private static final Instant NOW = Instant.parse("2027-01-06T05:00:00Z");
  private static final String PREVIOUS_DAY_JOB_KEY = "billing-reconciliation:2027-01-05";

  @Autowired private JdbcClient jdbcClient;
  @Autowired private SystemJobRunService jobRunService;
  @Autowired private PaymentGatewayRouter router;
  @Autowired private StubMailSender mailSender;
  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  private ReconciliationAlertService service;
  private BillingFixtures fixtures;
  private TestData.Staff owner;
  private long subscriptionId;
  private long consentId;
  private int sequence;

  @BeforeEach
  void seed() {
    mailSender.clear();
    service =
        new ReconciliationAlertService(
            jdbcClient, jobRunService, router, mailSender, "ops@sairo.test");
    fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    owner =
        new TestData(appUserRepository, officeRepository, officeMembershipRepository)
            .approvedStaff(OfficeMembershipRole.OWNER);
    Instant now = Instant.now();
    subscriptionId =
        fixtures
            .subscription(owner.office().getId())
            .status("ACTIVE")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    consentId =
        fixtures.consent(
            subscriptionId, owner.user().getId(), owner.office().getId(), 33_000, 3_000, 33_000);
    jobRun(PREVIOUS_DAY_JOB_KEY, "SUCCESS", 1, null, NOW.minus(Duration.ofHours(8)));
  }

  private long invoice(long amount, String status) {
    sequence++;
    Instant start = Instant.parse("2026-12-01T00:00:00Z").plusSeconds(sequence);
    return fixtures
        .invoice(owner.office().getId(), subscriptionId, consentId)
        .amount(amount)
        .status(status)
        .period(start, start.plus(Duration.ofDays(30)))
        .insert();
  }

  private void attempt(long invoiceId, int no, String result, String orderId, Instant at) {
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_transaction_id, pg_order_id, idempotency_key,"
            + " attempted_at, resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential',"
            + " ?, ?, ?, ?, ?, ?, ?, ?)",
        invoiceId,
        no,
        result,
        "SUCCESS".equals(result) ? "paykey-" + orderId : null,
        orderId,
        UUID.randomUUID().toString(),
        Timestamp.from(at),
        "PROCESSING".equals(result) || "VERIFYING".equals(result) ? null : Timestamp.from(at));
  }

  private long entry(String status, String orderId, Long refundId, long internal, long pg) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " refund_request_id, office_id, internal_amount, pg_amount, status, created_at)"
            + " VALUES (DATE '2027-01-05', 'PG_QUERY', ?, ?, ?, ?, ?, ?, ?) RETURNING id",
        Long.class,
        orderId,
        refundId,
        owner.office().getId(),
        internal,
        pg,
        status,
        Timestamp.from(NOW.minus(Duration.ofHours(1))));
  }

  private void jobRun(String key, String status, int attempts, String error, Instant startedAt) {
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, idempotency_key, status, scheduled_at, started_at,"
            + " attempt_count, error_code) VALUES ('billing-reconciliation', ?, ?, ?, ?, ?, ?)",
        key,
        status,
        Timestamp.from(startedAt),
        Timestamp.from(startedAt),
        attempts,
        error);
  }

  private List<Alert> detect(Instant at) {
    return service.detect(at);
  }

  private void seedSuccessfulDays(String first, String through) {
    LocalDate.parse(first)
        .datesUntil(LocalDate.parse(through).plusDays(1))
        .forEach(day -> jobRun("billing-reconciliation:" + day, "SUCCESS", 1, null, NOW));
  }

  private long openIncidents() {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM incident_log WHERE title LIKE '[대사경보]%' AND status IN"
            + " ('DETECTED','CONFIRMED','RESPONDING')",
        Long.class);
  }

  @Test
  void 정상_상태면_경보가_없다() {
    assertThat(detect(NOW)).isEmpty();
    assertThat(service.scan(NOW)).isEqualTo(new ScanResult(0, 0, 0, 0));
    assertThat(mailSender.sent()).isEmpty();
  }

  @Test
  void 해결되지_않은_금액_불일치는_높음으로_장애_건을_열고_메일을_보내며_같은_주기에는_다시_보내지_않는다() {
    entry("AMOUNT_MISMATCH", "ORDER-A1", null, 33_000, 30_000);

    ScanResult first = service.scan(NOW);
    assertThat(first.active()).isEqualTo(1);
    assertThat(first.sent()).isEqualTo(1);
    assertThat(first.opened()).isEqualTo(1);
    assertThat(mailSender.sent()).hasSize(1);
    assertThat(mailSender.sent().get(0).to()).isEqualTo("ops@sairo.test");
    assertThat(mailSender.sent().get(0).subject()).contains("HIGH", "AMOUNT_MISMATCH");
    assertThat(openIncidents()).isEqualTo(1);

    ScanResult again = service.scan(NOW.plus(Duration.ofMinutes(5)));
    assertThat(again.sent()).isZero();
    assertThat(again.opened()).isZero();
    assertThat(mailSender.sent()).hasSize(1);
    assertThat(openIncidents()).isEqualTo(1);
  }

  @Test
  void 대사_경보의_발송_결과가_불명이면_같은_알림을_재실행하지_않는다() {
    entry("AMOUNT_MISMATCH", "ORDER-UNKNOWN", null, 33_000, 30_000);
    AtomicInteger sends = new AtomicInteger();
    var uncertain =
        new ReconciliationAlertService(
            jdbcClient,
            jobRunService,
            router,
            message -> {
              sends.incrementAndGet();
              throw MailDeliveryException.uncertainProviderOutcome("SES_500");
            },
            "ops@sairo.test");

    assertThat(uncertain.scan(NOW).sent()).isZero();
    assertThat(uncertain.scan(NOW.plusSeconds(1)).sent()).isZero();
    assertThat(sends.get()).isEqualTo(1);
    String key =
        jdbcTemplate.queryForObject(
            "SELECT idempotency_key FROM system_job_run WHERE error_code ="
                + " 'ALERT_MAIL_OUTCOME_UNKNOWN'",
            String.class);
    assertThat(jobRunService.rerunFailed(key, sends::incrementAndGet))
        .isEqualTo(SystemJobRunService.RerunOutcome.NOT_STARTED);
    assertThat(sends.get()).isEqualTo(1);
  }

  @Test
  void 중복을_막는_발송_수단은_결과를_모르는_알림을_같은_키로_다시_보낸다() {
    entry("AMOUNT_MISMATCH", "ORDER-SAMEKEY", null, 33_000, 30_000);
    MailFake mail = new MailFake(true);
    ReconciliationAlertService alerts = mailing(mail);
    mail.failure = MailDeliveryException.uncertainProviderOutcome("RESEND_500");

    assertThat(alerts.scan(NOW).sent()).isZero();
    mail.failure = null;
    assertThat(alerts.scan(NOW.plusSeconds(1)).sent()).isEqualTo(1);

    assertThat(mail.attempted).hasSize(2);
    assertThat(mail.attempted.get(0).idempotencyKey())
        .isNotBlank()
        .isEqualTo(mail.attempted.get(1).idempotencyKey());
  }

  @Test
  void 같은_키가_이미_쓰였다는_응답이면_그_주기에는_다시_보내지_않는다() {
    entry("AMOUNT_MISMATCH", "ORDER-USEDKEY", null, 33_000, 30_000);
    MailFake mail = new MailFake(true);
    ReconciliationAlertService alerts = mailing(mail);
    mail.failure = new MailDeliveryException(false, true, "RESEND_409");

    alerts.scan(NOW);
    alerts.scan(NOW.plusSeconds(1));

    assertThat(mail.attempted).hasSize(1);
  }

  @Test
  void 복구_메일이_실패하면_간격을_늘려_정해진_횟수까지만_다시_보낸다() {
    MailFake mail = new MailFake(false);
    ReconciliationAlertService alerts = openedThenCleared("ORDER-RETRY", mail);
    mail.failure = new MailDeliveryException(false, true, "SES_THROTTLED");

    Instant at = NOW.plus(Duration.ofMinutes(10));
    assertThat(alerts.scan(at).recovered()).isEqualTo(1);
    assertThat(openIncidents()).isZero();
    recoveryStartedAt(at);
    alerts.scan(at.plus(Duration.ofMinutes(4)));
    assertThat(mail.recoveries()).hasSize(1);
    for (int retry = 1; retry < 12; retry++) {
      at = at.plus(Duration.ofMinutes(5L * Math.min(retry, 7)));
      alerts.scan(at);
      recoveryStartedAt(at);
    }

    assertThat(mail.recoveries()).hasSize(ReconciliationAlertService.RECOVERY_MAIL_ATTEMPTS);
  }

  @Test
  void 실패한_복구_메일은_다음_점검에서_한_번만_나간다() {
    MailFake mail = new MailFake(false);
    ReconciliationAlertService alerts = openedThenCleared("ORDER-LATER", mail);
    mail.failure = new MailDeliveryException(false, true, "SES_THROTTLED");
    Instant at = NOW.plus(Duration.ofMinutes(10));
    alerts.scan(at);
    recoveryStartedAt(at);
    mail.failure = null;

    alerts.scan(at.plus(Duration.ofMinutes(5)));
    alerts.scan(at.plus(Duration.ofMinutes(30)));

    assertThat(mail.recoveries()).hasSize(2);
    assertThat(mail.recoveries().get(1).body()).contains("ORDER-LATER");
    assertThat(recoveryStatus()).isEqualTo("SUCCESS");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 결과를_모르는_복구_메일은_중복을_막을_수_있을_때만_같은_키로_다시_보낸다(boolean idempotent) {
    MailFake mail = new MailFake(idempotent);
    ReconciliationAlertService alerts = openedThenCleared("ORDER-UNSURE", mail);
    mail.failure = MailDeliveryException.uncertainProviderOutcome("MAIL_500");
    Instant at = NOW.plus(Duration.ofMinutes(10));
    alerts.scan(at);
    recoveryStartedAt(at);
    mail.failure = null;

    alerts.scan(at.plus(Duration.ofMinutes(10)));

    assertThat(mail.recoveries()).hasSize(idempotent ? 2 : 1);
    assertThat(mail.recoveries())
        .extracting(MailMessage::idempotencyKey)
        .containsOnly(mail.recoveries().getFirst().idempotencyKey());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 보내다_멈춘_복구_메일은_중복을_막을_수_있을_때만_다시_보낸다(boolean idempotent) {
    MailFake mail = new MailFake(idempotent);
    ReconciliationAlertService alerts = openedThenCleared("ORDER-CRASH", mail);
    mail.failure = new MailDeliveryException(false, true, "MAIL_429");
    Instant at = NOW.plus(Duration.ofMinutes(10));
    alerts.scan(at);
    jdbcTemplate.update(
        "UPDATE system_job_run SET status = 'RUNNING', error_code = NULL, finished_at = NULL,"
            + " started_at = ? WHERE job_name = 'billing-reconciliation-recovery'",
        Timestamp.from(at));
    mail.failure = null;

    alerts.scan(at.plus(Duration.ofMinutes(10)));
    assertThat(mail.recoveries()).hasSize(1);
    alerts.scan(at.plus(Duration.ofMinutes(20)));

    assertThat(mail.recoveries()).hasSize(idempotent ? 2 : 1);
    assertThat(recoveryStatus()).isEqualTo(idempotent ? "SUCCESS" : "FAILED");
  }

  @Test
  void 메일_주소가_없던_동안_닫힌_장애_건의_복구는_주소가_생긴_뒤_보낸다() {
    MailFake mail = new MailFake(false);
    openedThenCleared("ORDER-NOADDR", mail);
    new ReconciliationAlertService(jdbcClient, jobRunService, router, mail, "")
        .scan(NOW.plus(Duration.ofMinutes(10)));
    assertThat(openIncidents()).isZero();
    assertThat(mail.recoveries()).isEmpty();

    mailing(mail).scan(NOW.plus(Duration.ofMinutes(20)));

    assertThat(mail.recoveries()).hasSize(1);
  }

  @Test
  void 복구_발송_대기를_저장하지_못하면_장애_건도_닫지_않는다() {
    MailFake mail = new MailFake(false);
    ReconciliationAlertService alerts = openedThenCleared("ORDER-ATOMIC", mail);
    Instant at = NOW.plus(Duration.ofMinutes(10));
    long incident =
        jdbcTemplate.queryForObject(
            "SELECT id FROM incident_log WHERE title LIKE '%ORDER-ATOMIC%'", Long.class);
    jdbcTemplate.update(
        "INSERT INTO system_job_run (job_name, idempotency_key, status) VALUES"
            + " ('billing-reconciliation-recovery', ?, 'SUCCESS')",
        "recon-recovery:" + incident + ":" + at.toEpochMilli());

    assertThat(alerts.scan(at).recovered()).isZero();
    assertThat(openIncidents()).isEqualTo(1);
    assertThat(mail.recoveries()).isEmpty();

    assertThat(alerts.scan(at.plusSeconds(1)).recovered()).isEqualTo(1);
    assertThat(mail.recoveries()).hasSize(1);
  }

  private static final class MailFake implements MailSender {

    private final boolean idempotent;
    private final List<MailMessage> attempted = new ArrayList<>();
    private MailDeliveryException failure;

    private MailFake(boolean idempotent) {
      this.idempotent = idempotent;
    }

    @Override
    public void send(MailMessage message) {
      attempted.add(message);
      if (failure != null) {
        throw failure;
      }
    }

    @Override
    public boolean supportsIdempotency() {
      return idempotent;
    }

    private List<MailMessage> recoveries() {
      return attempted.stream().filter(mail -> mail.subject().contains("복구")).toList();
    }
  }

  private ReconciliationAlertService mailing(MailSender sender) {
    return new ReconciliationAlertService(
        jdbcClient, jobRunService, router, sender, "ops@sairo.test");
  }

  private ReconciliationAlertService openedThenCleared(String orderId, MailSender sender) {
    long id = entry("AMOUNT_MISMATCH", orderId, null, 33_000, 30_000);
    ReconciliationAlertService alerts = mailing(sender);
    alerts.scan(NOW);
    assertThat(openIncidents()).isEqualTo(1);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = ?, difference_reason = 'x',"
            + " resolution_evidence = 'y' WHERE id = ?",
        Timestamp.from(NOW),
        id);
    return alerts;
  }

  private void recoveryStartedAt(Instant at) {
    jdbcTemplate.update(
        "UPDATE system_job_run SET started_at = ? WHERE job_name ="
            + " 'billing-reconciliation-recovery'",
        Timestamp.from(at));
  }

  private String recoveryStatus() {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM system_job_run WHERE job_name = 'billing-reconciliation-recovery'",
        String.class);
  }

  @Test
  void 재발송_주기가_지나면_다시_알리되_장애_건은_새로_열지_않는다() {
    entry("AMOUNT_MISMATCH", "ORDER-A2", null, 33_000, 30_000);
    service.scan(NOW);
    jobRun("billing-reconciliation:2027-01-06", "SUCCESS", 1, null, NOW.plus(Duration.ofHours(10)));

    ScanResult later = service.scan(NOW.plus(Duration.ofHours(25)));

    assertThat(later.sent()).isEqualTo(1);
    assertThat(later.opened()).isZero();
    assertThat(mailSender.sent()).hasSize(2);
    assertThat(openIncidents()).isEqualTo(1);
  }

  @Test
  void PG에만_있는_거래는_긴급이다() {
    entry("PG_ONLY", "ORDER-P1", null, 0, 33_000);

    List<Alert> alerts = detect(NOW);

    assertThat(alerts)
        .extracting(Alert::type, Alert::severity)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(Type.PG_ONLY_TRANSACTION, Severity.CRITICAL));
  }

  @Test
  void 해결한_항목과_일치_항목과_확인_중_항목은_경보로_남기지_않는다() {
    long resolved = entry("AMOUNT_MISMATCH", "ORDER-R1", null, 33_000, 30_000);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = ?, difference_reason = 'x',"
            + " resolution_evidence = 'y' WHERE id = ?",
        Timestamp.from(NOW),
        resolved);
    entry("MATCHED", "ORDER-R2", null, 33_000, 33_000);
    entry("VERIFYING", "ORDER-R3", null, 33_000, 33_000);

    assertThat(detect(NOW)).isEmpty();
  }

  @Test
  void 같은_주문의_최근_항목이_일치로_바뀌었으면_이전_불일치는_경보로_남기지_않는다() {
    entry("AMOUNT_MISMATCH", "ORDER-S1", null, 33_000, 30_000);
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " office_id, internal_amount, pg_amount, status) VALUES (DATE '2027-01-06',"
            + " 'PG_QUERY', 'ORDER-S1', ?, 33000, 33000, 'MATCHED')",
        owner.office().getId());

    assertThat(detect(NOW)).isEmpty();
  }

  @Test
  void 해결되지_않은_불일치가_사흘을_넘으면_장기_미해결이_긴급으로_더해진다() {
    long id = entry("INTERNAL_ONLY", "ORDER-L1", null, 33_000, 0);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET created_at = ? WHERE id = ?",
        Timestamp.from(NOW.minus(Duration.ofDays(4))),
        id);

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(Type.INTERNAL_ONLY_TRANSACTION, Severity.HIGH),
            org.assertj.core.groups.Tuple.tuple(Type.LONG_UNRESOLVED, Severity.CRITICAL));
  }

  @Test
  void 남은_금액이_달라져_기록이_더해져도_장기_미해결은_처음_기록부터_세고_최신_금액을_보인다() {
    Instant first = NOW.minus(Duration.ofDays(4));
    long id = entry("PG_ONLY", "ORDER-L2", null, 0, 39_900);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET created_at = ? WHERE id = ?",
        Timestamp.from(first),
        id);
    service.scan(NOW);
    assertThat(openIncidents()).isEqualTo(2);

    entry("PG_ONLY", "ORDER-L2", null, 0, 29_900);

    assertThat(detect(NOW))
        .filteredOn(alert -> alert.type() == Type.LONG_UNRESOLVED)
        .singleElement()
        .satisfies(alert -> assertThat(alert.toString()).contains("29900").doesNotContain("39900"));
    service.scan(NOW.plus(Duration.ofMinutes(10)));
    assertThat(openIncidents()).isEqualTo(2);

    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = ? WHERE id = ?",
        Timestamp.from(NOW),
        id);
    assertThat(detect(NOW)).extracting(Alert::type).containsExactly(Type.PG_ONLY_TRANSACTION);
  }

  @ParameterizedTest
  @ValueSource(strings = {"INTERNAL_ONLY", "VERIFYING"})
  void 주문과_환불_번호가_모두_없는_항목은_청구서별로_따로_세고_따로_알린다(String status) {
    long old = invoiceOnlyEntry(invoice(39_900, "PAID"), status, NOW.minus(Duration.ofDays(4)));
    long recent = invoiceOnlyEntry(invoice(59_000, "PAID"), status, NOW.minus(Duration.ofHours(1)));
    String oldSubject = "invoice:" + old;
    String recentSubject = "invoice:" + recent;

    List<Alert> alerts = detect(NOW);

    if ("VERIFYING".equals(status)) {
      assertThat(alerts)
          .filteredOn(alert -> alert.type() == Type.UNDETERMINED_ENTRY)
          .extracting(Alert::subject)
          .contains(oldSubject);
      return;
    }
    assertThat(alerts)
        .filteredOn(alert -> alert.type() == Type.INTERNAL_ONLY_TRANSACTION)
        .extracting(Alert::subject)
        .containsExactlyInAnyOrder(oldSubject, recentSubject);
    assertThat(alerts)
        .filteredOn(alert -> alert.type() == Type.LONG_UNRESOLVED)
        .extracting(Alert::subject)
        .containsExactly(oldSubject);
  }

  private long invoiceOnlyEntry(long invoiceId, String status, Instant createdAt) {
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, invoice_id,"
            + " office_id, internal_amount, status, created_at)"
            + " VALUES (DATE '2027-01-05', 'INTERNAL', ?, ?, 39900, ?, ?)",
        invoiceId,
        owner.office().getId(),
        status,
        Timestamp.from(createdAt));
    return invoiceId;
  }

  @Test
  void 조건이_사라지면_열린_장애_건을_복구로_닫는다() {
    long id = entry("AMOUNT_MISMATCH", "ORDER-C1", null, 33_000, 30_000);
    service.scan(NOW);
    assertThat(openIncidents()).isEqualTo(1);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = ?, difference_reason = 'x',"
            + " resolution_evidence = 'y' WHERE id = ?",
        Timestamp.from(NOW),
        id);

    ScanResult cleared = service.scan(NOW.plus(Duration.ofMinutes(10)));

    assertThat(cleared.recovered()).isEqualTo(1);
    assertThat(openIncidents()).isZero();
    assertThat(mailSender.sent()).hasSize(2);
    assertThat(mailSender.sent().get(1).subject()).contains("복구");
    assertThat(mailSender.sent().get(1).body()).contains("ORDER-C1");
    service.scan(NOW.plus(Duration.ofMinutes(20)));
    assertThat(mailSender.sent()).hasSize(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM incident_log WHERE title LIKE '[대사경보]%'", String.class))
        .isEqualTo("RECOVERED");
  }

  @Test
  void 한_청구서에_성공_결제가_둘_이상이면_긴급이다() {
    long invoice = invoice(33_000, "PAID");
    attempt(invoice, 1, "SUCCESS", "ORDER-D1", NOW.minus(Duration.ofDays(1)));
    attempt(invoice, 2, "SUCCESS", "ORDER-D2", NOW.minus(Duration.ofDays(1)));

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity, Alert::subject)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                Type.DUPLICATE_SUCCESS, Severity.CRITICAL, "invoice:" + invoice));
  }

  @Test
  void 완료_환불_합계가_결제액을_넘으면_긴급이다() {
    long invoice = invoice(10_000, "PARTIALLY_REFUNDED");
    for (int i = 0; i < 2; i++) {
      jdbcTemplate.update(
          "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
              + " reason_event_id, status, pg_idempotency_key, refund_amount, resolved_at) VALUES"
              + " (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', ?, 'COMPLETED', ?, 6000, ?)",
          owner.office().getId(),
          invoice,
          100 + i,
          UUID.randomUUID().toString(),
          Timestamp.from(NOW));
    }

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(Type.REFUND_OVER_LIMIT, Severity.CRITICAL));
  }

  @Test
  void 결과가_불명확한_결제는_바로_긴급이고_결과가_정해지면_사라진다() {
    long invoice = invoice(33_000, "VERIFYING");
    attempt(invoice, 1, "VERIFYING", "ORDER-U1", NOW.minus(Duration.ofMinutes(30)));

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity, Alert::subject)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                Type.CHARGE_ORDER_ON_HOLD, Severity.CRITICAL, "invoice:" + invoice));
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, status) VALUES (DATE '2027-01-05',"
            + " 'PG_QUERY', 'ORDER-U1', ?, ?, 33000, 'VERIFYING')",
        invoice,
        owner.office().getId());
    assertThat(detect(NOW))
        .singleElement()
        .satisfies(
            alert ->
                assertThat(alert.detail())
                    .contains("/ops/billing/reconciliation?businessDate=2027-01-05 "));
    assertThat(service.scan(NOW).opened()).isEqualTo(1);

    jdbcTemplate.update("UPDATE billing_reconciliation_entry SET resolved_at = now()");
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'FAILED', failure_category = 'OTHER',"
            + " failure_reason = 'REJECT_CARD_COMPANY', resolved_at = ?",
        Timestamp.from(NOW));
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'FAILED'");
    assertThat(detect(NOW)).isEmpty();
  }

  @Test
  void 확인_중_환불이_오래되면_경보가_난다() {
    long invoice = invoice(33_000, "PAID");
    jdbcTemplate.update(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, pg_idempotency_key, refund_amount, pg_requested_at)"
            + " VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', 1, 'VERIFYING', ?, 5000, ?)",
        owner.office().getId(),
        invoice,
        UUID.randomUUID().toString(),
        Timestamp.from(NOW.minus(Duration.ofHours(30))));

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(Type.UNDETERMINED_REFUND, Severity.HIGH));
  }

  @Test
  void 법정_청약철회_접수는_즉시_경보로_남고_최종_결정_뒤_사라진다() {
    long invoice = invoice(33_000, "PAID");
    long refund =
        jdbcTemplate.queryForObject(
            "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
                + " status, requested_at) VALUES (?, ?, 'LEGAL_WITHDRAWAL', 'USER_REQUEST',"
                + " 'RECEIVED', ?) RETURNING id",
            Long.class,
            owner.office().getId(),
            invoice,
            Timestamp.from(NOW));

    assertThat(detect(NOW))
        .filteredOn(alert -> alert.type() == Type.LEGAL_WITHDRAWAL_PENDING)
        .singleElement()
        .satisfies(
            alert -> {
              assertThat(alert.subject()).isEqualTo("refund:" + refund);
              assertThat(alert.severity()).isEqualTo(Severity.HIGH);
            });
    var legalWithdrawals = new LegalWithdrawalRepository(jdbcClient);
    long reviewer = fixtures.creatorOperator();
    legalWithdrawals.assign(refund, reviewer, NOW);
    LocalDate sentInWriting = LocalDate.parse("2026-12-18");
    LocalDate verifiedDeadline = LocalDate.parse("2026-12-24");
    legalWithdrawals.record(
        refund,
        reviewer,
        NOW,
        new Determination(
            Channel.WRITTEN,
            sentInWriting,
            UUID.randomUUID(),
            Decision.FULL,
            UUID.randomUUID(),
            verifiedDeadline,
            UUID.randomUUID(),
            0L,
            33_000L));
    assertThat(detect(NOW))
        .filteredOn(alert -> alert.type() == Type.LEGAL_WITHDRAWAL_PENDING)
        .singleElement()
        .satisfies(
            alert -> {
              assertThat(alert.severity()).isEqualTo(Severity.CRITICAL);
              assertThat(alert.detail()).contains("법정 환급 기한 경과");
            });
    jdbcTemplate.update("UPDATE refund_request SET status = 'REJECTED' WHERE id = ?", refund);
    assertThat(detect(NOW)).extracting(Alert::type).doesNotContain(Type.LEGAL_WITHDRAWAL_PENDING);
  }

  @Test
  void 대사_배치가_실패하면_알리고_다른_영업일에도_실패하면_반복_실패가_긴급이다() {
    seedSuccessfulDays("2027-01-04", "2027-01-04");
    jobRun(
        "billing-reconciliation:2027-01-03",
        "FAILED",
        1,
        "PG_TIMEOUT",
        NOW.minus(Duration.ofDays(3)));
    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(Type.JOB_FAILED, Severity.HIGH));

    jdbcTemplate.update(
        """
        UPDATE system_job_run SET status = 'FAILED', attempt_count = 2, error_code = 'PG_TIMEOUT'
        WHERE idempotency_key = 'billing-reconciliation:2027-01-04'
        """);
    assertThat(detect(NOW))
        .extracting(Alert::type)
        .containsExactlyInAnyOrder(Type.JOB_FAILED, Type.JOB_FAILED, Type.JOB_REPEATED_FAILURE);
  }

  @Test
  void 전일_대사가_시작_시각이_지나도_없으면_누락으로_알린다() {
    jdbcTemplate.update("DELETE FROM system_job_run");

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::subject)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(Type.JOB_MISSING, PREVIOUS_DAY_JOB_KEY));

    // KST 01:00은 아직 시작할 시간이 아니다.
    assertThat(detect(Instant.parse("2027-01-05T16:00:00Z"))).isEmpty();
  }

  @Test
  void 오래_실행_중인_대사_배치는_멈춤으로_알린다() {
    jobRun("billing-reconciliation:2027-01-04", "RUNNING", 1, null, NOW.minus(Duration.ofHours(5)));

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity)
        .containsExactly(org.assertj.core.groups.Tuple.tuple(Type.JOB_STUCK, Severity.HIGH));
  }

  @Test
  void 메일_주소가_없으면_메일은_보내지_않고_장애_건과_로그만_남긴다() {
    ReconciliationAlertService noMail =
        new ReconciliationAlertService(jdbcClient, jobRunService, router, mailSender, "");
    entry("PG_ONLY", "ORDER-N1", null, 0, 33_000);

    ScanResult result = noMail.scan(NOW);

    assertThat(result.sent()).isEqualTo(1);
    assertThat(mailSender.sent()).isEmpty();
    assertThat(openIncidents()).isEqualTo(1);
  }

  @Test
  void 오래전에_실패한_대사_배치도_성공하기_전까지_경보가_남는다() {
    seedSuccessfulDays("2026-12-11", "2027-01-04");
    jobRun(
        "billing-reconciliation:2026-12-10",
        "FAILED",
        4,
        "PG_TIMEOUT",
        NOW.minus(Duration.ofDays(27)));

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::subject)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                Type.JOB_FAILED, "billing-reconciliation:2026-12-10"));
  }

  @Test
  void 자동_복구_조회창을_지난_누락일도_경보에_남는다() {
    seedSuccessfulDays("2026-11-18", "2026-11-18");
    seedSuccessfulDays("2026-11-20", "2027-01-04");
    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::subject)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                Type.JOB_MISSING, "billing-reconciliation:2026-11-19"));
  }

  @Test
  void 재조회로도_확정하지_못한_확인_중_대사_항목은_나이에_따라_경보가_난다() {
    long id = entry("VERIFYING", "ORDER-VE1", null, 33_000, 33_000);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET created_at = ? WHERE id = ?",
        Timestamp.from(NOW.minus(Duration.ofHours(30))),
        id);

    assertThat(detect(NOW))
        .extracting(Alert::type, Alert::severity, Alert::subject)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(
                Type.UNDETERMINED_ENTRY, Severity.HIGH, "order:ORDER-VE1"));

    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " office_id, internal_amount, pg_amount, status) VALUES (DATE '2027-01-06',"
            + " 'PG_QUERY', 'ORDER-VE1', ?, 33000, 33000, 'MATCHED')",
        owner.office().getId());
    assertThat(detect(NOW)).isEmpty();
  }

  @Test
  void 복구_뒤_같은_시간_구간에서_같은_경보가_재발하면_새_장애_건으로_메일을_다시_보낸다() {
    long first = entry("AMOUNT_MISMATCH", "ORDER-R1", null, 33_000, 30_000);
    service.scan(NOW);
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = ?, difference_reason = 'x',"
            + " resolution_evidence = 'y' WHERE id = ?",
        Timestamp.from(NOW),
        first);
    service.scan(NOW.plus(Duration.ofMinutes(10)));
    assertThat(mailSender.sent()).hasSize(2);

    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = NULL, difference_reason = NULL,"
            + " resolution_evidence = NULL WHERE id = ?",
        first);
    ScanResult again = service.scan(NOW.plus(Duration.ofMinutes(20)));

    assertThat(again.opened()).isEqualTo(1);
    assertThat(again.sent()).isEqualTo(1);
    assertThat(mailSender.sent()).hasSize(3);
    assertThat(mailSender.sent().get(2).subject()).contains("AMOUNT_MISMATCH");
  }
}
