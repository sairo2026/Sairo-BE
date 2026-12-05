package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.RefundProcessingService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.port.PaymentGateway.CancelCommand;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 같은 청구서의 부분 환불 여러 건이 PG 취소 결과를 모르는 상태가 될 때, PG 결제 조회의 취소 내역을 환불별로 가려 확정하고 다른 환불의 취소액을 가져가지 않는지 본다.
 * 취소 사유 문구는 서비스가 보내는 형식을 그대로 적는다.
 */
@IntegrationTest
class RefundVerificationAttributionIntegrationTest extends OpsConsoleTestBase {

  private static final String REFUNDS = "/api/ops/refund-requests";
  private static final String ORDER = "ORDER-V1";
  private static final String PAYMENT_KEY = "paykey-" + ORDER;

  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private RefundProcessingService refundProcessing;

  private BillingFixtures fixtures;
  private TestData.Staff owner;
  private Cookie billingSession;
  private Cookie billing2Session;
  private long subscriptionId;
  private long consentId;

  @BeforeEach
  void setUp() {
    paymentGateway.reset();
    fixtures = new BillingFixtures(jdbcTemplate);
    billingSession = sessionOf(operator("박결제", OperatorRole.BILLING));
    billing2Session = sessionOf(operator("이결제", OperatorRole.BILLING));
    owner = staff(OfficeMembershipRole.OWNER);
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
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
  }

  @Test
  void 부분_환불_두_건의_응답이_모두_유실돼도_뒤_건은_앞_건_확정_전까지_보내지_않고_두_건_모두_PG_취소와_같게_완료된다() throws Exception {
    long invoiceId = paidInvoice(30_000);
    long first = refund(invoiceId, 1L);
    long second = refund(invoiceId, 2L);
    approve(first, 3_000);
    approve(second, 5_000);
    stepUp(billingSession);

    paymentGateway.loseNextCancelResponse();
    execute(first).andExpect(jsonPath("$.status").value("VERIFYING"));

    // 앞 건의 결과를 모르는 동안 뒤 건은 PG에 취소를 보내지 않는다.
    execute(second)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("REFUND_VERIFICATION_PENDING"));
    assertThat(paymentGateway.cancels()).hasSize(1);
    assertThat(refundStatus(second)).isEqualTo("APPROVED");

    execute(first).andExpect(jsonPath("$.status").value("COMPLETED"));
    paymentGateway.loseNextCancelResponse();
    execute(second).andExpect(jsonPath("$.status").value("VERIFYING"));
    execute(second).andExpect(jsonPath("$.status").value("COMPLETED"));

    assertThat(paymentGateway.cancels()).hasSize(2);
    assertThat(paymentGateway.cancels().get(0).reason()).contains("[환불 R" + first + "-");
    assertThat(paymentGateway.cancels().get(1).reason()).contains("[환불 R" + second + "-");
    assertThat(completedSum(invoiceId)).isEqualTo(8_000L).isEqualTo(pgCancelled());
    assertThat(pgRefundId(first)).isNotEqualTo(pgRefundId(second));
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PARTIALLY_REFUNDED");
  }

  @Test
  void 이미_둘_다_확인_중인_부분_환불은_취소_사유의_환불_참조로_각자의_PG_취소에_맞춰_완료된다() {
    long invoiceId = paidInvoice(30_000);
    String firstKey = UUID.randomUUID().toString();
    String secondKey = UUID.randomUUID().toString();
    long first = unsettledRefund(invoiceId, 1L, "VERIFYING", 3_000, firstKey, Instant.now());
    long second = unsettledRefund(invoiceId, 2L, "VERIFYING", 5_000, secondKey, Instant.now());
    pgCancel(3_000, reasonOf(first, firstKey), firstKey);
    pgCancel(5_000, reasonOf(second, secondKey), secondKey);

    assertThat(refundProcessing.confirmAllVerifying()).isEqualTo(2);

    assertThat(refundStatus(first)).isEqualTo("COMPLETED");
    assertThat(refundStatus(second)).isEqualTo("COMPLETED");
    var cancels = paymentGateway.lookup(ORDER).cancels();
    assertThat(pgRefundId(first)).isEqualTo(cancels.get(0).transactionKey());
    assertThat(pgRefundId(second)).isEqualTo(cancels.get(1).transactionKey());
    assertThat(completedSum(invoiceId)).isEqualTo(8_000L).isEqualTo(pgCancelled());
  }

  @Test
  void 확인_중_환불은_같은_청구서의_처리_중인_다른_환불의_PG_취소액을_가져가지_않는다() {
    long invoiceId = paidInvoice(10_000);
    // A: 취소 요청이 PG에 닿지 않았다. 요청 뒤 11분이 지났다.
    String keyA = UUID.randomUUID().toString();
    long refundA =
        unsettledRefund(
            invoiceId, 1L, "VERIFYING", 5_000, keyA, Instant.now().minus(Duration.ofMinutes(11)));
    // B: PG 취소는 끝났지만 결과를 반영하기 전이다.
    String keyB = UUID.randomUUID().toString();
    long refundB = unsettledRefund(invoiceId, 2L, "PROCESSING", 5_000, keyB, Instant.now());
    pgCancel(5_000, reasonOf(refundB, keyB), keyB);

    // 조회가 취소 사유를 돌려주므로 A의 참조가 없는 것은 A의 취소가 PG에 닿지 않았다는 뜻이다. B의 취소액은 가져가지 않는다.
    refundProcessing.confirmVerifying(refundA);
    assertThat(refundStatus(refundA)).isEqualTo("FAILED");

    refundProcessing.execute(refundB, 999_999L);
    assertThat(refundStatus(refundB)).isEqualTo("COMPLETED");
    assertThat(completedSum(invoiceId)).isEqualTo(5_000L).isEqualTo(pgCancelled());
  }

  @Test
  void 조회가_취소_사유를_돌려주지_않아_가릴_수_없으면_자동으로_완료하지_않고_운영자가_한_건씩_수동_완료로_닫는다() throws Exception {
    long invoiceId = paidInvoice(30_000);
    String firstKey = UUID.randomUUID().toString();
    String secondKey = UUID.randomUUID().toString();
    long first = unsettledRefund(invoiceId, 1L, "VERIFYING", 3_000, firstKey, Instant.now());
    long second = unsettledRefund(invoiceId, 2L, "VERIFYING", 5_000, secondKey, Instant.now());
    // 조회 결과에 취소 사유가 없는 경우다.
    pgCancel(3_000, null, firstKey);
    pgCancel(5_000, null, secondKey);

    assertThat(refundProcessing.confirmAllVerifying()).isZero();
    assertThat(refundStatus(first)).isEqualTo("VERIFYING");
    assertThat(refundStatus(second)).isEqualTo("VERIFYING");

    stepUp(billing2Session);
    post(
            REFUNDS + "/" + first + "/resolve-manually",
            "{\"reference\":\"stub-cancel-1\",\"reason\":\"PG 취소 내역 3,000원 확인\","
                + "\"pgCancelConfirmed\":true}",
            billing2Session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT detail FROM ops_audit_log WHERE action_type = 'REFUND_RESOLVED_MANUALLY'"
                    + " AND target_id = ?",
                String.class,
                first))
        .contains("VERIFYING -> COMPLETED");

    // 사유가 없는 조회로는 남은 취소액이 어느 환불의 것인지 가릴 수 없으므로 하나만 남아도 자동으로 완료하지 않는다.
    assertThat(refundProcessing.confirmAllVerifying()).isZero();
    assertThat(refundStatus(second)).isEqualTo("VERIFYING");
    post(
            REFUNDS + "/" + second + "/resolve-manually",
            "{\"reference\":\"stub-cancel-2\",\"reason\":\"PG 취소 내역 5,000원 확인\","
                + "\"pgCancelConfirmed\":true}",
            billing2Session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(completedSum(invoiceId)).isEqualTo(8_000L).isEqualTo(pgCancelled());
    assertThat(paymentGateway.cancels()).hasSize(2);
  }

  @Test
  void 조회가_취소_사유를_돌려주지_않으면_참조_없는_다른_취소액을_하나_남은_확인_중_환불이_가져가지_않는다() {
    long invoiceId = paidInvoice(10_000);
    // 운영자가 PG 관리자 화면에서 직접 한 취소다. 조회는 취소 사유를 돌려주지 않는다.
    pgCancel(5_000, null, UUID.randomUUID().toString());
    String key = UUID.randomUUID().toString();
    long pending =
        unsettledRefund(
            invoiceId, 2L, "VERIFYING", 5_000, key, Instant.now().minus(Duration.ofMinutes(11)));

    refundProcessing.confirmVerifying(pending);

    assertThat(refundStatus(pending)).isEqualTo("VERIFYING");
    assertThat(completedSum(invoiceId)).isZero();
  }

  @Test
  void 조회가_취소_사유를_돌려주면_참조_없는_다른_취소액을_PG에_닿지_않은_환불이_가져가지_않고_실패로_닫힌다() {
    long invoiceId = paidInvoice(10_000);
    // 운영자가 PG 관리자 화면에서 직접 한 취소다. 어느 환불의 참조도 없다.
    pgCancel(5_000, "관리자 화면 직접 취소", UUID.randomUUID().toString());
    String key = UUID.randomUUID().toString();
    long pending =
        unsettledRefund(
            invoiceId, 2L, "VERIFYING", 5_000, key, Instant.now().minus(Duration.ofMinutes(11)));

    refundProcessing.confirmVerifying(pending);

    assertThat(refundStatus(pending)).isEqualTo("FAILED");
    assertThat(completedSum(invoiceId)).isZero();
    assertThat(paymentGateway.cancels()).hasSize(1);
  }

  @Test
  void 조회가_취소_사유를_돌려줘도_요청_뒤_10분_전에는_실패로_닫지_않는다() {
    long invoiceId = paidInvoice(10_000);
    pgCancel(3_000, "관리자 화면 직접 취소", UUID.randomUUID().toString());
    String key = UUID.randomUUID().toString();
    long pending = unsettledRefund(invoiceId, 2L, "VERIFYING", 5_000, key, Instant.now());

    refundProcessing.confirmVerifying(pending);

    assertThat(refundStatus(pending)).isEqualTo("VERIFYING");
  }

  @Test
  void 응답_없이_10분_넘게_멈춘_처리_중_환불은_확인_중으로_옮겨_PG_조회로_확정하고_취소를_다시_보내지_않는다() {
    long invoiceId = paidInvoice(20_000);
    String doneKey = UUID.randomUUID().toString();
    long reached =
        unsettledRefund(
            invoiceId,
            1L,
            "PROCESSING",
            3_000,
            doneKey,
            Instant.now().minus(Duration.ofMinutes(11)));
    pgCancel(3_000, reasonOf(reached, doneKey), doneKey);
    long notReached =
        unsettledRefund(
            invoiceId,
            2L,
            "PROCESSING",
            5_000,
            UUID.randomUUID().toString(),
            Instant.now().minus(Duration.ofMinutes(11)));
    long recent =
        unsettledRefund(
            invoiceId, 3L, "PROCESSING", 2_000, UUID.randomUUID().toString(), Instant.now());

    assertThat(refundProcessing.confirmAllVerifying()).isEqualTo(2);

    assertThat(refundStatus(reached)).isEqualTo("COMPLETED");
    assertThat(refundStatus(notReached)).isEqualTo("FAILED");
    assertThat(refundStatus(recent)).isEqualTo("PROCESSING");
    assertThat(paymentGateway.cancels()).hasSize(1);
    assertThat(completedSum(invoiceId)).isEqualTo(3_000L).isEqualTo(pgCancelled());
  }

  @Test
  void PG_취소를_보내는_동안에는_멈춘_처리_중_정리가_끼어들지_못해_취소는_한_번이고_환불은_완료된다() throws Exception {
    long invoiceId = paidInvoice(10_000);
    long refundId = approvedRefund(invoiceId, 1L, 5_000);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch moverStarted = new CountDownLatch(1);
    AtomicReference<Future<Integer>> mover = new AtomicReference<>();
    try {
      paymentGateway.beforeNextCancel(
          () -> {
            // 보내는 도중에 10분이 지난 것처럼 만들고 정리 배치를 돌린다. 정리 배치는 청구서 잠금을 기다려야 한다.
            try {
              pool.submit(
                      () ->
                          jdbcTemplate.update(
                              "UPDATE refund_request SET pg_requested_at = now() - interval '11"
                                  + " minutes' WHERE id = ?",
                              refundId))
                  .get();
              mover.set(
                  pool.submit(
                      () -> {
                        moverStarted.countDown();
                        return refundProcessing.confirmAllVerifying();
                      }));
              moverStarted.await();
              Thread.sleep(1_000);
              assertThat(mover.get().isDone()).isFalse();
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          });

      refundProcessing.execute(refundId, 999_999L);
      mover.get().get();
    } finally {
      pool.shutdownNow();
    }

    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(paymentGateway.cancels()).hasSize(1);
    assertThat(completedSum(invoiceId)).isEqualTo(5_000L).isEqualTo(pgCancelled());
  }

  private long approvedRefund(long invoiceId, long eventId, long amount) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount) VALUES (?, ?, 'SERVICE_FAILURE',"
            + " 'SERVICE_INCIDENT', ?, 'APPROVED', ?) RETURNING id",
        Long.class,
        owner.office().getId(),
        invoiceId,
        eventId,
        amount);
  }

  private long paidInvoice(long amount) {
    Instant now = Instant.now();
    long invoiceId =
        fixtures
            .invoice(owner.office().getId(), subscriptionId, consentId)
            .amount(amount)
            .status("PAID")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_transaction_id, pg_order_id, idempotency_key,"
            + " resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1,"
            + " 'SUCCESS', ?, ?, ?, ?)",
        invoiceId,
        PAYMENT_KEY,
        ORDER,
        UUID.randomUUID().toString(),
        Timestamp.from(now));
    paymentGateway.recordApproval(ORDER, PAYMENT_KEY, amount);
    return invoiceId;
  }

  private long refund(long invoiceId, long eventId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status) VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', ?,"
            + " 'RECEIVED') RETURNING id",
        Long.class,
        owner.office().getId(),
        invoiceId,
        eventId);
  }

  private long unsettledRefund(
      long invoiceId, long eventId, String status, long amount, String key, Instant requestedAt) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount, pg_idempotency_key, pg_requested_at)"
            + " VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', ?, ?, ?, ?, ?) RETURNING id",
        Long.class,
        owner.office().getId(),
        invoiceId,
        eventId,
        status,
        amount,
        key,
        Timestamp.from(requestedAt));
  }

  /** 서비스가 PG에 보내는 취소 사유 형식이다. */
  private static String reasonOf(long refundId, String key) {
    return "사이로 구독 이용료 환불 [환불 R" + refundId + "-" + key.substring(0, 8) + "]";
  }

  private void pgCancel(long amount, String reason, String key) {
    paymentGateway.cancel(new CancelCommand(PAYMENT_KEY, reason, amount, key));
  }

  private void approve(long refundId, long amount) throws Exception {
    post(
            REFUNDS + "/" + refundId + "/review",
            "{\"decision\":\"APPROVE\",\"amount\":" + amount + "}",
            billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.refundAmount").value(amount));
  }

  private org.springframework.test.web.servlet.ResultActions execute(long refundId)
      throws Exception {
    return post(REFUNDS + "/" + refundId + "/execute", "", billingSession);
  }

  private String refundStatus(long refundId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM refund_request WHERE id = ?", String.class, refundId);
  }

  private String pgRefundId(long refundId) {
    return jdbcTemplate.queryForObject(
        "SELECT pg_refund_id FROM refund_request WHERE id = ?", String.class, refundId);
  }

  private String invoiceStatus(long invoiceId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId);
  }

  private long completedSum(long invoiceId) {
    return count(
        "SELECT coalesce(sum(refund_amount), 0) FROM refund_request WHERE invoice_id = ? AND"
            + " status = 'COMPLETED'",
        invoiceId);
  }

  private long pgCancelled() {
    return paymentGateway.lookup(ORDER).cancelledAmount();
  }
}
