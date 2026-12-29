package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.service.OpsInternalTestService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

@IntegrationTest
class OpsInternalTestIntegrationTest extends OpsConsoleTestBase {

  private static final String ROOT = "/api/ops/billing/internal-test-offices";
  private static final String ANNOTATIONS = "/api/ops/billing/internal-test-annotations";

  @Autowired private OpsInternalTestService internalTests;

  private BillingFixtures fixtures;
  private Cookie billing;
  private TestData.Staff owner;
  private long officeId;
  private long invoiceId;

  @BeforeEach
  void setUp() {
    fixtures = new BillingFixtures(jdbcTemplate);
    billing = sessionOf(operator("박결제", OperatorRole.BILLING));
    owner = staff(OfficeMembershipRole.OWNER);
    officeId = owner.office().getId();
    ReflectionTestUtils.setField(internalTests, "classifiableOfficeIds", Set.of(officeId));
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    Instant now = Instant.now();
    long subscriptionId =
        fixtures
            .subscription(officeId)
            .status("ACTIVE")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
    long consentId =
        fixtures.consent(subscriptionId, owner.user().getId(), officeId, 33_000, 3_000, 33_000);
    invoiceId =
        fixtures
            .invoice(officeId, subscriptionId, consentId)
            .amount(33_000)
            .status("PAID")
            .period(now.minus(Duration.ofDays(10)), now.plus(Duration.ofDays(20)))
            .insert();
  }

  private String reason() {
    return "{\"reason\":\"대표 시험 사무소\"}";
  }

  @Test
  void 세션이_없으면_401이고_결제담당이_아니면_403이며_재인증이_없으면_쓰기는_401이다() throws Exception {
    Cookie support = sessionOf(operator("김지원", OperatorRole.SUPPORT));
    assertError(mockMvc.perform(get(ROOT)), ErrorCode.UNAUTHENTICATED);
    assertError(mockMvc.perform(get(ROOT).cookie(support)), ErrorCode.FORBIDDEN);
    assertError(post(ROOT + "/" + officeId + "/classify", reason(), support), ErrorCode.FORBIDDEN);
    assertError(
        post(ROOT + "/" + officeId + "/classify", reason(), billing), ErrorCode.STEP_UP_REQUIRED);
    assertThat(count("SELECT count(*) FROM billing_internal_test_office_event")).isZero();
  }

  @Test
  void 분류와_해제는_이력으로만_남고_중복과_없는_사무소는_거절한다() throws Exception {
    stepUp(billing);
    post(ROOT + "/" + officeId + "/classify", reason(), billing)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.internalTest").value(true));
    mockMvc
        .perform(get(ROOT).cookie(billing))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.length()").value(1))
        .andExpect(jsonPath("$[0].officeId").value(officeId));
    assertError(
        post(ROOT + "/" + officeId + "/classify", reason(), billing), ErrorCode.INVALID_TRANSITION);
    assertError(post(ROOT + "/999999/classify", reason(), billing), ErrorCode.RESOURCE_NOT_FOUND);

    post(ROOT + "/" + officeId + "/release", reason(), billing)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.internalTest").value(false));
    mockMvc.perform(get(ROOT).cookie(billing)).andExpect(jsonPath("$.length()").value(0));
    assertError(
        post(ROOT + "/" + officeId + "/release", reason(), billing), ErrorCode.INVALID_TRANSITION);
    post(ROOT + "/" + officeId + "/classify", reason(), billing).andExpect(status().isOk());

    assertThat(count("SELECT count(*) FROM billing_internal_test_office_event")).isEqualTo(3L);
    assertThat(auditCount("INTERNAL_TEST_OFFICE_CLASSIFY")).isEqualTo(2L);
    assertThat(auditCount("INTERNAL_TEST_OFFICE_RELEASE")).isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE id = ? AND status = 'PAID'", invoiceId))
        .isEqualTo(1L);
  }

  @Test
  void 허용_목록에_없는_사무소는_분류할_수_없고_이력도_남지_않는다() throws Exception {
    ReflectionTestUtils.setField(internalTests, "classifiableOfficeIds", Set.of());
    stepUp(billing);

    assertError(post(ROOT + "/" + officeId + "/classify", reason(), billing), ErrorCode.FORBIDDEN);

    assertThat(count("SELECT count(*) FROM billing_internal_test_office_event")).isZero();
  }

  @Test
  void 주석은_분류된_사무소의_자기_거래에만_붙고_원_사유와_원장은_그대로다() throws Exception {
    stepUp(billing);
    String body =
        "{\"targetType\":\"INVOICE\",\"targetId\":" + invoiceId + ",\"note\":\"내부 시험 거래\"}";
    assertError(post(ANNOTATIONS, body, billing), ErrorCode.INVALID_TRANSITION);

    post(ROOT + "/" + officeId + "/classify", reason(), billing).andExpect(status().isOk());
    post(ANNOTATIONS, body, billing)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.targetType").value("INVOICE"));
    assertError(
        post(
            ANNOTATIONS,
            "{\"targetType\":\"INVOICE\",\"targetId\":999999,\"note\":\"x\"}",
            billing),
        ErrorCode.RESOURCE_NOT_FOUND);
    long refundId =
        jdbcTemplate.queryForObject(
            "INSERT INTO refund_request (office_id, invoice_id, reason_code, reason_event_type,"
                + " reason_event_id, status) VALUES (?, ?, 'INCORRECT_CHARGE', 'INVOICE', ?,"
                + " 'RECEIVED') RETURNING id",
            Long.class,
            officeId,
            invoiceId,
            invoiceId);
    post(
            ANNOTATIONS,
            "{\"targetType\":\"REFUND\",\"targetId\":"
                + refundId
                + ",\"note\":\"내부 시험 거래, 원 사유 INCORRECT_CHARGE 유지\"}",
            billing)
        .andExpect(status().isCreated());

    assertThat(count("SELECT count(*) FROM billing_internal_test_annotation")).isEqualTo(2L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reason_code FROM refund_request WHERE id = ?", String.class, refundId))
        .isEqualTo("INCORRECT_CHARGE");
    assertThat(auditCount("INTERNAL_TEST_ANNOTATED")).isEqualTo(2L);

    assertDurable("UPDATE billing_internal_test_annotation SET note = '고침'");
    assertDurable("DELETE FROM billing_internal_test_annotation");
    assertDurable("UPDATE billing_internal_test_office_event SET reason = '고침'");
    assertDurable("DELETE FROM billing_internal_test_office_event");
  }

  @Test
  void 분류된_사무소의_청구서도_운영_원장_조회에는_그대로_보인다() throws Exception {
    stepUp(billing);
    post(ROOT + "/" + officeId + "/classify", reason(), billing).andExpect(status().isOk());

    mockMvc
        .perform(get("/api/ops/billing/invoices").cookie(billing))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[?(@.invoiceId == " + invoiceId + ")]").exists());
  }

  private void closedAttempt(String order, String result, String failureReason) {
    jdbcTemplate.update(
        "INSERT INTO billing_charge_attempt (invoice_id, attempt_no, attempted_at, result,"
            + " failure_reason, pg_order_id, idempotency_key, resolved_at) SELECT ?,"
            + " count(*) + 1, now() - interval '3 days', ?, ?, ?, ?, now() - interval '2 days'"
            + " FROM billing_charge_attempt WHERE invoice_id = ?",
        invoiceId,
        result,
        failureReason,
        order,
        UUID.randomUUID().toString(),
        invoiceId);
  }

  private void approvalFoundAtGateway(String order) {
    jdbcTemplate.update(
        "INSERT INTO billing_reconciliation_entry (business_date, source_type, pg_order_id,"
            + " invoice_id, office_id, pg_amount, status)"
            + " VALUES (current_date, 'PG_QUERY', ?, ?, ?, 33000, 'PG_ONLY')",
        order,
        invoiceId,
        officeId);
  }

  private void resolveByOperator(String order) {
    jdbcTemplate.update(
        "UPDATE billing_reconciliation_entry SET resolved_at = now(),"
            + " resolution_evidence = '확인' WHERE pg_order_id = ?",
        order);
    jdbcTemplate.update(
        "UPDATE billing_charge_attempt SET failure_reason = 'RELEASED_BY_OPERATOR'"
            + " WHERE pg_order_id = ?",
        order);
  }

  private void leaveInvoiceUnpaid() {
    jdbcTemplate.update(
        "UPDATE billing_invoice SET status = 'FAILED', paid_at = NULL WHERE id = ?", invoiceId);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"NOT_FOUND", "CANCELED", "SOMETHING_UNLISTED"})
  void 결과가_불확실하게_닫힌_결제가_있으면_며칠이_지나도_분류와_해제를_거절하고_운영자가_해소하면_허용한다(String failureReason)
      throws Exception {
    stepUp(billing);
    leaveInvoiceUnpaid();
    closedAttempt("ORDER-UNSURE", "FAILED", failureReason);

    assertError(
        post(ROOT + "/" + officeId + "/classify", reason(), billing), ErrorCode.PAYMENT_VERIFYING);
    approvalFoundAtGateway("ORDER-UNSURE");
    assertError(
        post(ROOT + "/" + officeId + "/classify", reason(), billing), ErrorCode.PAYMENT_VERIFYING);
    assertThat(count("SELECT count(*) FROM billing_internal_test_office_event")).isZero();

    resolveByOperator("ORDER-UNSURE");
    post(ROOT + "/" + officeId + "/classify", reason(), billing).andExpect(status().isOk());

    closedAttempt("ORDER-UNSURE-2", "FAILED", failureReason);
    assertError(
        post(ROOT + "/" + officeId + "/release", reason(), billing), ErrorCode.PAYMENT_VERIFYING);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"NOT_FOUND", "CANCELED", "SOMETHING_UNLISTED"})
  void 결제가_끝난_청구서에_남은_옛_불확실한_시도는_분류를_막지_않지만_승인이_발견되면_막는다(String failureReason) throws Exception {
    stepUp(billing);
    closedAttempt("ORDER-UNSURE", "FAILED", failureReason);
    closedAttempt("ORDER-LATER", "SUCCESS", null);

    post(ROOT + "/" + officeId + "/classify", reason(), billing).andExpect(status().isOk());

    approvalFoundAtGateway("ORDER-UNSURE");
    assertError(
        post(ROOT + "/" + officeId + "/release", reason(), billing), ErrorCode.PAYMENT_VERIFYING);
  }

  @Test
  void 확정_거절은_분류를_막지_않지만_그_주문의_승인이_발견되면_해소할_때까지_막는다() throws Exception {
    stepUp(billing);
    closedAttempt("ORDER-DECLINED", "FAILED", "REJECT_CARD_PAYMENT");
    post(ROOT + "/" + officeId + "/classify", reason(), billing).andExpect(status().isOk());

    approvalFoundAtGateway("ORDER-DECLINED");
    assertError(
        post(ROOT + "/" + officeId + "/release", reason(), billing), ErrorCode.PAYMENT_VERIFYING);

    resolveByOperator("ORDER-DECLINED");
    post(ROOT + "/" + officeId + "/release", reason(), billing).andExpect(status().isOk());
  }

  private void assertDurable(String sql) {
    assertThatThrownBy(() -> jdbcTemplate.update(sql))
        .rootCause()
        .isInstanceOfSatisfying(
            SQLException.class,
            failure -> {
              assertThat(failure.getSQLState()).isEqualTo("55000");
              assertThat(failure.getMessage()).contains("durable");
            });
  }
}
