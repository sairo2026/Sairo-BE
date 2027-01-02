package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.ReconciliationAlertService;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.PaymentGatewayRouter;
import com.sairo.be.global.support.PaymentSendLock;
import com.sairo.be.support.IntegrationTest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class StaleProcessingChargeIntegrationTest extends PaymentTestBase {

  @Autowired private BillingJobService jobs;
  @Autowired private ReconciliationAlertService alerts;
  @Autowired private PaymentSendLock sendLock;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private SystemJobRunService jobRuns;
  @Autowired private PaymentGatewayRouter gatewayRouter;
  @MockitoSpyBean private HeldChargeOrders heldOrders;

  @Test
  void 회수하다_한_건이_실패해도_나머지를_보류로_넘기고_실패한_건은_정리될_때까지_경보로_남긴다() {
    List<Long> invoices = List.of(processing(Duration.ofHours(1)), processing(Duration.ofHours(1)));
    AtomicLong failing = failFirstHold();

    jobs.runAll(Instant.now());
    alerts.scan(Instant.now());

    long failed = failing.get();
    long other = invoices.stream().filter(id -> id != failed).findFirst().orElseThrow();
    assertThat(invoices).contains(failed);
    assertThat(status(other)).isEqualTo("VERIFYING");
    assertThat(incidents(other, "DETECTED")).isZero();
    assertThat(status(failed)).isEqualTo("PROCESSING");
    assertThat(incidents(failed, "DETECTED")).isEqualTo(1);
    assertThat(summary(failed)).contains("보류로 넘기지 못함").doesNotContain("SAIRO-", "보내는 작업");

    reset(heldOrders);
    jobs.runAll(Instant.now());
    alerts.scan(Instant.now());

    assertThat(status(failed)).isEqualTo("VERIFYING");
    assertThat(incidents(failed, "DETECTED")).isZero();
    assertThat(incidents(failed, "RECOVERED")).isEqualTo(1);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 보류_기록을_채우다_한_건이_실패해도_나머지와_처리_중_주문을_이어서_처리한다() {
    List<Long> held = List.of(processing(Duration.ofHours(3)), processing(Duration.ofHours(3)));
    jdbcTemplate.update("UPDATE billing_invoice SET status = 'VERIFYING'");
    jdbcTemplate.update("UPDATE billing_charge_attempt SET result = 'VERIFYING'");
    long stale = processing(Duration.ofHours(1));
    AtomicLong failing = failFirstHold();

    jobs.runAll(Instant.now());

    assertThat(held).contains(failing.get());
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT DISTINCT invoice_id FROM billing_reconciliation_entry", Long.class))
        .contains(stale)
        .containsAnyElementsOf(held.stream().filter(id -> id != failing.get()).toList());
    assertThat(status(stale)).isEqualTo("VERIFYING");
  }

  @Test
  void 보내는_중인_주문은_십오_분이_지나도_건드리지_않고_경보만_띄우며_끝나면_닫는다() {
    long invoice = processing(Duration.ofMinutes(20));

    try (PaymentSendLock.Held sending = sendLock.hold(PaymentSendLock.billingInvoice(invoice))) {
      jobs.runAll(Instant.now());
      alerts.scan(Instant.now());

      assertThat(status(invoice)).isEqualTo("PROCESSING");
      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT result FROM billing_charge_attempt WHERE invoice_id = ?",
                  String.class,
                  invoice))
          .isEqualTo("PROCESSING");
      assertThat(incidents(invoice, "DETECTED")).isEqualTo(1);
      assertThat(summary(invoice)).contains("보내는 작업이 아직 끝나지 않음");
      sending.requireStillHeld();
    }
    jobs.runAll(Instant.now());
    alerts.scan(Instant.now());

    assertThat(status(invoice)).isEqualTo("VERIFYING");
    assertThat(incidents(invoice, "DETECTED")).isZero();
    assertThat(incidents(invoice, "RECOVERED")).isEqualTo(1);
    assertThat(paymentGateway.charges()).isEmpty();
  }

  @Test
  void 십오_분이_지나지_않은_처리_중_주문은_경보를_띄우지_않는다() {
    long invoice = processing(Duration.ofMinutes(10));

    jobs.runAll(Instant.now());
    alerts.scan(Instant.now());

    assertThat(status(invoice)).isEqualTo("PROCESSING");
    assertThat(incidents(invoice, "DETECTED")).isZero();
  }

  @Test
  void 배포_뒤_확인_SQL은_십오_분을_넘긴_처리_중과_확인_중_주문의_수와_가장_오래된_시각만_낸다() {
    String sql =
        """
        SELECT g.result,
               count(a.id) AS orders,
               min(a.attempted_at) AT TIME ZONE 'Asia/Seoul' AS oldest_kst
          FROM (VALUES ('PROCESSING'), ('VERIFYING')) g(result)
          LEFT JOIN billing_charge_attempt a
            ON a.result = g.result AND a.attempted_at <= now() - interval '15 minutes'
         GROUP BY g.result
         ORDER BY g.result
        """;
    assertThat(jdbcTemplate.queryForList(sql))
        .extracting(
            row -> row.get("result"), row -> row.get("orders"), row -> row.get("oldest_kst"))
        .containsExactly(tuple("PROCESSING", 0L, null), tuple("VERIFYING", 0L, null));

    processing(Duration.ofMinutes(5));
    processing(Duration.ofMinutes(30));
    long oldest = processing(Duration.ofMinutes(50));
    long held = processing(Duration.ofMinutes(40));
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = 'VERIFYING' WHERE invoice_id = ?", held);

    assertThat(jdbcTemplate.queryForList(sql))
        .extracting(
            row -> row.get("result"), row -> row.get("orders"), row -> row.get("oldest_kst"))
        .containsExactly(
            tuple("PROCESSING", 2L, attemptedKst(oldest)),
            tuple("VERIFYING", 1L, attemptedKst(held)));
  }

  private Timestamp attemptedKst(long invoice) {
    return jdbcTemplate.queryForObject(
        "SELECT attempted_at AT TIME ZONE 'Asia/Seoul' FROM billing_charge_attempt"
            + " WHERE invoice_id = ?",
        Timestamp.class,
        invoice);
  }

  @Test
  void 데이터베이스_오류로_한_건이_실패해도_나머지는_따로_저장되고_실패한_건만_경보로_남긴다() {
    long failed = processing(Duration.ofHours(1));
    long other = processing(Duration.ofHours(1));
    jdbcTemplate.execute(
        "ALTER TABLE billing_reconciliation_entry ADD CONSTRAINT refuse_hold CHECK (invoice_id <> "
            + failed
            + ") NOT VALID");
    try {
      jobs.runAll(Instant.now());
      alerts.scan(Instant.now());
    } finally {
      jdbcTemplate.execute("ALTER TABLE billing_reconciliation_entry DROP CONSTRAINT refuse_hold");
    }

    assertThat(status(other)).isEqualTo("VERIFYING");
    assertThat(incidents(other, "DETECTED")).isZero();
    assertThat(status(failed)).isEqualTo("PROCESSING");
    assertThat(summary(failed)).contains("보류로 넘기지 못함");
    jobs.runAll(Instant.now());
    alerts.scan(Instant.now());
    assertThat(status(failed)).isEqualTo("VERIFYING");
    assertThat(incidents(failed, "RECOVERED")).isEqualTo(1);
  }

  @Test
  void 정확히_십오_분이_된_순간부터_경보를_띄운다() {
    long invoice = processing(Duration.ofHours(1));
    Instant attemptedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET attempted_at = ?", Timestamp.from(attemptedAt));
    Instant boundary = attemptedAt.plus(Duration.ofMinutes(15));

    alerts.scan(boundary.minusNanos(1_000));
    assertThat(incidents(invoice, "DETECTED")).isZero();
    alerts.scan(boundary);
    assertThat(incidents(invoice, "DETECTED")).isEqualTo(1);
  }

  @Test
  void 점검이_읽은_뒤에_끝난_결제에는_경보도_메일도_남기지_않는다() {
    long first = processing(Duration.ofHours(1));
    long settled = processing(Duration.ofHours(1));
    List<MailMessage> mails = new ArrayList<>();
    ReconciliationAlertService mailing =
        new ReconciliationAlertService(
            jdbcClient,
            jobRuns,
            gatewayRouter,
            mail -> {
              mails.add(mail);
              jdbcTemplate.update(
                  "UPDATE billing_charge_attempt SET result = 'SUCCESS', resolved_at = now()"
                      + " WHERE invoice_id = ?",
                  settled);
              jdbcTemplate.update(
                  "UPDATE billing_invoice SET status = 'PAID', paid_at = now() WHERE id = ?",
                  settled);
            },
            "ops@example.invalid");

    mailing.scan(Instant.now());

    assertThat(incidents(first, "DETECTED")).isEqualTo(1);
    assertThat(incidents(settled, "DETECTED")).isZero();
    assertThat(mails)
        .filteredOn(m -> m.subject().contains("CHARGE_PROCESSING_STALE"))
        .singleElement()
        .satisfies(
            m ->
                assertThat(m.body())
                    .contains(title(first).substring("[대사경보] CHARGE_PROCESSING_STALE:".length())));
  }

  @Test
  void 보내는_작업이_끝났는데_보류로_넘기지_못하면_열린_경보의_원인을_바꾼다() {
    long invoice = processing(Duration.ofMinutes(20));
    try (PaymentSendLock.Held sending = sendLock.hold(PaymentSendLock.billingInvoice(invoice))) {
      alerts.scan(Instant.now());
      assertThat(summary(invoice)).contains("보내는 작업이 아직 끝나지 않음");
      sending.requireStillHeld();
    }

    alerts.scan(Instant.now());

    assertThat(incidents(invoice, "DETECTED")).isEqualTo(1);
    assertThat(summary(invoice)).contains("보류로 넘기지 못함").doesNotContain("보내는 작업");
  }

  @Test
  void 옛_서버가_자동으로_닫은_경보는_다시_열고_모르는_종류의_경보는_닫지_않는다() {
    long invoice = processing(Duration.ofHours(1));
    alerts.scan(Instant.now());
    jdbcTemplate.update(
        "UPDATE incident_log SET status = 'RECOVERED', recovered_at = now(),"
            + " summary = summary || ' | 자동 해제: 조건이 사라짐'");
    String unknown = "[대사경보] KIND_OF_A_NEWER_SERVER:invoice:" + invoice;
    jdbcTemplate.update(
        "INSERT INTO incident_log (title, affected_services, status, detected_at, summary)"
            + " VALUES (?, '결제', 'DETECTED', now(), '시험')",
        unknown);

    alerts.scan(Instant.now());

    assertThat(incidents(invoice, "RECOVERED")).isEqualTo(1);
    assertThat(incidents(invoice, "DETECTED")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM incident_log WHERE title = ?", String.class, unknown))
        .isEqualTo("DETECTED");
  }

  private AtomicLong failFirstHold() {
    AtomicLong failing = new AtomicLong();
    doAnswer(
            call -> {
              long invoice = call.getArgument(1);
              failing.compareAndSet(0, invoice);
              if (failing.get() == invoice) {
                throw new IllegalStateException("시험 오류");
              }
              return call.callRealMethod();
            })
        .when(heldOrders)
        .open(anyString(), anyLong(), anyLong(), anyLong(), any());
    return failing;
  }

  private long processing(Duration age) {
    Ready ready =
        ready(seed -> seed.status("ACTIVE").period(daysFromNow(-10), daysFromNow(20)), true, true);
    long officeId = ready.owner().office().getId();
    fixtures
        .invoice(officeId, ready.subscriptionId(), ready.consentId())
        .status("PROCESSING")
        .period(daysFromNow(-10), daysFromNow(20))
        .insert();
    long invoice =
        jdbcTemplate.queryForObject(
            "SELECT id FROM billing_invoice WHERE office_id = ?", Long.class, officeId);
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, pg_order_id, idempotency_key, result, attempted_at)"
            + " VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, ?,"
            + " CAST(gen_random_uuid() AS text), 'PROCESSING', ?)",
        invoice,
        "SAIRO-" + invoice + "-1-stale",
        Timestamp.from(Instant.now().minus(age)));
    return invoice;
  }

  private String status(long invoice) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoice);
  }

  private long incidents(long invoice, String status) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM incident_log WHERE title = ? AND status = ?",
        Long.class,
        title(invoice),
        status);
  }

  private String summary(long invoice) {
    return jdbcTemplate.queryForObject(
        "SELECT summary FROM incident_log WHERE title = ?", String.class, title(invoice));
  }

  private static String title(long invoice) {
    return "[대사경보] CHARGE_PROCESSING_STALE:invoice:" + invoice;
  }
}
