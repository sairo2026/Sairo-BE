package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.SubprocessingConsentCopy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.privacy.subprocessing-consent.enabled=true",
      "sairo.privacy.subprocessing-consent.customer-email-gate=true"
    })
class CustomerEmailConsentGateIntegrationTest extends VisitIntegrationTestBase {

  private static final String CONSENT_URL = "/api/offices/current/subprocessing-consent";
  private static final String EMAIL = "gate-customer@example.test";
  private static final String OTHER_EMAIL = "gate-other@example.test";

  private record Office(Cookie owner, String token, long customerId) {}

  @BeforeEach
  void publishConsentDocuments() {
    long operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('gate-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
    for (String docType : List.of("PROCESSING_OUTSOURCING", "SUBPROCESSORS")) {
      jdbcTemplate.update(
          "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
              + " requires_consent, effective_at, published_at, created_by_operator_id,"
              + " reviewed_by_operator_id, published_by_operator_id) VALUES (?, '2.0',"
              + " 'PUBLISHED', ?, '요약', true, now() - interval '2 hours', now(), ?, ?, ?)",
          docType,
          docType + " 2.0 본문",
          operatorId,
          operatorId,
          operatorId);
    }
  }

  private Office office(String email) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customerId =
        createCustomer(cookie, "Gate QA", "010-5555-6666", owner.membership().getId());
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", email, customerId);
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(cookie, customerId, null, start, start.plusDays(3), newProperty(cookie))
            .get("coordinationId")
            .longValue();
    return new Office(cookie, issueToken(cookie, coordinationId), customerId);
  }

  private static String otpUrl(String token) {
    return "/api/public/customer-visit-links/" + token + "/portal/otp";
  }

  private static String consentBody(String purposes) {
    return "{\"noticeVersion\":\"2.0\",\"providerListVersion\":\"2.0\",\"copyVersion\":\""
        + SubprocessingConsentCopy.VERSION
        + "\",\"purposeCodes\":"
        + purposes
        + "}";
  }

  private void consent(Cookie owner, String purposes) throws Exception {
    mockMvc
        .perform(jsonPostAs(CONSENT_URL, consentBody(purposes), owner))
        .andExpect(status().isOk());
  }

  private long mailsTo(String email) {
    return mailSender.sent().stream().filter(message -> email.equals(message.to())).count();
  }

  @Test
  void 동의_기록이_없는_사무소의_고객에게는_인증번호_메일을_보내지_않는다() throws Exception {
    Office office = office(EMAIL);

    assertError(
        mockMvc.perform(jsonPostAs(otpUrl(office.token()), "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);

    assertThat(mailsTo(EMAIL)).isZero();
  }

  @Test
  void 필수만_동의하고_선택_동의가_없으면_거절하고_둘_다_동의하면_보낸다() throws Exception {
    Office office = office(EMAIL);
    consent(office.owner(), "[\"SERVICE_INFRA\"]");
    assertError(
        mockMvc.perform(jsonPostAs(otpUrl(office.token()), "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(mailsTo(EMAIL)).isZero();

    consent(office.owner(), "[\"SERVICE_INFRA\",\"CUSTOMER_EMAIL_VERIFICATION\"]");
    mockMvc.perform(jsonPostAs(otpUrl(office.token()), "{}", null)).andExpect(status().isOk());
    assertThat(mailsTo(EMAIL)).isEqualTo(1);
  }

  @Test
  void 철회하면_다음_발송부터_거절하고_다시_동의하면_보낸다() throws Exception {
    Office office = office(EMAIL);
    consent(office.owner(), "[\"SERVICE_INFRA\",\"CUSTOMER_EMAIL_VERIFICATION\"]");
    mockMvc.perform(jsonPostAs(otpUrl(office.token()), "{}", null)).andExpect(status().isOk());
    assertThat(mailsTo(EMAIL)).isEqualTo(1);

    mockMvc
        .perform(
            jsonPostAs(
                CONSENT_URL + "/withdrawals",
                "{\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
                office.owner()))
        .andExpect(status().isOk());
    assertError(
        mockMvc.perform(jsonPostAs(otpUrl(office.token()), "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(mailsTo(EMAIL)).isEqualTo(1);
  }

  @Test
  void 다른_사무소의_동의로는_열리지_않고_인증번호는_저장된_고객_이메일로만_간다() throws Exception {
    Office consented = office(EMAIL);
    Office notConsented = office(OTHER_EMAIL);
    consent(consented.owner(), "[\"SERVICE_INFRA\",\"CUSTOMER_EMAIL_VERIFICATION\"]");

    assertError(
        mockMvc.perform(jsonPostAs(otpUrl(notConsented.token()), "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(
            jsonPostAs(
                otpUrl(consented.token()),
                "{\"email\":\"attacker@example.test\",\"to\":\"attacker@example.test\"}",
                null))
        .andExpect(status().isOk());

    assertThat(mailsTo(EMAIL)).isEqualTo(1);
    assertThat(mailsTo(OTHER_EMAIL)).isZero();
    assertThat(mailsTo("attacker@example.test")).isZero();
    List<MailMessage> sent = mailSender.sent();
    assertThat(sent).hasSize(1);
  }

  @Test
  void 수탁사_목록이_새_버전이_되면_기존_동의로는_발송하지_않는다() throws Exception {
    Office office = office(EMAIL);
    consent(office.owner(), "[\"SERVICE_INFRA\",\"CUSTOMER_EMAIL_VERIFICATION\"]");
    long operatorId =
        jdbcTemplate.queryForObject("SELECT id FROM operator_account LIMIT 1", Long.class);
    jdbcTemplate.update(
        "INSERT INTO policy_document (doc_type, version, status, body, change_summary,"
            + " requires_consent, effective_at, published_at, created_by_operator_id,"
            + " reviewed_by_operator_id, published_by_operator_id) VALUES ('SUBPROCESSORS',"
            + " '3.0', 'PUBLISHED', '새 목록', '요약', true, now() - interval '1 hour', now(), ?,"
            + " ?, ?)",
        operatorId,
        operatorId,
        operatorId);

    assertError(
        mockMvc.perform(jsonPostAs(otpUrl(office.token()), "{}", null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(mailsTo(EMAIL)).isZero();
  }
}
