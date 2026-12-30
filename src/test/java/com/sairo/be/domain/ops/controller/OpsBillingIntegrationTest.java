package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.BillingReconciliationService;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway.CancelCommand;
import com.sairo.be.global.port.PaymentGateway.PaymentStatus;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.billing.withdrawal-originals.enabled=true",
      "sairo.billing.withdrawal-originals.synthetic-schedules=true"
    })
class OpsBillingIntegrationTest extends OpsConsoleTestBase {

  private static final String INVOICES = "/api/ops/billing/invoices";
  private static final String REFUNDS = "/api/ops/refund-requests";
  private static final String RECON = "/api/ops/billing/reconciliation";
  private static final String TAX = "/api/ops/billing/tax-documents";
  private static final LocalDate BUSINESS_DATE = LocalDate.of(2027, 1, 5);

  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private BillingReconciliationService reconciliationService;
  @Autowired private BillingJobService billingJobService;

  private BillingFixtures fixtures;
  private Operator billing;
  private Cookie billingSession;
  private Operator billing2;
  private Cookie billing2Session;
  private TestData.Staff owner;
  private long subscriptionId;
  private long consentId;
  private int invoiceSequence;

  @BeforeEach
  void setUp() {
    paymentGateway.reset();
    fixtures = new BillingFixtures(jdbcTemplate);
    billing = operator("박결제", OperatorRole.BILLING);
    billingSession = sessionOf(billing);
    billing2 = operator("이결제", OperatorRole.BILLING);
    billing2Session = sessionOf(billing2);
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

  private long invoice(String status, long amount) {
    Instant now = Instant.now();
    invoiceSequence++;
    return fixtures
        .invoice(owner.office().getId(), subscriptionId, consentId)
        .amount(amount)
        .status(status)
        .period(
            now.minus(Duration.ofDays(10)).plusSeconds(invoiceSequence),
            now.plus(Duration.ofDays(20)))
        .insert();
  }

  private tools.jackson.databind.JsonNode attachOriginal(
      String path, String source, LocalDate date, String extract) throws Exception {
    String content =
        """
        {"source":"%s","occurredAt":"%s","sourceExtract":"%s",
         "retentionClass":"TRANSACTION","minimizationConfirmed":true}
        """
            .formatted(source, TimeRules.startOfDisplayDay(date), extract);
    return AuthFlowSupport.json(
        post(path, content, billingSession).andExpect(status().isOk()).andReturn());
  }

  private void attempt(long invoiceId, int no, String result, String orderId, Instant resolvedAt) {
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (pg_environment, pg_merchant_id, pg_credential_ref,"
            + " invoice_id, attempt_no, result, pg_transaction_id, pg_order_id, idempotency_key,"
            + " resolved_at) VALUES ('TEST', 'sairo-stub', 'sairo-stub-credential', ?, ?, ?, ?, ?,"
            + " ?, ?)",
        invoiceId,
        no,
        result,
        "SUCCESS".equals(result) ? "paykey-" + orderId : null,
        orderId,
        UUID.randomUUID().toString(),
        resolvedAt == null ? null : Timestamp.from(resolvedAt));
  }

  private long refund(long invoiceId, String reason, String eventType, Long eventId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
            + " reason_event_id, status) VALUES (?, ?, ?, ?, ?, 'RECEIVED') RETURNING id",
        Long.class,
        owner.office().getId(),
        invoiceId,
        reason,
        eventType,
        eventId);
  }

  private long entry(String status, long invoiceId) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, internal_amount, pg_amount, status) VALUES (?, 'PG_QUERY',"
            + " 'ORDER-X1', ?, ?, 33000, 30000, ?) RETURNING id",
        Long.class,
        BUSINESS_DATE,
        invoiceId,
        owner.office().getId(),
        status);
  }

  @Test
  void 새_엔드포인트는_세션이_없으면_401이고_결제담당이_아니면_403이다() throws Exception {
    Cookie support = sessionOf(operator("김지원", OperatorRole.SUPPORT));
    for (String path :
        new String[] {
          INVOICES,
          INVOICES + "/1",
          REFUNDS,
          REFUNDS + "/1",
          RECON,
          TAX,
          REFUNDS + "/1/legal-withdrawal",
          REFUNDS + "/1/legal-withdrawal/originals",
          REFUNDS + "/1/legal-withdrawal/originals/retention-schedules",
          REFUNDS + "/1/legal-withdrawal/originals/1"
        }) {
      assertError(mockMvc.perform(get(path)), ErrorCode.UNAUTHENTICATED);
      assertError(mockMvc.perform(get(path).cookie(support)), ErrorCode.FORBIDDEN);
    }
    for (String path :
        new String[] {
          REFUNDS + "/1/review",
          REFUNDS + "/1/execute",
          REFUNDS + "/1/legal-withdrawal/assignment",
          REFUNDS + "/1/legal-withdrawal/evidence",
          REFUNDS + "/1/legal-withdrawal/originals",
          RECON + "/1/resolve",
          INVOICES + "/1/tax-documents",
          TAX + "/1/amend"
        }) {
      assertError(post(path, "{}", null), ErrorCode.UNAUTHENTICATED);
      assertError(post(path, "{}", support), ErrorCode.FORBIDDEN);
    }
    assertError(
        mockMvc.perform(get(INVOICES).cookie(memberSession(owner))), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(
            get(REFUNDS + "/1/legal-withdrawal/originals/retention-schedules")
                .cookie(memberSession(owner))),
        ErrorCode.UNAUTHENTICATED);
  }

  @Test
  void businessEvidenceUsesTheApprovedCaseScheduleAndActualEventDate() throws Exception {
    long refundId = refund(invoice("PAID", 33_000), "LEGAL_WITHDRAWAL", "USER_REQUEST", null);
    long other = refund(invoice("PAID", 33_000), "LEGAL_WITHDRAWAL", "USER_REQUEST", null);
    String route = REFUNDS + "/" + refundId + "/legal-withdrawal";
    String otherRoute = REFUNDS + "/" + other + "/legal-withdrawal";
    String assigned = "{\"assigneeOperatorId\":" + billing.id() + "}";
    stepUp(billingSession);
    post(route + "/assignment", assigned, billingSession).andExpect(status().isOk());
    post(otherRoute + "/assignment", assigned, billingSession).andExpect(status().isOk());
    Instant occurred =
        TimeRules.startOfDisplayDay(TimeRules.displayDate(Instant.now()).minusDays(1));
    Instant documentedUntil = occurred.plus(Duration.ofDays(12));
    String basisRequest =
        """
        {"source":"BUSINESS_BASIS_SNAPSHOT","occurredAt":"%s","documentedBasisUntil":"%s",
         "sourceExtract":"Synthetic restricted contract basis","retentionClass":"OPERATIONAL_SHORT",
         "minimizationConfirmed":true}
        """
            .formatted(occurred, documentedUntil);
    var basis =
        AuthFlowSupport.json(
            post(route + "/originals", basisRequest, billingSession)
                .andExpect(status().isOk())
                .andReturn());
    UUID basisId = UUID.fromString(basis.get("id").asString());
    UUID scheduleId = UUID.randomUUID();
    String registration =
        """
        {"source":"SERVICE_AMOUNT_SNAPSHOT","occurredAt":"%s","sourceExtract":"Synthetic service snapshot",
         "retentionClass":"BUSINESS_DOCUMENTED","retentionScheduleId":"%s","minimizationConfirmed":true}
        """
            .formatted(occurred, scheduleId);
    assertError(
        post(route + "/originals", registration, billingSession), ErrorCode.INVALID_REQUEST);
    jdbcTemplate.update(
        """
        INSERT INTO billing_withdrawal_retention_schedule
          (id, refund_id, policy_version, basis, record_kind, anchor_at, maximum_days, basis_original_id,
           approved_by, approved_at, synthetic_only)
        VALUES (?, ?, 'SYNTHETIC_V1', 'BUSINESS_CONTRACT', 'DECISION', ?, 5, ?, ?, now(), true)
        """,
        scheduleId,
        refundId,
        Timestamp.from(occurred),
        basisId,
        billing2.id());
    String schedules = "/originals/retention-schedules";
    mockMvc
        .perform(get(route + schedules).cookie(billingSession))
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].id").value(scheduleId.toString()));
    mockMvc
        .perform(get(otherRoute + schedules).cookie(billingSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(0));
    assertError(
        mockMvc.perform(
            get(REFUNDS + "/" + Long.MAX_VALUE + "/legal-withdrawal" + schedules)
                .cookie(billingSession)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        post(otherRoute + "/originals", registration, billingSession), ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            route + "/originals",
            registration.replace(occurred.toString(), occurred.minusSeconds(1).toString()),
            billingSession),
        ErrorCode.INVALID_REQUEST);
    var recorded =
        AuthFlowSupport.json(
            post(route + "/originals", registration, billingSession)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retentionBasis").value("BUSINESS_CONTRACT"))
                .andExpect(jsonPath("$.retentionBasisOriginalId").value(basisId.toString()))
                .andReturn());
    assertThat(Instant.parse(recorded.get("retentionDueAt").asString()))
        .isEqualTo(occurred.plus(Duration.ofDays(5)));
    List<String> audits =
        jdbcTemplate.queryForList(
            "SELECT detail FROM ops_audit_log WHERE target_id=? AND action_type='WITHDRAWAL_ORIGINAL_ATTACHED'",
            String.class,
            refundId);
    assertThat(audits)
        .anySatisfy(
            detail ->
                assertThat(detail)
                    .contains("policy=SYNTHETIC_V1")
                    .doesNotContain("Synthetic service snapshot"));
  }

  @Test
  void legalWithdrawalSeparatesEvidencedWrittenDateFromAppReceiptAndRequiresAnotherReviewer()
      throws Exception {
    long invoiceId = invoice("PAID", 33_000);
    long refundId = refund(invoiceId, "LEGAL_WITHDRAWAL", "USER_REQUEST", null);
    String refundPath = REFUNDS + "/" + refundId;
    String legal = refundPath + "/legal-withdrawal";
    String assignment = "{\"assigneeOperatorId\":" + billing.id() + "}";
    LocalDate received = TimeRules.displayDate(Instant.now()).minusDays(2);
    LocalDate written = received.minusDays(8);
    LocalDate due = written.plusDays(6);
    String format =
        """
        {"channel":"WRITTEN","effectiveDate":"%s",
         "receiptEvidenceId":"%s","decision":"DIVISIBLE_UNPROVIDED","decisionEvidenceId":"%s",
         "refundDueDate":"%s","calendarEvidenceId":"%s",
         "providedAmount":20000,"unprovidedAmount":13000}
        """;
    String missing =
        format.formatted(written, UUID.randomUUID(), UUID.randomUUID(), due, UUID.randomUUID());
    // The operator receives the records later, so the legal clock must not start at the app entry.
    jdbcTemplate.update(
        "UPDATE billing_invoice SET created_at = ? WHERE id = ?",
        Timestamp.from(TimeRules.startOfDisplayDay(written.minusDays(1))),
        invoiceId);
    jdbcTemplate.update(
        "UPDATE refund_request SET requested_at = ? WHERE id = ?",
        Timestamp.from(TimeRules.startOfDisplayDay(received)),
        refundId);
    String decision = "{\"decision\":\"APPROVE\"}";
    assertError(
        post(legal + "/assignment", assignment, billingSession), ErrorCode.STEP_UP_REQUIRED);
    stepUp(billingSession);
    post(legal + "/assignment", assignment, billingSession).andExpect(status().isOk());
    stepUp(billing2Session);
    assertError(post(legal + "/evidence", missing, billing2Session), ErrorCode.FORBIDDEN);
    assertError(post(legal + "/evidence", missing, billingSession), ErrorCode.RESOURCE_NOT_FOUND);
    String originals = legal + "/originals";
    var receipt = attachOriginal(originals, "WRITTEN_EXTRACT", written, "Dated synthetic extract");
    var analysis =
        attachOriginal(
            originals,
            "SERVICE_AMOUNT_SNAPSHOT",
            received,
            "Synthetic service and amount evidence");
    var calendar =
        attachOriginal(
            originals, "APPROVED_CALENDAR_VERSION", written, "Synthetic calendar version");
    var revoked =
        attachOriginal(originals, "WRITTEN_EXTRACT", written, "Revoked synthetic evidence");
    assertError(
        post(originals + "/" + revoked.get("id").asString() + "/revoke", "{}", billing2Session),
        ErrorCode.FORBIDDEN);
    post(originals + "/" + revoked.get("id").asString() + "/revoke", "{}", billingSession)
        .andExpect(status().isNoContent());
    long other = refund(invoice("PAID", 33_000), "LEGAL_WITHDRAWAL", "USER_REQUEST", null);
    assertError(
        mockMvc.perform(
            get(REFUNDS
                    + "/"
                    + other
                    + "/legal-withdrawal/originals/"
                    + receipt.get("id").asString())
                .cookie(billing2Session)),
        ErrorCode.RESOURCE_NOT_FOUND);
    String evidence =
        format.formatted(
            written,
            receipt.get("id").asString(),
            analysis.get("id").asString(),
            due,
            calendar.get("id").asString());
    assertError(
        post(
            legal + "/evidence",
            evidence.replace(receipt.get("id").asString(), analysis.get("id").asString()),
            billingSession),
        ErrorCode.INVALID_REQUEST);
    assertError(
        post(
            legal + "/evidence",
            evidence.replace(receipt.get("id").asString(), revoked.get("id").asString()),
            billingSession),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(get(originals).cookie(billing2Session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(3))
        .andExpect(jsonPath("$.items[0].sourceExtract").doesNotExist());

    assertError(
        post(refundPath + "/review", decision, billing2Session), ErrorCode.INVALID_TRANSITION);
    long determination =
        AuthFlowSupport.json(
                post(legal + "/evidence", evidence, billingSession)
                    .andExpect(status().isOk())
                    .andExpect(
                        jsonPath("$.evidence.determination.effectiveDate")
                            .value(written.toString()))
                    .andExpect(
                        jsonPath("$.evidence.determination.refundDueDate").value(due.toString()))
                    .andReturn())
            .get("evidence")
            .get("id")
            .asLong();
    post(legal + "/evidence", evidence, billingSession).andExpect(status().isOk());
    assertThat(auditCount("LEGAL_WITHDRAWAL_EVIDENCE_RECORDED")).isEqualTo(1);
    assertError(
        post(refundPath + "/review", decision, billingSession), ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertError(
        post(refundPath + "/review", decision, billing2Session), ErrorCode.INVALID_TRANSITION);
    String originalsReview =
        """
        {"determinationId":%d,"digests":["%s","%s","%s"]}
        """
            .formatted(
                determination,
                receipt.get("digest").asString(),
                analysis.get("digest").asString(),
                calendar.get("digest").asString());
    assertError(
        post(originals + "/review", originalsReview, billing2Session),
        ErrorCode.INVALID_TRANSITION);
    for (var original : List.of(receipt, analysis, calendar)) {
      mockMvc
          .perform(get(originals + "/" + original.get("id").asString()).cookie(billing2Session))
          .andExpect(status().isOk())
          .andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(
              jsonPath("$.sourceExtract")
                  .value(
                      Matchers.startsWith(original == receipt ? "Dated synthetic" : "Synthetic")));
    }
    post(originals + "/review", originalsReview, billing2Session).andExpect(status().isNoContent());
    post(refundPath + "/review", decision, billing2Session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.refundAmount").value(13_000));
    mockMvc
        .perform(get(legal).cookie(billing2Session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.refundStatus").value("APPROVED"))
        .andExpect(jsonPath("$.appReceivedAt", Matchers.startsWith(received.toString())))
        .andExpect(jsonPath("$.pgRequestStartedAt").value(Matchers.nullValue()))
        .andExpect(jsonPath("$.refundConfirmedAt").value(Matchers.nullValue()));
  }

  @Test
  void 청구서_목록과_상세는_결제_시도와_연결_환불을_보이고_결제키는_담지_않는다() throws Exception {
    long paid = invoice("PAID", 33_000);
    long failed = invoice("FAILED", 33_000);
    attempt(paid, 1, "FAILED", "ORDER-A1", Instant.now());
    attempt(paid, 2, "SUCCESS", "ORDER-A2", Instant.now());
    refund(paid, "DUPLICATE_CHARGE", "INVOICE", paid);

    mockMvc
        .perform(get(INVOICES).cookie(billingSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2));
    mockMvc
        .perform(get(INVOICES).param("status", "FAILED").cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].invoiceId").value(failed));
    mockMvc
        .perform(
            get(INVOICES)
                .param("officeId", String.valueOf(owner.office().getId()))
                .param("dueFrom", "2000-01-01")
                .param("dueTo", "2099-12-31")
                .cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(2));
    assertFieldError(
        mockMvc.perform(get(INVOICES).param("status", "NOPE").cookie(billingSession)),
        "status",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(get(INVOICES).param("dueFrom", "2027/01/01").cookie(billingSession)),
        "dueFrom",
        "INVALID_FORMAT");

    String body =
        mockMvc
            .perform(get(INVOICES + "/" + paid).cookie(billingSession))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.chargeAttempts.length()").value(2))
            .andExpect(jsonPath("$.chargeAttempts[0].pgOrderId").value("ORDER-A1"))
            .andExpect(jsonPath("$.chargeAttempts[1].result").value("SUCCESS"))
            .andExpect(jsonPath("$.chargeAttempts[1].failureReason").value(Matchers.nullValue()))
            .andExpect(jsonPath("$.refunds[0].reasonCode").value("DUPLICATE_CHARGE"))
            .andExpect(jsonPath("$.purchaseConsentId").value(consentId))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertThat(body).doesNotContain("paykey-");
    assertError(
        mockMvc.perform(get(INVOICES + "/999999").cookie(billingSession)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 환불_검토는_사건_ID를_채우고_권리액을_고정하며_거절은_사유가_필요하다() throws Exception {
    stepUp(billingSession);
    long invoiceId = invoice("PAID", 30_000);
    long cancellation = refund(invoiceId, "CANCELLATION", "SUBSCRIPTION_CANCELLATION", null);
    long duplicate = refund(invoiceId, "DUPLICATE_CHARGE", "INVOICE", invoiceId);

    mockMvc
        .perform(get(REFUNDS).param("status", "RECEIVED").cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.items[0].refundId").value(cancellation));
    assertFieldError(
        post(
            REFUNDS + "/" + cancellation + "/review", "{\"decision\":\"APPROVE\"}", billingSession),
        "reasonEventId",
        "REQUIRED");
    assertFieldError(
        post(REFUNDS + "/" + cancellation + "/review", "{\"decision\":\"REJECT\"}", billingSession),
        "note",
        "REQUIRED");
    assertFieldError(
        post(
            REFUNDS + "/" + cancellation + "/review",
            "{\"decision\":\"APPROVE\",\"reasonEventId\":\"abc\"}",
            billingSession),
        "reasonEventId",
        "INVALID_FORMAT");

    post(
            REFUNDS + "/" + cancellation + "/review",
            "{\"decision\":\"APPROVE\",\"reasonEventId\":\"77\",\"note\":\"해지 확인\"}",
            billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.entitlementAmount").value(Matchers.lessThanOrEqualTo(20_000)))
        .andExpect(jsonPath("$.entitlementAmount").value(Matchers.greaterThan(19_000)))
        .andExpect(jsonPath("$.previousRefundAmount").value(0));
    mockMvc
        .perform(get(REFUNDS + "/" + cancellation).cookie(billingSession))
        .andExpect(jsonPath("$.reasonEventId").value("77"))
        .andExpect(jsonPath("$.reviewedByOperatorId").value(billing.id()))
        .andExpect(jsonPath("$.reviewedByOperatorName").value("박결제"))
        .andExpect(jsonPath("$.pgRefundId").value(Matchers.nullValue()));
    assertError(
        post(
            REFUNDS + "/" + cancellation + "/review",
            "{\"decision\":\"REJECT\",\"note\":\"다시\"}",
            billingSession),
        ErrorCode.INVALID_TRANSITION);

    long reserved = count("SELECT refund_amount FROM refund_request WHERE id = ?", cancellation);
    post(REFUNDS + "/" + duplicate + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reservedAmount").value(reserved))
        .andExpect(jsonPath("$.refundAmount").value(30_000 - reserved));
    long other = refund(invoiceId, "SERVICE_FAILURE", "SERVICE_INCIDENT", null);
    post(
            REFUNDS + "/" + other + "/review",
            "{\"decision\":\"REJECT\",\"note\":\"장애 아님\"}",
            billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("REJECTED"))
        .andExpect(jsonPath("$.rejectionReason").value("장애 아님"));
    assertThat(auditCount("REFUND_APPROVED")).isEqualTo(2);
    assertThat(auditCount("REFUND_REJECTED")).isEqualTo(1);
    assertError(
        post(REFUNDS + "/999999/review", "{\"decision\":\"APPROVE\"}", billingSession),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 취소_응답이_유실된_환불은_다시_실행하면_취소를_다시_보내지_않고_PG_조회로_완료한다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    attempt(invoiceId, 1, "SUCCESS", "ORDER-B1", Instant.now());
    paymentGateway.recordApproval("ORDER-B1", "paykey-ORDER-B1", 30_000);
    long refundId = refund(invoiceId, "DUPLICATE_CHARGE", "INVOICE", invoiceId);
    String execute = REFUNDS + "/" + refundId + "/execute";

    assertError(post(execute, "", billingSession), ErrorCode.STEP_UP_REQUIRED);
    stepUp(billingSession);
    assertError(post(execute, "", billingSession), ErrorCode.INVALID_TRANSITION);
    post(REFUNDS + "/" + refundId + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk());

    paymentGateway.loseNextCancelResponse();
    post(execute, "", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VERIFYING"))
        .andExpect(jsonPath("$.failureReason").value(Matchers.nullValue()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_refund_id FROM refund_request WHERE id = ?", String.class, refundId))
        .isNull();
    post(execute, "", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    List<CancelCommand> cancels = paymentGateway.cancels();
    assertThat(cancels).hasSize(1);
    assertThat(cancels.get(0).amount()).isEqualTo(30_000L);
    assertThat(cancels.get(0).paymentKey()).isEqualTo("paykey-ORDER-B1");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("FULLY_REFUNDED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_refund_id FROM refund_request WHERE id = ?", String.class, refundId))
        .startsWith("stub-cancel-");
    mockMvc
        .perform(get(REFUNDS + "/" + refundId).cookie(billingSession))
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.resolvedAt").isNotEmpty());
    assertError(post(execute, "", billingSession), ErrorCode.INVALID_TRANSITION);
    assertThat(auditCount("REFUND_EXECUTED")).isEqualTo(2);
  }

  @Test
  void 취소_요청이_PG_오류로_확인_중이면_같은_멱등키로_다시_보내지_않고_조회로_실패를_확정한_뒤_다시_열어_새_키로_환불한다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    attempt(invoiceId, 1, "SUCCESS", "ORDER-B9", Instant.now());
    paymentGateway.recordApproval("ORDER-B9", "paykey-ORDER-B9", 30_000);
    long refundId = refund(invoiceId, "DUPLICATE_CHARGE", "INVOICE", invoiceId);
    String execute = REFUNDS + "/" + refundId + "/execute";
    stepUp(billingSession);
    post(REFUNDS + "/" + refundId + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk());

    paymentGateway.respondToCancelWith(PaymentStatus.VERIFYING);
    post(execute, "", billingSession).andExpect(jsonPath("$.status").value("VERIFYING"));
    paymentGateway.respondToCancelWith(PaymentStatus.SUCCEEDED);
    String firstKey =
        jdbcTemplate.queryForObject(
            "SELECT pg_idempotency_key FROM refund_request WHERE id = ?", String.class, refundId);

    // 취소 요청 직후에는 PG에 취소가 없어도 늦게 반영될 수 있어 확인 중으로 둔다.
    post(execute, "", billingSession).andExpect(jsonPath("$.status").value("VERIFYING"));
    assertThat(paymentGateway.cancels()).hasSize(1);

    jdbcTemplate.update(
        "UPDATE refund_request SET pg_requested_at = now() - interval '11 minutes' WHERE id = ?",
        refundId);
    // 확인 중 환불은 청구 배치도 같은 조회로 확정한다.
    billingJobService.runRefundVerification();
    assertThat(refundStatus(refundId)).isEqualTo("FAILED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM refund_request WHERE id = ?", String.class, refundId))
        .contains("취소 내역이 없습니다");
    assertThat(paymentGateway.cancels()).hasSize(1);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("PAID");

    stepUp(billing2Session);
    post(REFUNDS + "/" + refundId + "/reopen", reopenBody(true), billing2Session)
        .andExpect(jsonPath("$.status").value("APPROVED"));
    post(execute, "", billing2Session).andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(paymentGateway.cancels()).hasSize(2);
    assertThat(paymentGateway.cancels().get(1).idempotencyKey()).isNotEqualTo(firstKey);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FULLY_REFUNDED");
  }

  @Test
  void 취소가_확정_실패하면_실패_사유를_남기고_정책_외_보상은_승인자가_실행할_수_없다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    attempt(invoiceId, 1, "SUCCESS", "ORDER-C1", Instant.now());
    long failing = refund(invoiceId, "INCORRECT_CHARGE", "INVOICE", invoiceId);
    stepUp(billingSession);
    post(REFUNDS + "/" + failing + "/review", "{\"decision\":\"APPROVE\"}", billingSession);
    paymentGateway.respondToCancelWith(PaymentStatus.FAILED);
    post(REFUNDS + "/" + failing + "/execute", "", billingSession)
        .andExpect(jsonPath("$.status").value("FAILED"))
        .andExpect(
            jsonPath("$.failureReason").value(Matchers.containsString("STUB_CANCEL_DECLINED")));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId))
        .isEqualTo("PAID");

    paymentGateway.respondToCancelWith(PaymentStatus.SUCCEEDED);
    long policy = refund(invoiceId, "POLICY_COMPENSATION", "POLICY_COMPENSATION", null);
    post(
            REFUNDS + "/" + policy + "/review",
            "{\"decision\":\"APPROVE\",\"reasonEventId\":\"5\"}",
            billingSession)
        .andExpect(jsonPath("$.refundAmount").value(30_000));
    assertError(
        post(REFUNDS + "/" + policy + "/execute", "", billingSession),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    stepUp(billing2Session);
    post(REFUNDS + "/" + policy + "/execute", "", billing2Session)
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertError(
        post(REFUNDS + "/999999/execute", "", billing2Session), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 일간_대사는_PG_조회와_비교해_항목을_한_번만_만든다() throws Exception {
    Instant resolvedAt = Instant.parse("2027-01-05T03:00:00Z");
    long matched = invoice("PAID", 33_000);
    long mismatched = invoice("PAID", 33_000);
    long internalOnly = invoice("PAID", 33_000);
    long pgOnly = invoice("FAILED", 33_000);
    attempt(matched, 1, "SUCCESS", "ORDER-M1", resolvedAt);
    attempt(mismatched, 1, "SUCCESS", "ORDER-M2", resolvedAt);
    attempt(internalOnly, 1, "SUCCESS", "ORDER-M3", resolvedAt);
    attempt(pgOnly, 1, "FAILED", "ORDER-M4", resolvedAt);
    attempt(invoice("PAID", 33_000), 1, "SUCCESS", "ORDER-M5", resolvedAt.plus(Duration.ofDays(1)));
    paymentGateway.recordApproval("ORDER-M1", "pk-1", 33_000);
    paymentGateway.recordApproval("ORDER-M2", "pk-2", 30_000);
    paymentGateway.recordApproval("ORDER-M4", "pk-4", 33_000);

    assertThat(reconciliationService.run(BUSINESS_DATE)).isTrue();
    assertThat(reconciliationService.run(BUSINESS_DATE)).isFalse();

    mockMvc
        .perform(get(RECON).param("businessDate", "2027-01-05").cookie(billingSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(4))
        .andExpect(jsonPath("$.items[0].status").value("MATCHED"))
        .andExpect(jsonPath("$.items[0].invoiceId").value(matched))
        .andExpect(jsonPath("$.items[1].status").value("AMOUNT_MISMATCH"))
        .andExpect(jsonPath("$.items[1].pgAmount").value(30_000))
        .andExpect(jsonPath("$.items[2].status").value("INTERNAL_ONLY"))
        .andExpect(jsonPath("$.items[3].status").value("PG_ONLY"))
        .andExpect(jsonPath("$.items[3].internalAmount").value(Matchers.nullValue()));
    mockMvc
        .perform(
            get(RECON)
                .param("businessDate", "2027-01-05")
                .param("unresolved", "true")
                .cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(3));
    mockMvc
        .perform(get(RECON).cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(0));
    assertFieldError(
        mockMvc.perform(get(RECON).param("status", "NOPE").cookie(billingSession)),
        "status",
        "NOT_ALLOWED");
  }

  @Test
  void 대사_해결은_원인과_근거를_남기고_일치하거나_해결된_항목은_409다() throws Exception {
    long invoiceId = invoice("PAID", 33_000);
    long matched = entry("MATCHED", invoiceId);
    long mismatch = entry("AMOUNT_MISMATCH", invoiceId);
    String body = "{\"differenceReason\":\"PG 수수료 차이\",\"resolutionEvidence\":\"정산서 대조\"}";

    assertError(
        post(RECON + "/" + matched + "/resolve", body, billingSession),
        ErrorCode.INVALID_TRANSITION);
    assertFieldError(
        post(RECON + "/" + mismatch + "/resolve", "{\"differenceReason\":\"원인\"}", billingSession),
        "resolutionEvidence",
        "REQUIRED");
    Operator support = operator("김지원", OperatorRole.SUPPORT);
    assertError(
        post(
            RECON + "/" + mismatch + "/resolve",
            "{\"differenceReason\":\"원인\",\"resolutionEvidence\":\"근거\",\"assigneeOperatorId\":"
                + support.id()
                + "}",
            billingSession),
        ErrorCode.ASSIGNEE_NOT_ELIGIBLE);
    post(
            RECON + "/" + mismatch + "/resolve",
            "{\"differenceReason\":\"PG 수수료 차이\",\"resolutionEvidence\":\"정산서 대조\","
                + "\"assigneeOperatorId\":"
                + billing2.id()
                + "}",
            billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("AMOUNT_MISMATCH"))
        .andExpect(jsonPath("$.assignedOperatorId").value(billing2.id()))
        .andExpect(jsonPath("$.resolvedAt").isNotEmpty());
    assertError(
        post(RECON + "/" + mismatch + "/resolve", body, billingSession),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        post(RECON + "/999999/resolve", body, billingSession), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(
            get(RECON)
                .param("businessDate", "2027-01-05")
                .param("assignedOperatorId", String.valueOf(billing2.id()))
                .cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].differenceReason").value("PG 수수료 차이"));
    assertThat(auditCount("RECONCILIATION_RESOLVED")).isEqualTo(1);
  }

  @Test
  void 증빙_기록은_청구서_금액과_대조하고_대기_기록을_발급됨으로_바꾼다() throws Exception {
    long unpaid = invoice("UNBILLED", 33_000);
    long paid = invoice("PAID", 33_000);
    String issued =
        "{\"documentKind\":\"TAX_INVOICE\",\"isElectronic\":true,\"status\":\"ISSUED\","
            + "\"approvalNumber\":\"approval-1\",\"issuedOn\":\"2027-02-05\","
            + "\"supplyAmount\":30000,\"vatAmount\":3000}";

    assertError(
        post(INVOICES + "/" + unpaid + "/tax-documents", issued, billingSession),
        ErrorCode.TAX_INVOICE_NOT_ELIGIBLE);
    assertError(
        post(INVOICES + "/999999/tax-documents", issued, billingSession),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        post(
            INVOICES + "/" + paid + "/tax-documents",
            "{\"documentKind\":\"TAX_INVOICE\",\"isElectronic\":true,\"status\":\"ISSUED\"}",
            billingSession),
        "approvalNumber",
        "REQUIRED");
    assertFieldError(
        post(
            INVOICES + "/" + paid + "/tax-documents",
            issued.replace("30000", "29000").replace("3000}", "4000}"),
            billingSession),
        "supplyAmount",
        "NOT_ALLOWED");
    assertFieldError(
        post(
            INVOICES + "/" + paid + "/tax-documents",
            "{\"documentKind\":\"TAX_INVOICE\",\"isElectronic\":true,\"status\":\"ISSUE_FAILED\"}",
            billingSession),
        "operatorNote",
        "REQUIRED");

    String pending =
        post(
                INVOICES + "/" + paid + "/tax-documents",
                "{\"documentKind\":\"TAX_INVOICE\",\"isElectronic\":true,\"status\":\"PENDING\"}",
                billingSession)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.version").value(1))
            .andReturn()
            .getResponse()
            .getContentAsString();
    long documentId = Long.parseLong(pending.replaceAll("(?s).*\"documentId\":(\\d+).*", "$1"));
    post(INVOICES + "/" + paid + "/tax-documents", issued, billingSession)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.documentId").value(documentId))
        .andExpect(jsonPath("$.status").value("ISSUED"))
        .andExpect(jsonPath("$.version").value(2));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT retention_until FROM tax_document WHERE id = ?",
                LocalDate.class,
                documentId))
        .isEqualTo(LocalDate.of(2027, 2, 5).plusDays(1825));
    assertError(
        post(INVOICES + "/" + paid + "/tax-documents", issued, billingSession),
        ErrorCode.TAX_DOCUMENT_ALREADY_ISSUED);

    mockMvc
        .perform(get(TAX).param("invoiceId", String.valueOf(paid)).cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].officeName").value(owner.office().getName()))
        .andExpect(jsonPath("$.items[0].recipientRegistered").value(false))
        .andExpect(jsonPath("$.items[0].dueHint").isNotEmpty())
        .andExpect(jsonPath("$.items[0].isElectronic").value(true));
    assertThat(auditCount("TAX_DOCUMENT_RECORDED")).isEqualTo(2);
  }

  @Test
  void 수정_발급은_원본을_두고_새_행을_만들며_발급됨이_아니면_409다() throws Exception {
    long paid = invoice("PAID", 33_000);
    String created =
        post(
                INVOICES + "/" + paid + "/tax-documents",
                "{\"documentKind\":\"CASH_RECEIPT\",\"isElectronic\":true,\"status\":\"ISSUED\","
                    + "\"approvalNumber\":\"cash-1\",\"issuedOn\":\"2027-02-05\","
                    + "\"supplyAmount\":30000,\"vatAmount\":3000}",
                billingSession)
            .andReturn()
            .getResponse()
            .getContentAsString();
    long original = Long.parseLong(created.replaceAll("(?s).*\"documentId\":(\\d+).*", "$1"));
    String amend =
        "{\"approvalNumber\":\"cash-2\",\"issuedOn\":\"2027-03-02\",\"supplyAmount\":-30000,"
            + "\"vatAmount\":-3000,\"operatorNote\":\"전액 환불\"}";
    String amended =
        post(TAX + "/" + original + "/amend", amend, billingSession)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("AMENDED"))
            .andExpect(jsonPath("$.originalDocumentId").value(original))
            .andExpect(jsonPath("$.supplyAmount").value(-30_000))
            .andReturn()
            .getResponse()
            .getContentAsString();
    long amendedId = Long.parseLong(amended.replaceAll("(?s).*\"documentId\":(\\d+).*", "$1"));
    assertError(
        post(TAX + "/" + amendedId + "/amend", amend, billingSession),
        ErrorCode.TAX_INVOICE_NOT_ELIGIBLE);
    assertFieldError(
        post(TAX + "/" + original + "/amend", "{\"approvalNumber\":\"x\"}", billingSession),
        "issuedOn",
        "REQUIRED");
    assertError(post(TAX + "/999999/amend", amend, billingSession), ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        post(TAX + "/" + original + "/amend", amend, billingSession),
        "approvalNumber",
        "NOT_ALLOWED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM tax_document WHERE id = ?", String.class, original))
        .isEqualTo("ISSUED");
    mockMvc
        .perform(get(TAX).param("status", "AMENDED").cookie(billingSession))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].originalDocumentId").value(original));
    assertFieldError(
        mockMvc.perform(get(TAX).param("status", "NOPE").cookie(billingSession)),
        "status",
        "NOT_ALLOWED");
    assertThat(auditCount("TAX_DOCUMENT_AMENDED")).isEqualTo(1);
  }

  @Test
  void 보상_환불_승인은_금액을_받아_환불_가능_잔액_안에서_고정하고_범위_밖이면_400이다() throws Exception {
    stepUp(billingSession);
    long invoiceId = invoice("PAID", 30_000);
    attempt(invoiceId, 1, "SUCCESS", "ORDER-D1", Instant.now());
    long failure = refund(invoiceId, "SERVICE_FAILURE", "SERVICE_INCIDENT", 11L);
    String review = REFUNDS + "/" + failure + "/review";

    assertFieldError(
        post(review, "{\"decision\":\"APPROVE\",\"amount\":0}", billingSession),
        "amount",
        "OUT_OF_RANGE");
    assertFieldError(
        post(review, "{\"decision\":\"APPROVE\",\"amount\":30001}", billingSession),
        "amount",
        "OUT_OF_RANGE");
    assertFieldError(
        post(review, "{\"decision\":\"REJECT\",\"note\":\"거절\",\"amount\":1000}", billingSession),
        "amount",
        "NOT_ALLOWED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM refund_request WHERE id = ?", String.class, failure))
        .isEqualTo("RECEIVED");
    post(review, "{\"decision\":\"APPROVE\",\"amount\":12000}", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.entitlementAmount").value(30_000))
        .andExpect(jsonPath("$.refundAmount").value(12_000));

    long late = refund(invoiceId, "LATE_APPROVAL", "LATE_APPROVAL", 12L);
    assertFieldError(
        post(
            REFUNDS + "/" + late + "/review",
            "{\"decision\":\"APPROVE\",\"amount\":18001}",
            billingSession),
        "amount",
        "OUT_OF_RANGE");
    post(REFUNDS + "/" + late + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.reservedAmount").value(12_000))
        .andExpect(jsonPath("$.refundAmount").value(18_000));

    long otherInvoice = invoice("PAID", 30_000);
    long duplicate = refund(otherInvoice, "DUPLICATE_CHARGE", "INVOICE", otherInvoice);
    assertFieldError(
        post(
            REFUNDS + "/" + duplicate + "/review",
            "{\"decision\":\"APPROVE\",\"amount\":1000}",
            billingSession),
        "amount",
        "NOT_ALLOWED");

    stepUp(billingSession);
    post(REFUNDS + "/" + failure + "/execute", "", billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(paymentGateway.cancels()).hasSize(1);
    assertThat(paymentGateway.cancels().get(0).amount()).isEqualTo(12_000L);
  }

  @Test
  void 정책_외_보상_환불도_승인_금액을_받는다() throws Exception {
    stepUp(billingSession);
    long invoiceId = invoice("PAID", 30_000);
    long policy = refund(invoiceId, "POLICY_COMPENSATION", "POLICY_COMPENSATION", 21L);

    post(
            REFUNDS + "/" + policy + "/review",
            "{\"decision\":\"APPROVE\",\"amount\":1}",
            billingSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.refundAmount").value(1));
    mockMvc
        .perform(get(REFUNDS + "/" + policy).cookie(billingSession))
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.refundAmount").value(1));
  }

  /** 승인한 뒤 PG가 취소를 확정 거절해 FAILED로 남은 환불 하나를 만든다. */
  private long failedRefund(long invoiceId, String orderId) throws Exception {
    attempt(invoiceId, 1, "SUCCESS", orderId, Instant.now());
    paymentGateway.recordApproval(
        orderId,
        "paykey-" + orderId,
        jdbcTemplate.queryForObject(
            "SELECT amount FROM billing_invoice WHERE id = ?", Long.class, invoiceId));
    long refundId = refund(invoiceId, "INCORRECT_CHARGE", "INVOICE", invoiceId);
    stepUp(billingSession);
    post(REFUNDS + "/" + refundId + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk());
    paymentGateway.respondToCancelWith(PaymentStatus.FAILED);
    post(REFUNDS + "/" + refundId + "/execute", "", billingSession)
        .andExpect(jsonPath("$.status").value("FAILED"));
    paymentGateway.respondToCancelWith(PaymentStatus.SUCCEEDED);
    return refundId;
  }

  private String reopenBody(boolean confirmed) {
    return "{\"reason\":\"PG 관리자 화면에서 미취소 확인\",\"pgStateConfirmed\":" + confirmed + "}";
  }

  private static final String RESOLVE_BODY =
      "{\"reference\":\"TOSS-CANCEL-1\",\"reason\":\"관리자 화면에서 직접 취소\",\"pgCancelConfirmed\":true}";

  private String refundStatus(long refundId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM refund_request WHERE id = ?", String.class, refundId);
  }

  private String invoiceStatus(long invoiceId) {
    return jdbcTemplate.queryForObject(
        "SELECT status FROM billing_invoice WHERE id = ?", String.class, invoiceId);
  }

  @Test
  void 실패한_환불은_다시_열어_새_멱등키로_실행하면_완료되고_감사_기록이_남는다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    long refundId = failedRefund(invoiceId, "ORDER-R1");
    String reopen = REFUNDS + "/" + refundId + "/reopen";
    String firstKey = paymentGateway.cancels().get(0).idempotencyKey();
    mockMvc
        .perform(get(REFUNDS + "/" + refundId).cookie(billing2Session))
        .andExpect(jsonPath("$.status").value("FAILED"))
        .andExpect(
            jsonPath("$.failureReason").value(Matchers.containsString("STUB_CANCEL_DECLINED")));

    assertError(post(reopen, reopenBody(true), billing2Session), ErrorCode.STEP_UP_REQUIRED);
    stepUp(billing2Session);
    post(reopen, reopenBody(false), billing2Session).andExpect(status().isBadRequest());
    post(reopen, "{\"pgStateConfirmed\":true}", billing2Session).andExpect(status().isBadRequest());
    assertThat(refundStatus(refundId)).isEqualTo("FAILED");

    post(reopen, reopenBody(true), billing2Session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(refundStatus(refundId)).isEqualTo("APPROVED");
    mockMvc
        .perform(get(REFUNDS + "/" + refundId).cookie(billing2Session))
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.failureReason").value(Matchers.nullValue()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_idempotency_key FROM refund_request WHERE id = ?",
                String.class,
                refundId))
        .isNull();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT detail FROM ops_audit_log WHERE action_type = 'REFUND_REOPENED' AND"
                    + " operator_account_id = ? AND target_id = ?",
                String.class,
                billing2.id(),
                refundId))
        .contains("FAILED -> APPROVED")
        .contains("PG 미취소 확인")
        .contains(firstKey)
        .contains("STUB_CANCEL_DECLINED");
    assertError(post(reopen, reopenBody(true), billing2Session), ErrorCode.INVALID_TRANSITION);

    post(REFUNDS + "/" + refundId + "/execute", "", billing2Session)
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(paymentGateway.cancels()).hasSize(2);
    assertThat(paymentGateway.cancels().get(1).idempotencyKey()).isNotEqualTo(firstKey);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FULLY_REFUNDED");
    assertThat(auditCount("REFUND_REOPENED")).isEqualTo(1);
    assertError(post(reopen, reopenBody(true), billing2Session), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 실패한_환불을_직접_처리로_닫으면_완료와_청구서_상태가_맞춰지고_PG_취소는_다시_나가지_않는다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    long refundId = failedRefund(invoiceId, "ORDER-R2");
    String resolve = REFUNDS + "/" + refundId + "/resolve-manually";

    assertError(post(resolve, RESOLVE_BODY, billing2Session), ErrorCode.STEP_UP_REQUIRED);
    stepUp(billing2Session);
    post(
            resolve,
            "{\"reference\":\"X\",\"reason\":\"y\",\"pgCancelConfirmed\":false}",
            billing2Session)
        .andExpect(status().isBadRequest());
    post(resolve, RESOLVE_BODY, billing2Session)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"));

    assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT pg_refund_id FROM refund_request WHERE id = ?", String.class, refundId))
        .isEqualTo("MANUAL:TOSS-CANCEL-1");
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FULLY_REFUNDED");
    assertThat(paymentGateway.cancels()).hasSize(1);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT detail FROM ops_audit_log WHERE action_type = 'REFUND_RESOLVED_MANUALLY'"
                    + " AND operator_account_id = ? AND target_id = ?",
                String.class,
                billing2.id(),
                refundId))
        .contains("FAILED -> COMPLETED")
        .contains("TOSS-CANCEL-1");
    assertError(post(resolve, RESOLVE_BODY, billing2Session), ErrorCode.INVALID_TRANSITION);
    assertError(
        post(REFUNDS + "/" + refundId + "/reopen", reopenBody(true), billing2Session),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        post(REFUNDS + "/" + refundId + "/execute", "", billing2Session),
        ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.cancels()).hasSize(1);
  }

  @Test
  void 이미_다른_환불로_전액_환불됐으면_다시_열기와_직접_처리와_실행이_모두_막힌다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    long failed = failedRefund(invoiceId, "ORDER-R3");
    long other = refund(invoiceId, "LATE_APPROVAL", "LATE_APPROVAL", 9L);
    post(REFUNDS + "/" + other + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk());
    stepUp(billingSession);
    post(REFUNDS + "/" + other + "/execute", "", billingSession)
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FULLY_REFUNDED");
    int cancels = paymentGateway.cancels().size();

    stepUp(billing2Session);
    assertError(
        post(REFUNDS + "/" + failed + "/reopen", reopenBody(true), billing2Session),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        post(REFUNDS + "/" + failed + "/resolve-manually", RESOLVE_BODY, billing2Session),
        ErrorCode.INVALID_TRANSITION);
    assertThat(refundStatus(failed)).isEqualTo("FAILED");
    assertThat(paymentGateway.cancels()).hasSize(cancels);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(refund_amount), 0) FROM refund_request WHERE invoice_id = ?"
                    + " AND status = 'COMPLETED'",
                Long.class,
                invoiceId))
        .isEqualTo(30_000L);

    long invoice2 = invoice("PAID", 30_000);
    attempt(invoice2, 1, "SUCCESS", "ORDER-R4", Instant.now());
    long approved = refund(invoice2, "DUPLICATE_CHARGE", "INVOICE", invoice2);
    post(REFUNDS + "/" + approved + "/review", "{\"decision\":\"APPROVE\"}", billingSession)
        .andExpect(status().isOk());
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'FULLY_REFUNDED' WHERE id = ?", invoice2);
    assertError(
        post(REFUNDS + "/" + approved + "/execute", "", billingSession),
        ErrorCode.INVALID_TRANSITION);
    assertThat(paymentGateway.cancels()).hasSize(cancels);
  }

  @Test
  void 이미_취소된_결제라는_거절은_다시_열_수_없다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    long refundId = failedRefund(invoiceId, "ORDER-R5");
    jdbcTemplate.update(
        "UPDATE refund_request SET failure_reason = ? WHERE id = ?",
        "결제대행사가 취소를 거절했습니다. 코드 ALREADY_CANCELED_PAYMENT",
        refundId);
    stepUp(billing2Session);

    assertError(
        post(REFUNDS + "/" + refundId + "/reopen", reopenBody(true), billing2Session),
        ErrorCode.INVALID_TRANSITION);
    assertThat(refundStatus(refundId)).isEqualTo("FAILED");
  }

  @Test
  void 다시_열기와_직접_처리는_결제담당만_할_수_있고_정책_외_보상_승인자는_직접_처리할_수_없다() throws Exception {
    Cookie support = sessionOf(operator("김지원", OperatorRole.SUPPORT));
    for (String path : new String[] {"/1/reopen", "/1/resolve-manually"}) {
      assertError(post(REFUNDS + path, "{}", null), ErrorCode.UNAUTHENTICATED);
      assertError(post(REFUNDS + path, "{}", support), ErrorCode.FORBIDDEN);
    }

    long invoiceId = invoice("PAID", 30_000);
    attempt(invoiceId, 1, "SUCCESS", "ORDER-R6", Instant.now());
    stepUp(billingSession);
    long policy = refund(invoiceId, "POLICY_COMPENSATION", "POLICY_COMPENSATION", null);
    post(
            REFUNDS + "/" + policy + "/review",
            "{\"decision\":\"APPROVE\",\"reasonEventId\":\"5\"}",
            billingSession)
        .andExpect(status().isOk());
    stepUp(billing2Session);
    paymentGateway.respondToCancelWith(PaymentStatus.FAILED);
    post(REFUNDS + "/" + policy + "/execute", "", billing2Session)
        .andExpect(jsonPath("$.status").value("FAILED"));
    stepUp(billingSession);

    assertError(
        post(REFUNDS + "/" + policy + "/resolve-manually", RESOLVE_BODY, billingSession),
        ErrorCode.SELF_APPROVAL_FORBIDDEN);
    assertError(
        post(REFUNDS + "/999999/reopen", reopenBody(true), billingSession),
        ErrorCode.RESOURCE_NOT_FOUND);
    post(REFUNDS + "/" + policy + "/resolve-manually", RESOLVE_BODY, billing2Session)
        .andExpect(status().isOk());
  }

  @Test
  void 같은_실패_환불을_동시에_다시_열어도_한_번만_열리고_PG_취소는_한_번만_나간다() throws Exception {
    long invoiceId = invoice("PAID", 30_000);
    long refundId = failedRefund(invoiceId, "ORDER-R7");
    stepUp(billing2Session);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Callable<Integer> reopen =
          () ->
              post(REFUNDS + "/" + refundId + "/reopen", reopenBody(true), billing2Session)
                  .andReturn()
                  .getResponse()
                  .getStatus();
      var first = pool.submit(reopen);
      var second = pool.submit(reopen);
      assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 409);
    } finally {
      pool.shutdownNow();
    }
    assertThat(auditCount("REFUND_REOPENED")).isEqualTo(1);
    post(REFUNDS + "/" + refundId + "/execute", "", billing2Session)
        .andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(paymentGateway.cancels()).hasSize(2);
    assertThat(invoiceStatus(invoiceId)).isEqualTo("FULLY_REFUNDED");
  }
}
