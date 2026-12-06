package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 실패한 환불을 다시 열거나 다시 보내기 전에 PG 결제 조회로 실제 취소 상태를 확인하는지 본다. 이 시험의 PG는 모의 결제대행사이며 실제 토스 시험이 아니다. 이전 시도의
 * 취소가 PG에 이미 반영됐거나 상태를 확정할 수 없으면 새 취소를 보내지 않아야 한다.
 */
@IntegrationTest
class RefundPgCheckIntegrationTest extends OpsConsoleTestBase {

  private static final String REFUNDS = "/api/ops/refund-requests";
  private static final String ORDER = "ORDER-PGCHECK";
  private static final String PAYMENT_KEY = "paykey-" + ORDER;
  private static final String PREVIOUS_KEY = "12345678-aaaa-4bbb-8ccc-1234567890ab";
  private static final String REOPEN_BODY =
      "{\"reason\":\"PG 관리자 화면에서 미취소 확인\",\"pgStateConfirmed\":true}";

  @Autowired private StubPaymentGateway paymentGateway;

  private BillingFixtures fixtures;
  private TestData.Staff owner;
  private Cookie billingSession;
  private Operator billing;
  private long subscriptionId;
  private long consentId;
  private long eventSequence;

  @BeforeEach
  void setUp() {
    paymentGateway.reset();
    fixtures = new BillingFixtures(jdbcTemplate);
    billing = operator("박결제", OperatorRole.BILLING);
    billingSession = sessionOf(billing);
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
  void 이전_시도의_취소가_PG에_이미_있으면_다시_열지_않고_완료로_닫으며_취소를_새로_보내지_않는다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    cancelAtPg(refundId, 5_000);
    int cancels = paymentGateway.cancels().size();
    stepUp(billingSession);

    post(REFUNDS + "/" + refundId + "/reopen", REOPEN_BODY, billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));

    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(auditCount("REFUND_REOPEN_PG_COMPLETED")).isEqualTo(1);
    assertThat(auditCount("REFUND_REOPENED")).isZero();
  }

  @Test
  void 이전_시도의_취소가_금액이_다르게_반영돼_있으면_다시_열기가_막힌다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    cancelAtPg(refundId, 2_000);
    stepUp(billingSession);

    assertBlocked(refundId, "AMOUNT_MISMATCH");
  }

  @Test
  void 환불_참조가_없는_PG_취소가_있으면_다른_취소로_보고_다시_열기가_막힌다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    paymentGateway.cancel(
        new CancelCommand(PAYMENT_KEY, "관리자 화면에서 직접 취소", 1_000L, UUID.randomUUID().toString()));
    stepUp(billingSession);

    assertBlocked(refundId, "UNATTRIBUTED");
  }

  @Test
  void PG가_주문을_모르거나_조회로_금액을_알_수_없으면_다시_열기가_막힌다() throws Exception {
    long invoiceId = paidInvoice(30_000, false);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);

    assertBlocked(refundId, "UNCONFIRMED");
  }

  @Test
  void PG_승인액에서_남은_금액이_환불_금액보다_작으면_다시_열기가_막힌다() throws Exception {
    long invoiceId = paidInvoice(30_000, false);
    paymentGateway.recordApproval(ORDER, PAYMENT_KEY, 3_000);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);

    assertBlocked(refundId, "INSUFFICIENT_PG_BALANCE");
  }

  @Test
  void 같은_청구서에_확인_중_환불이_있으면_다시_열기가_막힌다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    jdbcTemplate.update(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount, pg_idempotency_key, pg_requested_at)"
            + " VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', ?, 'VERIFYING', 1000, ?, ?)",
        owner.office().getId(),
        invoiceId,
        ++eventSequence,
        UUID.randomUUID().toString(),
        Timestamp.from(Instant.now()));
    stepUp(billingSession);

    assertBlocked(refundId, "OTHER_UNSETTLED");
  }

  @Test
  void 깨끗한_상태면_다시_열고_이후_PG에서_누가_직접_취소했으면_다시_보내지_않는다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);
    post(REFUNDS + "/" + refundId + "/reopen", REOPEN_BODY, billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(auditCount("REFUND_REOPENED")).isEqualTo(1);

    paymentGateway.cancel(
        new CancelCommand(PAYMENT_KEY, "관리자 화면에서 직접 취소", 5_000L, UUID.randomUUID().toString()));
    int cancels = paymentGateway.cancels().size();

    post(REFUNDS + "/" + refundId + "/execute", "", billingSession)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("REFUND_VERIFICATION_PENDING"))
        .andExpect(jsonPath("$.pgCheck").value("UNATTRIBUTED"));
    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(refundStatus(refundId)).isEqualTo("APPROVED");
    assertThat(auditCount("REFUND_EXECUTE_BLOCKED")).isEqualTo(1);
    assertThat(auditDetail("REFUND_EXECUTE_BLOCKED"))
        .contains("새 취소를 보내지 않음")
        .doesNotContain("다시 열지 않음");
  }

  @Test
  void 다시_열린_뒤_PG에_이_환불의_취소가_이미_반영됐으면_실행은_완료로_닫고_다시_보내지_않는다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);
    post(REFUNDS + "/" + refundId + "/reopen", REOPEN_BODY, billingSession)
        .andExpect(status().isOk());
    cancelAtPg(refundId, 5_000);
    int cancels = paymentGateway.cancels().size();

    post(REFUNDS + "/" + refundId + "/execute", "", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));

    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(auditCount("REFUND_EXECUTE_PG_COMPLETED")).isEqualTo(1);
    assertThat(auditDetail("REFUND_EXECUTE_PG_COMPLETED"))
        .contains("APPROVED -> COMPLETED")
        .doesNotContain("FAILED -> COMPLETED");
  }

  @Test
  void 출처를_확인할_수_없는_결제의_환불은_취소를_보내지_않고_오류_응답에_결제대행_경로를_싣지_않는다() throws Exception {
    long invoiceId = paidInvoice(30_000, true, false);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);
    post(REFUNDS + "/" + refundId + "/reopen", REOPEN_BODY, billingSession)
        .andExpect(status().isOk());
    int cancels = paymentGateway.cancels().size();

    post(REFUNDS + "/" + refundId + "/execute", "", billingSession)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("REFUND_VERIFICATION_PENDING"))
        .andExpect(jsonPath("$.pgRoute").doesNotExist())
        .andExpect(content().string(not(containsString("LEGACY_UNVERIFIED"))));

    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(refundStatus(refundId)).isEqualTo("APPROVED");
  }

  @Test
  void 막힌_뒤에도_환불은_FAILED로_남고_운영자가_직접_처리할_수_있다() throws Exception {
    long invoiceId = paidInvoice(30_000, false);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);

    assertBlocked(refundId, "UNCONFIRMED");
    assertThat(refundStatus(refundId)).isEqualTo("FAILED");
  }

  private void assertBlocked(long refundId, String decision) throws Exception {
    post(REFUNDS + "/" + refundId + "/reopen", REOPEN_BODY, billingSession)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("REFUND_VERIFICATION_PENDING"))
        .andExpect(jsonPath("$.pgCheck").value(decision));
    assertThat(refundStatus(refundId)).isEqualTo("FAILED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_idempotency_key FROM refund_request WHERE id = ?",
                String.class,
                refundId))
        .isEqualTo(PREVIOUS_KEY);
    assertThat(auditCount("REFUND_REOPEN_BLOCKED")).isEqualTo(1);
    assertThat(auditCount("REFUND_REOPENED")).isZero();
  }

  private long paidInvoice(long amount, boolean recordApproval) {
    return paidInvoice(amount, recordApproval, true);
  }

  private long paidInvoice(long amount, boolean recordApproval, boolean knownProvenance) {
    Instant now = Instant.now();
    long invoiceId =
        fixtures
            .invoice(owner.office().getId(), subscriptionId, consentId)
            .amount(amount)
            .status("PAID")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    jdbcTemplate.update(
        knownProvenance
            ? "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id,"
                + " pg_credential_ref, invoice_id, attempt_no, result, pg_transaction_id,"
                + " pg_order_id, idempotency_key, resolved_at) VALUES ('TEST', 'sairo-stub',"
                + " 'sairo-stub-credential', ?, 1, 'SUCCESS', ?, ?, ?, ?)"
            : "INSERT INTO billing_charge_attempt (invoice_id, attempt_no, result,"
                + " pg_transaction_id, pg_order_id, idempotency_key, resolved_at)"
                + " VALUES (?, 1, 'SUCCESS', ?, ?, ?, ?)",
        invoiceId,
        PAYMENT_KEY,
        ORDER,
        UUID.randomUUID().toString(),
        Timestamp.from(now));
    if (recordApproval) {
      paymentGateway.recordApproval(ORDER, PAYMENT_KEY, amount);
    }
    return invoiceId;
  }

  private long failedRefund(long invoiceId, long amount) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount, pg_idempotency_key, pg_requested_at,"
            + " failure_reason, resolved_at) VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT',"
            + " ?, 'FAILED', ?, ?, ?, '결제대행사가 취소를 거절했습니다. 코드 STUB', ?) RETURNING id",
        Long.class,
        owner.office().getId(),
        invoiceId,
        ++eventSequence,
        amount,
        PREVIOUS_KEY,
        Timestamp.from(Instant.now().minusSeconds(3_600)),
        Timestamp.from(Instant.now().minusSeconds(3_000)));
  }

  /** 이전 시도에서 서비스가 보낸 형식의 취소 사유로 PG에 취소가 반영된 상태를 만든다. */
  private void cancelAtPg(long refundId, long amount) {
    paymentGateway.cancel(
        new CancelCommand(
            PAYMENT_KEY,
            RefundProcessingService.cancelReason(refundId, PREVIOUS_KEY),
            amount,
            UUID.randomUUID().toString()));
  }

  private String refundStatus(long refundId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM refund_request WHERE id = ?", String.class, refundId);
  }

  @Test
  void 다시_열린_환불을_실행할_때_같은_청구서의_다른_환불이_처리_중이면_PG_조회_없이_막고_감사를_남긴다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId = failedRefund(invoiceId, 5_000);
    stepUp(billingSession);
    post(REFUNDS + "/" + refundId + "/reopen", REOPEN_BODY, billingSession)
        .andExpect(status().isOk());
    jdbcTemplate.update(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, refund_amount, pg_idempotency_key, pg_requested_at)"
            + " VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', ?, 'PROCESSING', 1000, ?, ?)",
        owner.office().getId(),
        invoiceId,
        ++eventSequence,
        UUID.randomUUID().toString(),
        Timestamp.from(Instant.now()));
    int cancels = paymentGateway.cancels().size();

    post(REFUNDS + "/" + refundId + "/execute", "", billingSession)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("REFUND_VERIFICATION_PENDING"))
        .andExpect(jsonPath("$.pgCheck").value("OTHER_UNSETTLED"));

    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(refundStatus(refundId)).isEqualTo("APPROVED");
    assertThat(auditCount("REFUND_EXECUTE_BLOCKED")).isEqualTo(1);
  }

  @Test
  void 정책_외_보상을_승인한_운영자가_다시_열린_환불을_실행하면_PG_조회_전에_자기_승인으로_막는다() throws Exception {
    long invoiceId = paidInvoice(30_000, true);
    long refundId =
        jdbcTemplate.queryForObject(
            "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
                + " reason_event_id, status, refund_amount, pg_requested_at,"
                + " reviewed_by_operator_id, reviewed_at) VALUES (?, ?, 'POLICY_COMPENSATION',"
                + " 'POLICY_COMPENSATION', ?, 'APPROVED', 5000, ?, ?, now()) RETURNING id",
            Long.class,
            owner.office().getId(),
            invoiceId,
            ++eventSequence,
            Timestamp.from(Instant.now().minusSeconds(3_600)),
            billing.id());
    cancelAtPg(refundId, 5_000);
    int cancels = paymentGateway.cancels().size();
    stepUp(billingSession);

    post(REFUNDS + "/" + refundId + "/execute", "", billingSession)
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.code").value("SELF_APPROVAL_FORBIDDEN"));

    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(refundStatus(refundId)).isEqualTo("APPROVED");
    assertThat(auditCount("REFUND_EXECUTE_PG_COMPLETED")).isZero();
  }

  private String auditDetail(String actionType) {
    return jdbcTemplate.queryForObject(
        "SELECT detail FROM ops_audit_log WHERE action_type = ? ORDER BY id DESC LIMIT 1",
        String.class,
        actionType);
  }
}
