package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.auth.service.AccessJudgement;
import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.domain.billing.repository.HeldChargeOrders;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.DirectPaymentService;
import com.sairo.be.domain.billing.service.FailureCategories;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
class AccessOverdueReasonIntegrationTest extends PaymentTestBase {

  @Autowired private BillingJobService jobs;
  @Autowired private DirectPaymentService payments;
  @Autowired private AccessContextService access;
  @Autowired private TransactionTemplate transactionTemplate;
  @Autowired private HeldChargeOrders heldOrders;
  @Autowired private JdbcClient jdbcClient;
  @MockitoSpyBean private BillingQueryRepository queries;

  @Test
  void 청구서_없이_제한된_구독은_미납이라고_하지_않는다() throws Exception {
    Ready ready = renewalDue(false);

    jobs.runRenewals(Instant.now());
    jobs.runDelinquency(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("PAST_DUE_RESTRICTED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM billing_invoice", Long.class))
        .isZero();
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());
  }

  @Test
  void 결제가_거절돼_제한되면_대표에게만_미납이라고_하고_다시_결제한_결과를_모르면_말하지_않는다() throws Exception {
    Ready ready = renewalDue(true);
    paymentGateway.respondWith(PaymentStatus.FAILED);
    jobs.runRenewals(Instant.now());
    assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
    TestData.Staff agent = memberIn(ready.owner(), OfficeMembershipRole.AGENT);
    jobs.runDelinquency(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("PAST_DUE_RESTRICTED");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").value("UNPAID"));
    context(agent)
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());

    paymentGateway.respondWith(PaymentStatus.VERIFYING);
    jobs.runRetries(Instant.now());

    assertThat(invoiceStatus(ready)).isEqualTo("VERIFYING");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());
  }

  @Test
  void 체험이_끝나고_첫_결제가_거절되면_반환_기간에도_미납을_먼저_알린다() throws Exception {
    Ready ready = trialDue();
    paymentGateway.respondWith(PaymentStatus.FAILED);

    jobs.runFirstCharges(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("ENDED");
    assertThat(invoiceStatus(ready)).isEqualTo("FAILED");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").value("UNPAID"))
        .andExpect(jsonPath("$.returnPeriodEndsAt").isNotEmpty());
  }

  @Test
  void 체험이_끝나고_첫_결제의_결과를_모르면_까닭을_말하지_않는다() throws Exception {
    Ready ready = trialDue();
    paymentGateway.respondWith(PaymentStatus.VERIFYING);

    jobs.runFirstCharges(Instant.now());

    assertThat(subscriptionStatus(ready)).isEqualTo("ENDED");
    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist())
        .andExpect(jsonPath("$.returnPeriodEndsAt").isNotEmpty());
  }

  @Test
  void 청구서를_조회하지_못해도_로그인과_접근_상태는_그대로_알리고_까닭만_비운다() throws Exception {
    Ready ready = trialDue();
    paymentGateway.respondWith(PaymentStatus.FAILED);
    jobs.runFirstCharges(Instant.now());
    Cookie cookie = cookieOf(ready.owner());

    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("LOCK TABLE billing_invoice IN ACCESS EXCLUSIVE MODE");
          CompletableFuture.runAsync(() -> assertAccessWithoutReason(ready, cookie))
              .orTimeout(20, TimeUnit.SECONDS)
              .join();
        });

    context(ready.owner()).andExpect(jsonPath("$.overdueReason").value("UNPAID"));
  }

  @Test
  void 판정한_뒤_다시_결제가_끝나면_구독이_끝났다고_하지_않는다() throws Exception {
    Ready ready = returning();
    context(ready.owner()).andExpect(jsonPath("$.overdueReason").value("SUBSCRIPTION_ENDED"));
    AtomicBoolean paid = new AtomicBoolean();
    doAnswer(
            call -> {
              if (paid.compareAndSet(false, true)) {
                CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()))
                    .join();
              }
              return call.callRealMethod();
            })
        .when(queries)
        .overdueState(anyLong(), any());

    context(ready.owner())
        .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
        .andExpect(jsonPath("$.overdueReason").doesNotExist());

    assertThat(paid).isTrue();
    assertThat(subscriptionStatus(ready)).isEqualTo("ACTIVE");
    context(ready.owner()).andExpect(jsonPath("$.accessCondition").value("ACTIVE"));
  }

  @Test
  void 다시_결제하는_동안에는_까닭을_말하지_않는다() throws Exception {
    Ready ready = returning();
    paymentGateway.delayCharges(5_000);
    CompletableFuture<Void> paying =
        CompletableFuture.runAsync(() -> payments.retryPayment(ready.owner().principal()));
    try {
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (paymentGateway.charges().isEmpty() && !paying.isDone()) {
        assertThat(System.nanoTime()).isLessThan(deadline);
        Thread.sleep(20);
      }

      context(ready.owner())
          .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
          .andExpect(jsonPath("$.overdueReason").doesNotExist());
      assertThat(paying).isNotDone();
    } finally {
      paying.join();
    }
    context(ready.owner()).andExpect(jsonPath("$.accessCondition").value("ACTIVE"));
  }

  @Test
  void 구독과_상관없는_일회성_청구서는_까닭에_섞이지_않는다() throws Exception {
    Ready ready = returning();
    for (String status : List.of("VERIFYING", "UNBILLED")) {
      jdbcTemplate.update(
          "INSERT INTO billing_invoice (office_id, invoice_kind, billing_period_end, amount,"
              + " member_count_snapshot, unit_price_snapshot, vat_included_amount, price_version,"
              + " consent_amount_limit, consented_at, status, due_at, supply_amount, vat_amount,"
              + " vat_rate_bp_snapshot) VALUES (?, 'ONE_TIME', now(), 110000, 1, 110000, 110000,"
              + " '2026-12-STD', 110000, now(), ?, now() - interval '1 day', 100000, 10000, 1000)",
          ready.owner().office().getId(),
          status);
    }

    context(ready.owner()).andExpect(jsonPath("$.overdueReason").value("SUBSCRIPTION_ENDED"));
  }

  @Test
  void 이미_열린_거래_안에서는_까닭을_조회하지_않고_거래에_흔적을_남기지_않는다() {
    Ready ready = returning();

    transactionTemplate.executeWithoutResult(
        tx -> {
          String before = jdbcTemplate.queryForObject("SHOW statement_timeout", String.class);
          AccessJudgement judgement = access.judge(ready.owner().user().getId());

          assertThat(judgement.accessCondition()).isEqualTo(AccessCondition.PAYMENT_OVERDUE);
          assertThat(judgement.returnPeriodEndsAt()).isNotNull();
          assertThat(judgement.overdueReason()).isNull();
          assertThat(jdbcTemplate.queryForObject("SHOW statement_timeout", String.class))
              .isEqualTo(before);
        });

    verify(queries, never()).overdueState(anyLong(), any());
    assertThat(access.judge(ready.owner().user().getId()).overdueReason())
        .isEqualTo(AccessJudgement.OverdueReason.SUBSCRIPTION_ENDED);
  }

  @Test
  void 까닭을_말하지_않는_조건은_결제_보류_판정과_같다() {
    Ready ready = returning();
    long invoiceId = invoiceWithAttempt(ready, 0);
    List<String> differences = new ArrayList<>();
    for (String invoice : List.of("FAILED", "CANCELLED", "PAID", "UNBILLED")) {
      for (String attempt :
          List.of(
              "VERIFYING:",
              "PROCESSING:",
              "SUCCESS:",
              "FAILED:",
              "FAILED:NOT_FOUND",
              "FAILED:REJECT_CARD_COMPANY",
              "FAILED:" + FailureCategories.RELEASED_BY_OPERATOR)) {
        for (String entry : List.of("", "PG_ONLY", "PG_ONLY resolved", "VERIFYING", "MATCHED")) {
          arrange(invoiceId, invoice, attempt, entry);
          boolean held = heldOrders.onSubscription(ready.subscriptionId());
          String state = queries.overdueState(ready.owner().office().getId(), Instant.now());
          if (held != "UNDETERMINED".equals(state)) {
            differences.add(invoice + " " + attempt + " " + entry + " " + held + " " + state);
          }
        }
      }
    }
    assertThat(differences).isEmpty();
  }

  private void arrange(long invoiceId, String invoice, String attempt, String entry) {
    String result = attempt.substring(0, attempt.indexOf(':'));
    String reason = attempt.substring(attempt.indexOf(':') + 1);
    jdbcTemplate.update("UPDATE billing_invoice SET status = ? WHERE id = ?", invoice, invoiceId);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET result = ?, failure_reason = ?, failure_category = ?"
            + " WHERE invoice_id = ?",
        result,
        reason.isEmpty() ? null : reason,
        "FAILED".equals(result) ? "OTHER" : null,
        invoiceId);
    jdbcTemplate.update("DELETE FROM billing_reconciliation_entry");
    if (!entry.isEmpty()) {
      jdbcTemplate.update(
          "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
              + " invoice_id, status, resolved_at, difference_reason, resolution_evidence)"
              + " SELECT current_date, 'PG_QUERY', pg_order_id, invoice_id, ?,"
              + " CASE WHEN ? THEN now() END, 'x', 'y'"
              + " FROM billing_charge_attempt WHERE invoice_id = ?",
          entry.split(" ")[0],
          entry.endsWith("resolved"),
          invoiceId);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 청구서와_대사_이력이_수십만_건이어도_그_구독의_행만_읽는다(boolean declined) throws Exception {
    Ready ready = returning();
    int own = 24;
    long last = 0;
    for (int month = 0; month < own; month++) {
      last = invoiceWithAttempt(ready, month);
    }
    if (declined) {
      arrange(last, "FAILED", "FAILED:REJECT_CARD_COMPANY", "");
    }
    addOtherOffices(last, 200_000);

    JsonNode plan = overdueStatePlan(ready);

    assertThat(queries.overdueState(ready.owner().office().getId(), Instant.now()))
        .isEqualTo(declined ? "UNPAID" : "ENDED");
    List<JsonNode> scans = new ArrayList<>();
    collectScans(plan.path("Plan"), scans);
    for (String table : List.of("billing_invoice", "billing_charge_attempt")) {
      List<JsonNode> used =
          scans.stream().filter(s -> table.equals(s.path("Relation Name").asString(""))).toList();
      assertThat(used).as(plan.toString()).isNotEmpty();
      assertThat(used)
          .as(plan.toString())
          .allSatisfy(
              scan -> {
                assertThat(scan.path("Node Type").asString("")).isNotEqualTo("Seq Scan");
                assertThat(rowsRead(scan)).isLessThanOrEqualTo(own);
              });
    }
    List<JsonNode> entries =
        scans.stream()
            .filter(
                s -> "billing_reconciliation_entry".equals(s.path("Relation Name").asString("")))
            .toList();
    if (declined) {
      assertThat(entries).as(plan.toString()).hasSize(1);
      assertThat(entries.getFirst().path("Actual Loops").asInt(0)).isEqualTo(1);
    } else {
      assertThat(entries).as(plan.toString()).isEmpty();
    }
    assertThat(plan.path("Execution Time").asDouble(-1)).isBetween(0.0, 1_000.0);
  }

  private JsonNode overdueStatePlan(Ready ready) {
    return transactionTemplate.execute(
        tx -> {
          jdbcTemplate.execute("SET LOCAL max_parallel_workers_per_gather = 0");
          String json =
              jdbcClient
                  .sql(
                      "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) "
                          + BillingQueryRepository.OVERDUE_STATE)
                  .param("officeId", ready.owner().office().getId())
                  .param("now", Timestamp.from(Instant.now()))
                  .param("closed", FailureCategories.confirmedDeclineCodes())
                  .query((row, n) -> row.getString(1))
                  .single();
          return new ObjectMapper().readTree(json).get(0);
        });
  }

  private static void collectScans(JsonNode node, List<JsonNode> scans) {
    if (node.has("Relation Name") && node.path("Actual Loops").asInt(0) > 0) {
      scans.add(node);
    }
    node.path("Plans").forEach(child -> collectScans(child, scans));
  }

  private static double rowsRead(JsonNode scan) {
    return (scan.path("Actual Rows").asDouble(0)
            + scan.path("Rows Removed by Filter").asDouble(0)
            + scan.path("Rows Removed by Index Recheck").asDouble(0))
        * scan.path("Actual Loops").asDouble(0);
  }

  private long invoiceWithAttempt(Ready ready, int month) {
    Instant start = daysFromNow(-30L * (month + 2));
    long invoiceId =
        fixtures
            .invoice(ready.owner().office().getId(), ready.subscriptionId(), ready.consentId())
            .period(start, start.plus(Duration.ofDays(30)))
            .insert();
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_order_id, idempotency_key, resolved_at)"
            + " VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, 'SUCCESS', ?, ?,"
            + " now())",
        invoiceId,
        "ORDER-OWN-" + invoiceId,
        UUID.randomUUID().toString());
    return invoiceId;
  }

  private void addOtherOffices(long sample, int rows) {
    transactionTemplate.executeWithoutResult(
        tx -> {
          jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
          jdbcTemplate.update(
              "INSERT INTO billing_invoice SELECT r.* FROM billing_invoice i"
                  + " CROSS JOIN generate_series(1, ?) g CROSS JOIN LATERAL"
                  + " jsonb_populate_record(NULL::billing_invoice, to_jsonb(i)"
                  + " || jsonb_build_object('id', 1000000 + g, 'status', 'PAID',"
                  + " 'office_id', 1000000 + g / 24, 'subscription_id', 1000000 + g / 24,"
                  + " 'billing_period_start', i.billing_period_start - g % 24 * interval '30 days'))"
                  + " r WHERE i.id = ?",
              rows, sample);
          jdbcTemplate.update(
              "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id,"
                  + " pg_credential_ref, invoice_id, attempt_no, result, pg_order_id,"
                  + " idempotency_key, resolved_at) SELECT 'TEST', 'sairo-stub',"
                  + " 'sairo-stub-credential', 1000000 + g, 1, 'SUCCESS', 'ORDER-OTHER-' || g,"
                  + " gen_random_uuid()::text, now() FROM generate_series(1, ?) g",
              rows);
          jdbcTemplate.update(
              "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
                  + " invoice_id, office_id, internal_amount, pg_amount, status)"
                  + " SELECT current_date - g % 700, 'PG_QUERY', 'ORDER-OTHER-' || (g + 1) / 2,"
                  + " 1000000 + (g + 1) / 2, 1000000 + g / 48, 39900, 39900, 'MATCHED'"
                  + " FROM generate_series(1, ?) g",
              rows * 2);
        });
    jdbcTemplate.execute(
        "ANALYZE billing_invoice, billing_charge_attempt, billing_reconciliation_entry,"
            + " subscription");
  }

  private void assertAccessWithoutReason(Ready ready, Cookie cookie) {
    try {
      mockMvc
          .perform(get("/api/auth/context").cookie(cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.accessCondition").value("PAYMENT_OVERDUE"))
          .andExpect(jsonPath("$.returnPeriodEndsAt").isNotEmpty())
          .andExpect(jsonPath("$.overdueReason").doesNotExist());
      AccessJudgement judgement = access.judge(ready.owner().user().getId());
      assertThat(judgement.accessCondition()).isEqualTo(AccessCondition.PAYMENT_OVERDUE);
      assertThat(judgement.overdueReason()).isNull();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private Ready returning() {
    return ready(seed -> seed.status("ENDED").endedAt(daysFromNow(-2)), true, true);
  }

  private ResultActions context(TestData.Staff staff) throws Exception {
    return mockMvc
        .perform(get("/api/auth/context").cookie(cookieOf(staff)))
        .andExpect(status().isOk());
  }

  private Ready renewalDue(boolean consent) {
    return ready(
        seed -> seed.status("ACTIVE").period(daysFromNow(-41), daysFromNow(-11)), consent, true);
  }

  private Ready trialDue() {
    long event =
        fixtures.trialEvent(
            "GENERAL", "DURATION", daysFromNow(-90), daysFromNow(30), null, "ACTIVE");
    return ready(
        seed -> seed.status("TRIAL").trial(event, daysFromNow(-61), daysFromNow(-1)), true, true);
  }

  private String subscriptionStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM subscription WHERE id = ?", String.class, ready.subscriptionId());
  }

  private String invoiceStatus(Ready ready) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE subscription_id = ?",
        String.class,
        ready.subscriptionId());
  }
}
