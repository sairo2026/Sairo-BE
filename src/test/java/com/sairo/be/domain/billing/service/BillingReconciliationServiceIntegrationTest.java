package com.sairo.be.domain.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.repository.OfficeMembershipRepository;
import com.sairo.be.domain.office.repository.OfficeRepository;
import com.sairo.be.global.port.PaymentGateway.CancelCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * PG 전일 거래자료 대사는 영업일마다 자동으로 도는 배치다. 거래자료 업로드나 수동 실행 API가 없으므로 배치 결과를 여기서 검증한다. 승인 대사 다섯 분류와 같은 영업일
 * 한 번 실행은 운영 콘솔 통합 시험과 시나리오 시험이 다루고, 이 시험은 환불 대사 분류와 전일 KST 영업일 경계를 다룬다.
 */
@IntegrationTest
class BillingReconciliationServiceIntegrationTest extends AuthIntegrationTestBase {

  private static final LocalDate BUSINESS_DATE = LocalDate.of(2027, 1, 5);
  // KST 2027-01-05 00:00:00 ~ 2027-01-06 00:00:00 (끝 제외)
  private static final Instant DAY_START = Instant.parse("2027-01-04T15:00:00Z");
  private static final Instant DAY_END = Instant.parse("2027-01-05T15:00:00Z");

  @Autowired private BillingReconciliationService reconciliationService;
  @Autowired private StubPaymentGateway gateway;
  @Autowired private OfficeRepository officeRepository;
  @Autowired private OfficeMembershipRepository officeMembershipRepository;

  private BillingFixtures fixtures;
  private TestData.Staff owner;
  private long subscriptionId;
  private long consentId;
  private int sequence;

  @BeforeEach
  void seed() {
    gateway.reset();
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
  }

  private long invoice(long amount) {
    sequence++;
    Instant start = Instant.parse("2026-06-01T00:00:00Z").plusSeconds(sequence);
    return fixtures
        .invoice(owner.office().getId(), subscriptionId, consentId)
        .amount(amount)
        .status("PAID")
        .period(start, start.plus(Duration.ofDays(30)))
        .insert();
  }

  private void attempt(long invoiceId, String result, String orderId, Instant resolvedAt) {
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_transaction_id, pg_order_id, idempotency_key,"
            + " resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, 1, ?, ?, ?,"
            + " ?, ?)",
        invoiceId,
        result,
        "paykey-" + orderId,
        orderId,
        UUID.randomUUID().toString(),
        Timestamp.from(resolvedAt));
  }

  private long completedRefund(long invoiceId, long amount, Instant resolvedAt) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, pg_idempotency_key, refund_amount, resolved_at) VALUES"
            + " (?, ?, 'INCORRECT_CHARGE', 'INVOICE', ?, 'COMPLETED', ?, ?, ?) RETURNING id",
        Long.class,
        owner.office().getId(),
        invoiceId,
        invoiceId,
        UUID.randomUUID().toString(),
        amount,
        Timestamp.from(resolvedAt));
  }

  private List<Map<String, Object>> entries(LocalDate date) {
    return jdbcTemplate.queryForList(
        "SELECT status, pg_order_id, internal_amount, pg_amount, refund_request_id, invoice_id"
            + " FROM billing_reconciliation_entry WHERE business_date = ? ORDER BY id",
        date);
  }

  private long count(String sql) {
    return jdbcTemplate.queryForObject(sql, Long.class);
  }

  @Test
  void 완료된_환불은_PG_취소_누계와_비교해_네_분류로_남기고_결제나_취소를_다시_보내지_않는다() {
    Instant paidOn = DAY_START.minus(Duration.ofDays(3));
    Instant refundedOn = DAY_START.plus(Duration.ofHours(10));

    long matchedInvoice = invoice(33_000);
    attempt(matchedInvoice, "SUCCESS", "ORDER-R1", paidOn);
    gateway.recordApproval("ORDER-R1", "pk-r1", 33_000);
    gateway.cancel(new CancelCommand("pk-r1", "환불", 5_000L, null));
    long matched = completedRefund(matchedInvoice, 5_000, refundedOn);

    long mismatchInvoice = invoice(33_000);
    attempt(mismatchInvoice, "SUCCESS", "ORDER-R2", paidOn);
    gateway.recordApproval("ORDER-R2", "pk-r2", 33_000);
    gateway.cancel(new CancelCommand("pk-r2", "환불", 3_000L, null));
    long mismatch = completedRefund(mismatchInvoice, 7_000, refundedOn);

    long internalOnlyInvoice = invoice(33_000);
    attempt(internalOnlyInvoice, "SUCCESS", "ORDER-R3", paidOn);
    long internalOnly = completedRefund(internalOnlyInvoice, 4_000, refundedOn);

    long verifyingInvoice = invoice(33_000);
    attempt(verifyingInvoice, "SUCCESS", "ORDER-R4", paidOn);
    gateway.resolve("ORDER-R4", PaymentStatus.VERIFYING);
    long verifying = completedRefund(verifyingInvoice, 2_000, refundedOn);

    // 영업일 밖에 완료된 환불은 이 영업일 대사에 들어가지 않는다.
    long outsideInvoice = invoice(33_000);
    attempt(outsideInvoice, "SUCCESS", "ORDER-R5", paidOn);
    completedRefund(outsideInvoice, 1_000, DAY_END);

    int cancelsBefore = gateway.cancels().size();
    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();
    assertThat(reconciliationService.run(BUSINESS_DATE)).isFalse();

    List<Map<String, Object>> rows = entries(BUSINESS_DATE);
    assertThat(rows).hasSize(4);
    assertThat(rows)
        .extracting(row -> row.get("refund_request_id"))
        .containsExactly(matched, mismatch, internalOnly, verifying);
    assertThat(rows)
        .extracting(row -> row.get("status"))
        .containsExactly("MATCHED", "AMOUNT_MISMATCH", "INTERNAL_ONLY", "VERIFYING");
    assertThat(rows.get(0).get("internal_amount")).isEqualTo(5_000L);
    assertThat(rows.get(0).get("pg_amount")).isEqualTo(5_000L);
    assertThat(rows.get(1).get("internal_amount")).isEqualTo(7_000L);
    assertThat(rows.get(1).get("pg_amount")).isEqualTo(3_000L);
    assertThat(rows.get(2).get("pg_amount")).isNull();
    assertThat(rows.get(3).get("pg_amount")).isNull();
    assertThat(count("SELECT count(*) FROM refund_request WHERE status = 'COMPLETED'"))
        .isEqualTo(5);
    assertThat(gateway.cancels()).hasSize(cancelsBefore);
    assertThat(gateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_charge_attempt")).isEqualTo(5);
  }

  @Test
  void 그날_승인된_결제가_PG에서_직접_취소됐으면_결제액이_같아도_차이로_남긴다() {
    long invoiceId = invoice(33_000);
    attempt(invoiceId, "SUCCESS", "ORDER-C1", DAY_START.plus(Duration.ofHours(2)));
    gateway.recordApproval("ORDER-C1", "pk-c1", 33_000);
    gateway.cancel(new CancelCommand("pk-c1", "PG 관리자 화면 취소", 33_000L, null));
    long partialInvoice = invoice(33_000);
    attempt(partialInvoice, "SUCCESS", "ORDER-C2", DAY_START.plus(Duration.ofHours(3)));
    gateway.recordApproval("ORDER-C2", "pk-c2", 33_000);
    gateway.cancel(new CancelCommand("pk-c2", "환불", 3_000L, null));
    completedRefund(partialInvoice, 3_000, DAY_START.plus(Duration.ofHours(4)));
    int cancelsBefore = gateway.cancels().size();

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    List<Map<String, Object>> charges =
        entries(BUSINESS_DATE).stream()
            .filter(row -> row.get("refund_request_id") == null)
            .toList();
    assertThat(charges)
        .extracting(row -> row.get("pg_order_id"), row -> row.get("status"))
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("ORDER-C1", "AMOUNT_MISMATCH"),
            org.assertj.core.groups.Tuple.tuple("ORDER-C2", "MATCHED"));
    assertThat(charges.get(0).get("internal_amount")).isEqualTo(33_000L);
    assertThat(charges.get(0).get("pg_amount")).isEqualTo(0L);
    assertThat(charges.get(1).get("internal_amount")).isEqualTo(30_000L);
    assertThat(charges.get(1).get("pg_amount")).isEqualTo(30_000L);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE id = "
                    + invoiceId
                    + " AND status = 'PAID'"))
        .isEqualTo(1);
    assertThat(gateway.cancels()).hasSize(cancelsBefore);
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void 지난_영업일에_대사한_결제가_나중에_PG에서_직접_취소되면_다음_대사에서_한_번만_차이로_남긴다() {
    long invoiceId = invoice(33_000);
    attempt(invoiceId, "SUCCESS", "ORDER-L1", DAY_START.minus(Duration.ofDays(3)));
    gateway.recordApproval("ORDER-L1", "pk-l1", 33_000);
    long untouched = invoice(33_000);
    attempt(untouched, "SUCCESS", "ORDER-L2", DAY_START.minus(Duration.ofDays(3)));
    gateway.recordApproval("ORDER-L2", "pk-l2", 33_000);
    long tooOld = invoice(33_000);
    attempt(tooOld, "SUCCESS", "ORDER-L3", DAY_START.minus(Duration.ofDays(40)));
    gateway.recordApproval("ORDER-L3", "pk-l3", 33_000);
    gateway.cancel(new CancelCommand("pk-l1", "PG 관리자 화면 취소", 33_000L, null));
    gateway.cancel(new CancelCommand("pk-l3", "PG 관리자 화면 취소", 33_000L, null));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();
    assertThat(reconciliationService.run(BUSINESS_DATE.plusDays(1))).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.get("pg_order_id")).isEqualTo("ORDER-L1");
              assertThat(row.get("status")).isEqualTo("AMOUNT_MISMATCH");
              assertThat(row.get("invoice_id")).isEqualTo(invoiceId);
              assertThat(row.get("internal_amount")).isEqualTo(33_000L);
              assertThat(row.get("pg_amount")).isEqualTo(0L);
            });
    assertThat(entries(BUSINESS_DATE.plusDays(1))).isEmpty();
  }

  private void unsettledRefund(long invoiceId, long eventId, String status, long amount) {
    jdbcTemplate.update(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status, pg_idempotency_key, refund_amount, pg_requested_at)"
            + " VALUES (?, ?, 'SERVICE_FAILURE', 'SERVICE_INCIDENT', ?, ?, ?, ?, now())",
        owner.office().getId(),
        invoiceId,
        eventId,
        status,
        UUID.randomUUID().toString(),
        amount);
  }

  @Test
  void PG_취소가_먼저_반영된_확인_중_환불은_대사에서_금액_차이가_아니라_확인_중으로_남는다() {
    // 그날 승인된 결제에 확인 중 환불의 취소가 PG에 먼저 반영됐다.
    long sameDay = invoice(33_000);
    attempt(sameDay, "SUCCESS", "ORDER-U1", DAY_START.plus(Duration.ofHours(2)));
    gateway.recordApproval("ORDER-U1", "pk-u1", 33_000);
    gateway.cancel(new CancelCommand("pk-u1", "환불", 5_000L, null));
    unsettledRefund(sameDay, 1L, "VERIFYING", 5_000);

    // 지난 영업일 결제에 처리 중 환불의 취소가 PG에 먼저 반영됐다. 다시 조회해도 밖에서 취소된 것으로 보지 않는다.
    long earlier = invoice(33_000);
    attempt(earlier, "SUCCESS", "ORDER-U2", DAY_START.minus(Duration.ofDays(3)));
    gateway.recordApproval("ORDER-U2", "pk-u2", 33_000);
    gateway.cancel(new CancelCommand("pk-u2", "환불", 4_000L, null));
    unsettledRefund(earlier, 1L, "PROCESSING", 4_000);

    // 그날 완료된 환불이 있는 청구서에 확인 중 환불의 취소도 PG에 먼저 반영됐다.
    long refunded = invoice(33_000);
    attempt(refunded, "SUCCESS", "ORDER-U3", DAY_START.minus(Duration.ofDays(3)));
    gateway.recordApproval("ORDER-U3", "pk-u3", 33_000);
    gateway.cancel(new CancelCommand("pk-u3", "환불", 2_000L, null));
    gateway.cancel(new CancelCommand("pk-u3", "환불", 1_000L, null));
    long completed = completedRefund(refunded, 2_000, DAY_START.plus(Duration.ofHours(5)));
    unsettledRefund(refunded, 1L, "VERIFYING", 1_000);

    // 확인 중 환불 금액보다 PG 취소가 더 크면 그대로 차이다.
    long exceeded = invoice(33_000);
    attempt(exceeded, "SUCCESS", "ORDER-U4", DAY_START.plus(Duration.ofHours(3)));
    gateway.recordApproval("ORDER-U4", "pk-u4", 33_000);
    gateway.cancel(new CancelCommand("pk-u4", "PG 관리자 화면 취소", 9_000L, null));
    unsettledRefund(exceeded, 1L, "VERIFYING", 5_000);

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    List<Map<String, Object>> rows = entries(BUSINESS_DATE);
    assertThat(rows)
        .extracting(
            row -> row.get("pg_order_id"),
            row -> row.get("refund_request_id"),
            row -> row.get("status"))
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("ORDER-U1", null, "VERIFYING"),
            org.assertj.core.groups.Tuple.tuple("ORDER-U4", null, "AMOUNT_MISMATCH"),
            org.assertj.core.groups.Tuple.tuple("ORDER-U3", completed, "VERIFYING"));
  }

  @Test
  void 전일_대사는_KST_영업일의_시작을_포함하고_끝을_제외하며_영업일마다_한_번만_실행한다() {
    long startInvoice = invoice(33_000);
    long lastSecondInvoice = invoice(33_000);
    long nextDayInvoice = invoice(33_000);
    long previousDayInvoice = invoice(33_000);
    attempt(startInvoice, "SUCCESS", "ORDER-B1", DAY_START);
    attempt(lastSecondInvoice, "SUCCESS", "ORDER-B2", DAY_END.minusSeconds(1));
    attempt(nextDayInvoice, "SUCCESS", "ORDER-B3", DAY_END);
    attempt(previousDayInvoice, "SUCCESS", "ORDER-B4", DAY_START.minusSeconds(1));
    for (String order : List.of("ORDER-B1", "ORDER-B2", "ORDER-B3", "ORDER-B4")) {
      gateway.recordApproval(order, "pk-" + order, 33_000);
    }

    Instant kstNoonOnNextDay = Instant.parse("2027-01-06T03:00:00Z");
    assertThat(reconciliationService.runForPreviousDay(kstNoonOnNextDay)).isTrue();
    assertThat(reconciliationService.runForPreviousDay(kstNoonOnNextDay)).isFalse();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id"))
        .containsExactly("ORDER-B1", "ORDER-B2");
    assertThat(entries(BUSINESS_DATE))
        .allSatisfy(row -> assertThat(row.get("status")).isEqualTo("MATCHED"));
    assertThat(count("SELECT count(*) FROM billing_reconciliation_entry")).isEqualTo(2);

    // 다음 날 실행은 다음 영업일(경계 직후 거래)만 대사한다.
    assertThat(reconciliationService.runForPreviousDay(kstNoonOnNextDay.plus(Duration.ofDays(1))))
        .isTrue();
    assertThat(entries(BUSINESS_DATE.plusDays(1)))
        .extracting(row -> row.get("pg_order_id"))
        .containsExactly("ORDER-B3");
    assertThat(gateway.charges()).isEmpty();
  }

  @Test
  void PG_거래_목록에_있으나_내부_결제_시도가_없는_주문은_PG에만_있는_거래로_한_번만_남긴다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "ORDER-K1", DAY_START.plus(Duration.ofHours(1)));
    gateway.recordApproval("ORDER-K1", "pk-k1", 33_000);
    gateway.recordListedTransaction(
        "ORDER-K1", "DONE", 33_000, DAY_START.plus(Duration.ofHours(1)));
    gateway.recordListedTransaction(
        "ORDER-X1", "DONE", 12_000, DAY_START.plus(Duration.ofHours(2)));
    gateway.recordListedTransaction(
        "ORDER-X1", "CANCELED", 12_000, DAY_START.plus(Duration.ofHours(3)));
    gateway.recordListedTransaction(
        "ORDER-X2", "ABORTED", 5_000, DAY_START.plus(Duration.ofHours(4)));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    List<Map<String, Object>> rows = entries(BUSINESS_DATE);
    assertThat(rows)
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactlyInAnyOrder("ORDER-K1:MATCHED", "ORDER-X1:PG_ONLY");
    Map<String, Object> pgOnly =
        rows.stream().filter(row -> "ORDER-X1".equals(row.get("pg_order_id"))).findFirst().get();
    assertThat(pgOnly.get("pg_amount")).isEqualTo(12_000L);
    assertThat(pgOnly.get("invoice_id")).isNull();
    assertThat(pgOnly.get("internal_amount")).isNull();

    gateway.recordListedTransaction(
        "ORDER-X1", "CANCELED", 12_000, DAY_START.plus(Duration.ofDays(1)).plusSeconds(5));
    assertThat(reconciliationService.run(BUSINESS_DATE.plusDays(1))).isTrue();
    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE pg_order_id = 'ORDER-X1'"))
        .isEqualTo(1);
  }

  @Test
  void PG_거래_목록_조회가_실패하면_대사를_실패로_두고_항목을_남기지_않으며_복구되면_다시_돈다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "ORDER-K2", DAY_START.plus(Duration.ofHours(1)));
    gateway.recordApproval("ORDER-K2", "pk-k2", 33_000);
    gateway.failNextListing(new IllegalStateException("list down"));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isFalse();
    assertThat(count("SELECT count(*) FROM billing_reconciliation_entry")).isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM system_job_run WHERE idempotency_key = ?",
                String.class,
                "billing-reconciliation:" + BUSINESS_DATE))
        .isEqualTo("FAILED");

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();
    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("ORDER-K2:MATCHED");
  }

  @Test
  void PG_거래_목록_조회를_지원하지_않으면_기존_대사만_한다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "ORDER-K3", DAY_START.plus(Duration.ofHours(1)));
    gateway.recordApproval("ORDER-K3", "pk-k3", 33_000);

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();
    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("ORDER-K3:MATCHED");
  }

  @Test
  void 실패로_남은_지난_영업일_대사는_다음_실행에서_다시_시도해_채운다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "ORDER-F1", DAY_START.plus(Duration.ofHours(1)));
    gateway.recordApproval("ORDER-F1", "pk-f1", 33_000);
    gateway.failNextListing(new IllegalStateException("list down"));
    assertThat(reconciliationService.run(BUSINESS_DATE)).isFalse();
    assertThat(entries(BUSINESS_DATE)).isEmpty();

    Instant threeDaysLater = Instant.parse("2027-01-08T03:00:00Z");
    assertThat(reconciliationService.runForPreviousDay(threeDaysLater)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("ORDER-F1:MATCHED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM system_job_run WHERE idempotency_key = ?",
                String.class,
                "billing-reconciliation:" + BUSINESS_DATE))
        .isEqualTo("SUCCESS");
  }

  @Test
  void 이전에_누락되거나_중단된_영업일도_다음_실행에서_회복한다() {
    LocalDate interrupted = BUSINESS_DATE.plusDays(1);
    LocalDate missing = BUSINESS_DATE.plusDays(2);
    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();
    jdbcTemplate.update(
        """
        INSERT INTO system_job_run (job_name, idempotency_key, status, scheduled_at, started_at)
        VALUES ('billing-reconciliation', ?, 'RUNNING', ?, ?)
        """,
        "billing-reconciliation:" + interrupted,
        Timestamp.from(DAY_END.plus(Duration.ofDays(1))),
        Timestamp.from(DAY_END.plus(Duration.ofDays(1))));
    Instant followingCycle = DAY_END.plus(Duration.ofDays(3)).plusSeconds(60);

    assertThat(reconciliationService.runForPreviousDay(followingCycle)).isTrue();
    assertThat(reconciliationService.runForPreviousDay(followingCycle)).isFalse();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT attempt_count FROM system_job_run WHERE idempotency_key = ?"
                    + " AND status = 'SUCCESS'",
                Integer.class,
                "billing-reconciliation:" + interrupted))
        .isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT attempt_count FROM system_job_run WHERE idempotency_key = ?"
                    + " AND status = 'SUCCESS'",
                Integer.class,
                "billing-reconciliation:" + missing))
        .isEqualTo(1);
  }

  @Test
  void 조회_실패로_확인_중이_된_지난_결제_항목은_다음_대사에서_다시_조회해_확정한다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "ORDER-V9", DAY_START.minus(Duration.ofDays(3)));
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, pg_amount, status) VALUES"
            + " (DATE '2027-01-03', 'PG_QUERY', 'ORDER-V9', ?, ?, 33000, NULL, 'VERIFYING')",
        known,
        owner.office().getId());
    gateway.recordApproval("ORDER-V9", "pk-v9", 33_000);

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("ORDER-V9:MATCHED");
  }

  @Test
  void 내부에서_실패한_결제의_확인_중_항목은_PG에_승인이_없으면_다음_대사에서_일치로_닫는다() {
    long failed = invoice(33_000);
    attempt(failed, "FAILED", "ORDER-V8", DAY_START.minus(Duration.ofDays(3)));
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, pg_amount, status) VALUES"
            + " (DATE '2027-01-03', 'PG_QUERY', 'ORDER-V8', ?, ?, NULL, NULL, 'VERIFYING')",
        failed,
        owner.office().getId());

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("ORDER-V8:MATCHED");
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void PG에_승인이_남아_있는_실패한_주문은_확인_중_재조회가_실패해도_일치로_닫지_않는다(boolean foundEarlier) {
    long failed = invoice(33_000);
    attempt(failed, "FAILED", "ORDER-V7", DAY_START.minus(Duration.ofDays(3)));
    String insert =
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, pg_amount, status) VALUES"
            + " (DATE '2027-01-03', 'PG_QUERY', 'ORDER-V7', ?, ?, NULL, ?, ?)";
    jdbcTemplate.update(insert, failed, owner.office().getId(), null, "VERIFYING");
    if (foundEarlier) {
      jdbcTemplate.update(insert, failed, owner.office().getId(), 33_000L, "PG_ONLY");
    } else {
      gateway.recordListedTransaction(
          "ORDER-V7", "DONE", 33_000, DAY_START.plus(Duration.ofHours(1)));
    }

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(count("SELECT count(*) FROM billing_reconciliation_entry WHERE status = 'MATCHED'"))
        .isZero();
    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE pg_order_id = 'ORDER-V7'"
                    + " AND status = 'PG_ONLY' AND resolved_at IS NULL"))
        .isEqualTo(1);
  }

  @Test
  void 조회_실패로_확인_중이_된_지난_환불_항목은_다음_대사에서_다시_조회해_확정한다() {
    long invoiceId = invoice(33_000);
    attempt(invoiceId, "SUCCESS", "ORDER-V7", DAY_START.minus(Duration.ofDays(5)));
    gateway.recordApproval("ORDER-V7", "pk-v7", 33_000);
    gateway.cancel(new CancelCommand("pk-v7", "환불", 4_000L, null));
    long refund = completedRefund(invoiceId, 4_000, DAY_START.minus(Duration.ofDays(3)));
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, refund_request_id, office_id, internal_amount, pg_amount, status)"
            + " VALUES (DATE '2027-01-03', 'PG_QUERY', 'ORDER-V7', ?, ?, ?, 4000, NULL,"
            + " 'VERIFYING')",
        invoiceId,
        refund,
        owner.office().getId());

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("refund_request_id") + ":" + row.get("status"))
        .containsExactly(refund + ":MATCHED");
  }

  @Test
  void 확인_중_재조회와_31일_재조회가_같은_차이를_함께_찾아도_한_번만_남긴다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "ORDER-D1", DAY_START.minus(Duration.ofDays(3)));
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, pg_amount, status) VALUES"
            + " (DATE '2027-01-03', 'PG_QUERY', 'ORDER-D1', ?, ?, 33000, NULL, 'VERIFYING')",
        known,
        owner.office().getId());
    gateway.recordApproval("ORDER-D1", "pk-d1", 33_000);
    gateway.cancel(new CancelCommand("pk-d1", "PG 관리자 화면 취소", 9_000L, null));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("ORDER-D1:AMOUNT_MISMATCH");
    assertThat(
            count(
                "SELECT count(*) FROM billing_reconciliation_entry WHERE pg_order_id = 'ORDER-D1'"
                    + " AND status = 'AMOUNT_MISMATCH'"))
        .isEqualTo(1);
  }

  @Test
  void 토스_거래_목록의_접두사_붙은_주문번호는_떼어_내부_기록과_비교한다() {
    long known = invoice(33_000);
    attempt(known, "SUCCESS", "SAIRO-K9", DAY_START.plus(Duration.ofHours(1)));
    gateway.recordApproval("SAIRO-K9", "pk-k9", 33_000);
    gateway.recordListedTransaction(
        "1caa33_SAIRO-K9", "DONE", 33_000, DAY_START.plus(Duration.ofHours(1)));
    gateway.recordListedTransaction(
        "1caa33_SAIRO-X9", "DONE", 7_000, DAY_START.plus(Duration.ofHours(2)));
    gateway.recordListedTransaction(
        "1caa33_SAIRO-X9", "PARTIAL_CANCELED", 7_000, DAY_START.plus(Duration.ofHours(3)));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactlyInAnyOrder("SAIRO-K9:MATCHED", "SAIRO-X9:PG_ONLY");
  }

  @Test
  void 이전_지원_결제_주문은_내부_기록이_있으므로_PG에만_있는_거래로_잡지_않는다() {
    long batchId =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system,"
                + " target_type, file_object_key, file_name, row_count, succeeded_count,"
                + " failed_count, status, executed_at, cancellable_until) VALUES (?, ?, '이전',"
                + " 'CUSTOMER', 'k', 'f.csv', 1, 1, 0, 'COMPLETED', now(), now() + interval '24"
                + " hours') RETURNING id",
            Long.class,
            owner.office().getId(),
            owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO import_support_request (office_id, source_system, status, import_batch_id,"
            + " quote_amount, payment_order_id, payment_amount, pg_transaction_id, paid_at) VALUES"
            + " (?, '양셀', 'PAID', ?, 220000, 'IMPORT-77-1', 220000, 'paykey-import-77', now())",
        owner.office().getId(),
        batchId);
    gateway.recordListedTransaction(
        "1CAA33_IMPORT-77-1", "DONE", 220_000, DAY_START.plus(Duration.ofHours(2)));
    gateway.recordListedTransaction(
        "IMPORT-78-1", "DONE", 220_000, DAY_START.plus(Duration.ofHours(3)));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("IMPORT-78-1:PG_ONLY");
  }

  @Test
  void 주문번호가_접두사_형태가_아니면_그대로_둔다() {
    assertThat(BillingReconciliationService.listedOrderId("1caa33_SAIRO-1-1-abc"))
        .isEqualTo("SAIRO-1-1-abc");
    assertThat(BillingReconciliationService.listedOrderId("1CAA33_SAIRO-1-1-abc"))
        .isEqualTo("SAIRO-1-1-abc");
    assertThat(BillingReconciliationService.listedOrderId("1caa3300_IMPORT-5-1"))
        .isEqualTo("IMPORT-5-1");
    assertThat(BillingReconciliationService.listedOrderId("SAIRO-1-1-abc"))
        .isEqualTo("SAIRO-1-1-abc");
    assertThat(BillingReconciliationService.listedOrderId("ORDER-K1")).isEqualTo("ORDER-K1");
    assertThat(BillingReconciliationService.listedOrderId("abcde_x")).isEqualTo("abcde_x");
    assertThat(BillingReconciliationService.listedOrderId("1caa33_other-order"))
        .isEqualTo("1caa33_other-order");
  }

  @Test
  void 결제를_확정하지_못한_이전_지원_주문이_PG에_승인돼_있으면_PG에만_있는_거래로_남긴다() {
    long batchId =
        jdbcTemplate.queryForObject(
            "INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system,"
                + " target_type, file_object_key, file_name, row_count, succeeded_count,"
                + " failed_count, status, executed_at, cancellable_until) VALUES (?, ?, '이전',"
                + " 'CUSTOMER', 'k', 'f.csv', 1, 1, 0, 'COMPLETED', now(), now() + interval '24"
                + " hours') RETURNING id",
            Long.class,
            owner.office().getId(),
            owner.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO import_support_request (office_id, source_system, status, import_batch_id,"
            + " quote_amount, payment_order_id, payment_amount) VALUES (?, '양셀', 'ACCEPTED', ?,"
            + " 220000, 'IMPORT-79-1', 220000)",
        owner.office().getId(),
        batchId);
    gateway.recordListedTransaction(
        "1caa33_IMPORT-79-1", "DONE", 220_000, DAY_START.plus(Duration.ofHours(2)));

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();

    assertThat(entries(BUSINESS_DATE))
        .extracting(row -> row.get("pg_order_id") + ":" + row.get("status"))
        .containsExactly("IMPORT-79-1:PG_ONLY");
  }
}
