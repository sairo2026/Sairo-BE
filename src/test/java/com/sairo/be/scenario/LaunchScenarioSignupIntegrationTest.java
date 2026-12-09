package com.sairo.be.scenario;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.dto.request.FirstPaymentRequest;
import com.sairo.be.domain.billing.service.BillingJobService;
import com.sairo.be.domain.billing.service.FlatRateQuoteService.PlanCode;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ConsentRequest;
import com.sairo.be.domain.billing.service.LaunchPaidPromotionService.ContractRequest;
import com.sairo.be.domain.billing.service.LiveChargingGuard;
import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.global.config.BillingProperties;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.PaymentGateway;
import com.sairo.be.global.port.stub.StubPaymentGateway;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 개발플로우 4장 시나리오 ①을 실제 엔드포인트로 잇는 출시 검증 시험이다. */
@IntegrationTest
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@Import(LaunchScenarioSignupIntegrationTest.IsolatedChargingGuard.class)
class LaunchScenarioSignupIntegrationTest extends OpsIntegrationTestBase {

  private static final String EMAIL = "launch-owner@example.com";
  private static final String PHONE = "010-3333-4444";
  private static final long ALLOWED_OFFICE = 903001L;
  private static final String PROMOTION = "/api/subscriptions/launch-paid-promotion";
  private static final String CURRENT = "/api/subscriptions/current";
  private static final String KEY_SESSION = "/api/subscriptions/billing-key/session";
  private static final String FIRST_PAYMENT = "/api/subscriptions/first-payment";
  private static final byte[] PDF = "%PDF-1.4 evidence".getBytes(StandardCharsets.ISO_8859_1);
  private static final String[] EVIDENCE = {
    "BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION"
  };
  private static final String[] CHECKLIST = {
    "REVISION_MATCH",
    "SOURCE_VERIFIED",
    "REGISTRATION_RELATION",
    "QUALIFICATION_EDUCATION",
    "EMPLOYMENT_ROSTER"
  };

  @Autowired private StubPaymentGateway paymentGateway;
  @Autowired private List<PaymentGateway> gateways;
  @Autowired private BillingJobService billingJobs;
  @Autowired private ObjectMapper objectMapper;

  @DynamicPropertySource
  static void testOfficeOnly(DynamicPropertyRegistry properties) {
    properties.add("server.address", () -> "127.0.0.1");
    properties.add("server.port", () -> 18089);
    properties.add("sairo.billing.legacy-purchase-enabled", () -> false);
    properties.add("sairo.billing.launch-paid-promotion-enabled", () -> false);
    properties.add("sairo.billing.public-live-billing-enabled", () -> false);
    properties.add(
        "sairo.billing.launch-paid-promotion-test-office-ids", () -> Long.toString(ALLOWED_OFFICE));
    properties.add("sairo.billing.charging-started", () -> true);
    properties.add("sairo.toss.live-routing-enabled", () -> false);
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class IsolatedChargingGuard {
    @Bean
    @Primary
    LiveChargingGuard isolatedLiveChargingGuard(BillingProperties properties, Clock clock) {
      return new LiveChargingGuard(
          properties, "", "synthetic-guard-key", clock, false, List.of(ALLOWED_OFFICE));
    }
  }

  private static String registrationBody(String license, String businessNumber) {
    return "{\"entityType\":\"INDIVIDUAL\",\"registrationAuthority\":\"서울특별시 종로구\","
        + "\"realEstateLicenseNumber\":\""
        + license
        + "\",\"businessRegistrationNumber\":\""
        + businessNumber
        + "\","
        + "\"requestedOfficeName\":\"사이로공인중개사\",\"requestedRepresentativeName\":\"홍대표\","
        + "\"requestedRepresentativePhone\":\"02-123-4567\",\"requestedAddress\":\"서울 종로구 1\","
        + "\"applicantRegistrationRelation\":\"REPRESENTATIVE\"}";
  }

  private MockMultipartHttpServletRequestBuilder evidence(long registrationId, Cookie cookie) {
    MockMultipartHttpServletRequestBuilder builder =
        multipart("/api/office-registrations/{id}/evidence", registrationId);
    for (String type : EVIDENCE) {
      builder.param("evidenceType", type);
      builder.file(new MockMultipartFile("file", type + ".pdf", "application/pdf", PDF));
    }
    builder.cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE), cookie);
    builder.header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
    return builder;
  }

  private String checklistBody() {
    StringBuilder items = new StringBuilder();
    for (String code : CHECKLIST) {
      if (items.length() > 0) {
        items.append(',');
      }
      items.append("{\"itemCode\":\"").append(code).append("\",\"checked\":true}");
    }
    return "{\"items\":[" + items + "]}";
  }

  private long count(String sql, Object... args) {
    Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
    return value == null ? 0 : value;
  }

  @Test
  void 시나리오1_이메일_가입_사무소_등록_신청_운영자_승인_뒤_로그인하면_대표로_들어간다() throws Exception {
    long trialEvent =
        new BillingFixtures(jdbcTemplate)
            .trialEvent(
                "GENERAL",
                "DURATION",
                Instant.now().minus(Duration.ofDays(1)),
                Instant.now().plus(Duration.ofDays(30)),
                null,
                "ACTIVE");

    ApprovedOffice office = signupAndApprove(EMAIL, PHONE, "LAUNCH-1", "1234567890", AccessCondition.ACTIVE);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT status, trial_event_id FROM subscription WHERE office_id = ?", office.id()))
        .containsEntry("status", "TRIAL")
        .containsEntry("trial_event_id", trialEvent);
  }

  @Test
  void approvedNewOfficeCanPayOnlyTheConsentedPersonalOfferAndCancel() throws Exception {
    assertThat(
            count(
                "SELECT max(version::int) FROM flyway_schema_history WHERE success AND version IS NOT NULL"))
        .isEqualTo(68L);
    assertThat(gateways).containsExactly(paymentGateway);
    paymentGateway.reset();
    publishPreviewPricesAndPolicy();
    jdbcTemplate.queryForObject(
        "SELECT setval(pg_get_serial_sequence('office', 'id'), ?, false)",
        Long.class,
        ALLOWED_OFFICE);
    ApprovedOffice allowed = signupAndApprove(EMAIL, PHONE, "LAUNCH-1", "1234567890", AccessCondition.VERIFIED_UNPAID);
    ApprovedOffice other =
        signupAndApprove("launch-other@example.com", "010-3333-4455", "LAUNCH-2", "1234567891", AccessCondition.VERIFIED_UNPAID);
    assertThat(allowed.id()).isEqualTo(ALLOWED_OFFICE);
    assertThat(other.id()).isNotEqualTo(allowed.id());
    var allowedSession = allowed.session();
    var otherSession = other.session();
    mockMvc
        .perform(get(CURRENT).cookie(allowedSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PRE_PAYMENT"))
        .andExpect(jsonPath("$.nextChargeAmount").doesNotExist())
        .andExpect(jsonPath("$.readiness.legacyPurchaseConsentAvailable").value(false));
    mockMvc
        .perform(get(PROMOTION).param("planCode", "PERSONAL").cookie(otherSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.unavailableReason").value("FEATURE_OFF"));
    grantStepUp(otherSession);
    assertError(
        mockMvc.perform(jsonPost(KEY_SESSION, "{}", otherSession)), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();

    JsonNode offer =
        AuthFlowSupport.json(
                mockMvc
                    .perform(get(PROMOTION).param("planCode", "PERSONAL").cookie(allowedSession))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("ELIGIBLE"))
                    .andExpect(jsonPath("$.offer.monthlyAmountWon").value(39000))
                    .andExpect(jsonPath("$.offer.firstPaymentAmountWon").value(19500))
                    .andReturn())
            .get("offer");
    ContractRequest confirmed =
        new ContractRequest(
            PlanCode.PERSONAL,
            offer.get("policyRevisionId").asLong(),
            39000L,
            19500L,
            offer.get("discountPercent").asInt(),
            offer.get("freeMonths").asInt(),
            offer.get("memberLimit").asInt(),
            offer.get("termsVersion").asString(),
            offer.get("termsContentHash").asString(),
            offer.get("statementHash").asString(),
            true);
    String contractBody = objectMapper.writeValueAsString(confirmed);
    assertError(
        mockMvc.perform(jsonPost(PROMOTION + "/contract", contractBody, otherSession)),
        ErrorCode.FEATURE_NOT_OPEN);
    JsonNode contracted =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPost(PROMOTION + "/contract", contractBody, allowedSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CARD_REQUIRED"))
                .andReturn());
    UUID contractId = UUID.fromString(contracted.get("contract").get("contractId").asString());
    FirstPaymentRequest payment =
        new FirstPaymentRequest(
            contractId, contracted.get("contract").get("priceRevision").asInt(), 19500L);
    String paymentBody = objectMapper.writeValueAsString(payment);
    assertError(
        mockMvc.perform(jsonPost(FIRST_PAYMENT, paymentBody, otherSession)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(jsonPost(FIRST_PAYMENT, paymentBody, allowedSession)),
        ErrorCode.FEATURE_NOT_OPEN);

    assertThat(paymentGateway.charges()).isEmpty();
    browserPhase("blocked", payment);
    grantStepUp(allowedSession);
    JsonNode cardSession =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPost(KEY_SESSION, "{}", allowedSession))
                .andExpect(status().isOk())
                .andReturn());
    mockMvc
        .perform(
            jsonPost(
                "/api/subscriptions/billing-key",
                objectMapper.writeValueAsString(
                    Map.of(
                        "authKey",
                        "auth-key-1",
                        "customerKey",
                        cardSession.get("customerKey").asString(),
                        "cardNoticeVersion",
                        BillingFixtures.CARD_NOTICE_VERSION)),
                allowedSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.registered").value(true));
    assertError(
        mockMvc.perform(jsonPost(FIRST_PAYMENT, paymentBody, allowedSession)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(paymentGateway.charges()).isEmpty();
    assertThat(count("SELECT count(*) FROM billing_invoice")).isZero();
    JsonNode consent =
        AuthFlowSupport.json(
                mockMvc.perform(get(PROMOTION).cookie(allowedSession))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("READY_FOR_CONSENT"))
                    .andReturn())
            .get("consent");
    ConsentRequest accepted =
        new ConsentRequest(
            contractId,
            consent.get("termsVersion").asString(),
            39000L,
            19500L,
            consent.get("statementHash").asString(),
            true);
    mockMvc
        .perform(
            jsonPost(
                PROMOTION + "/consent", objectMapper.writeValueAsString(accepted), allowedSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.state").value("READY_FOR_FIRST_PAYMENT"));
    assertThat(paymentGateway.charges()).isEmpty();
    browserPhase("charge", payment);
    mockMvc
        .perform(get("/api/auth/context").cookie(allowedSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accessCondition").value(AccessCondition.ACTIVE.name()));
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(paymentGateway.charges().getFirst().amount()).isEqualTo(19500L);
    assertThat(
            count(
                "SELECT count(*) FROM billing_invoice WHERE office_id = ? AND status = 'PAID' AND amount = 19500",
                allowed.id()))
        .isEqualTo(1);

    grantStepUp(allowedSession);
    JsonNode cancelled =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPost("/api/subscriptions/cancel", "{}", allowedSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.effectiveAt").exists())
                .andReturn());
    browserPhase("cancellation", payment);
    OffsetDateTime cancellation = OffsetDateTime.parse(cancelled.get("effectiveAt").asString());
    billingJobs.runRenewals(cancellation.plusSeconds(1).toInstant());
    assertThat(paymentGateway.charges()).hasSize(1);
    mockMvc
        .perform(get(CURRENT).cookie(allowedSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("ENDED"));
    billingJobs.runRenewals(cancellation.plusMonths(4).toInstant());
    assertThat(paymentGateway.charges()).hasSize(1);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE office_id = ?", allowed.id()))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE office_id = ?", other.id()))
        .isZero();
  }

  private ApprovedOffice signupAndApprove(
      String email, String phone, String license, String businessNumber,
      AccessCondition expectedAfterApproval) throws Exception {
    String emailTicket = flow.sendAndVerifyEmail(email);
    String phoneTicket = flow.sendAndVerifyPhone(phone);
    MvcResult signup =
        mockMvc
            .perform(
                jsonPost(
                    "/api/auth/signup/email",
                    signupBody(emailTicket, phoneTicket, PASSWORD, "홍대표", requiredTerms())))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.accessCondition").value("PRE_VERIFICATION"))
            .andReturn();
    Cookie applicant = AuthFlowSupport.sessionCookie(signup);
    assertThat(applicant).isNotNull();
    long userId = count("SELECT id FROM app_user WHERE email = ?", email);

    // 2. 사무소 등록 신청 작성과 증빙 제출
    long registrationId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPost(
                            "/api/office-registrations",
                            registrationBody(license, businessNumber),
                            applicant))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.status").value("DRAFT"))
                    .andReturn())
            .get("registrationId")
            .longValue();
    mockMvc
        .perform(evidence(registrationId, applicant))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));
    mockMvc
        .perform(get("/api/auth/context").cookie(applicant))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.accessCondition").value("OFFICE_UNDER_REVIEW"))
        .andExpect(jsonPath("$.pendingRegistrationId").value(registrationId))
        .andExpect(jsonPath("$.officeId").doesNotExist());
    mockMvc
        .perform(get("/api/offices/current").cookie(applicant))
        .andExpect(status().isForbidden());

    // 3. 심사 운영자가 목록에서 신청을 찾고 확인 항목을 채운 뒤 승인
    Operator reviewer = createOperator("launch-review-" + license, "김심사", OperatorRole.REVIEW);
    Cookie review = operatorSession(reviewer);
    mockMvc
        .perform(get("/api/ops/office-registrations").cookie(review))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].registrationId").value(registrationId))
        .andExpect(jsonPath("$.items[0].status").value("PENDING_REVIEW"));
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                put("/api/ops/office-registrations/" + registrationId + "/checklist")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(checklistBody())
                    .cookie(review)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.canApprove").value(true));
    long officeId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPost(
                            "/api/ops/office-registrations/" + registrationId + "/approve",
                            "",
                            review))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("APPROVED"))
                    .andReturn())
            .get("officeId")
            .longValue();

    Map<String, Object> membership =
        jdbcTemplate.queryForMap(
            "SELECT role, status, user_id FROM office_membership WHERE office_id = ?", officeId);
    assertThat(membership)
        .containsEntry("role", "OWNER")
        .containsEntry("status", "APPROVED")
        .containsEntry("user_id", userId);
    assertThat(
            count(
                "SELECT count(DISTINCT to_status) FROM office_registration_status_history WHERE"
                    + " registration_id = ?"
                    + " AND to_status IN ('DRAFT', 'PENDING_REVIEW', 'APPROVED')",
                registrationId))
        .isEqualTo(3);
    assertThat(
            count(
                "SELECT count(*) FROM ops_audit_log WHERE action_type ="
                    + " 'OFFICE_REGISTRATION_APPROVED' AND operator_account_id = ?",
                reviewer.id()))
        .isEqualTo(1);

    // 4. 로그아웃 뒤 이메일 로그인하면 승인된 사무소의 대표로 판정된다
    mockMvc
        .perform(jsonPost("/api/auth/logout", "", applicant))
        .andExpect(status().is2xxSuccessful());
    MvcResult login =
        mockMvc
            .perform(
                jsonPost(
                    "/api/auth/login",
                    "{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.officeId").value(officeId))
            .andReturn();
    Cookie session = AuthFlowSupport.sessionCookie(login);
    mockMvc
        .perform(get("/api/auth/context").cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.officeId").value(officeId))
        .andExpect(jsonPath("$.role").value("OWNER"))
        .andExpect(jsonPath("$.accessCondition").value(expectedAfterApproval.name()))
        .andExpect(jsonPath("$.pendingRegistrationId").doesNotExist());
    mockMvc
        .perform(get("/api/offices/current").cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("사이로공인중개사"));
    assertThat(count("SELECT count(*) FROM login_history WHERE user_id = ?", userId)).isPositive();
    return new ApprovedOffice(officeId, session);
  }

  private void browserPhase(String phase, FirstPaymentRequest payment) throws Exception {
    Path frontend = Path.of(System.getenv("PILOT_BROWSER_FE_CHECKOUT")).toAbsolutePath();
    Path probe = Path.of("src/test/resources/perf/pilot-billing-browser-proof.cjs").toAbsolutePath();
    Process process =
        new ProcessBuilder("node", probe.toString(), frontend.toString(), phase)
            .inheritIO()
            .redirectInput(ProcessBuilder.Redirect.PIPE)
            .start();
    try {
      try (var input = process.getOutputStream()) {
        input.write(objectMapper.writeValueAsBytes(Map.of(
            "email", EMAIL, "password", PASSWORD, "payment", payment)));
      }
      assertThat(process.waitFor(2, TimeUnit.MINUTES)).isTrue();
      assertThat(process.exitValue()).isZero();
    } finally {
      if (process.isAlive()) {
        process.destroy();
      }
    }
  }

  private void publishPreviewPricesAndPolicy() {
    var fixtures = new BillingFixtures(jdbcTemplate);
    fixtures.purchaseTerms(BillingFixtures.PURCHASE_TERMS_VERSION);
    fixtures.cardNoticeTerms(BillingFixtures.CARD_NOTICE_VERSION);
    jdbcTemplate.update(
        """
        INSERT INTO billing_flat_rate_price_version
            (plan_code, revision, member_limit, displayed_monthly_amount_won, vat_included,
             vat_rate_bp, terms_code, terms_version, terms_content_hash, effective_at, approval_reference)
        SELECT p.code, 1, p.member_limit, p.monthly_amount_won, true, 1000, t.terms_code,
               t.terms_version, t.content_hash, greatest(t.effective_at, now() - interval '1 minute'),
               'QA-PRICE'
          FROM billing_seat_plan p CROSS JOIN terms_catalog t
         WHERE p.code IN ('PERSONAL', 'PRO', 'BUSINESS') AND t.terms_code = 'SUBSCRIPTION_PURCHASE'
        """);
    jdbcTemplate.execute(
        "ALTER TABLE billing_launch_paid_promotion_policy_revision DISABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    try {
      jdbcTemplate.update(
          """
          INSERT INTO billing_launch_paid_promotion_policy_revision
              (program_code, action, effective_at, application_starts_at, application_ends_at,
               first_payment_discount_percent, free_months_after_first_payment, eligible_plan_codes,
               exclude_special_targets, public_visible, public_title, public_description,
               evidence_reference, proposed_at, approved_at)
          VALUES (?, 'SCHEDULE', now() - interval '2 days', now() - interval '1 day',
                  now() + interval '30 days', 50, 3, ARRAY['PERSONAL', 'PRO', 'BUSINESS'],
                  true, false, '시험 요금제', '시험 첫 달 반값과 3개월 무료',
                  'REPRESENTATIVE_DIRECTIVE_20261206', now(), now())
          """,
          LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM);
    } finally {
      jdbcTemplate.execute(
          "ALTER TABLE billing_launch_paid_promotion_policy_revision ENABLE TRIGGER billing_guard_launch_paid_promotion_policy_revision");
    }
  }

  private record ApprovedOffice(long id, Cookie session) {}
}
