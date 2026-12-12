package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class OfficeSubprocessingRestrictionGraceEndedIntegrationTest extends CustomerIntegrationTestBase {

  @DynamicPropertySource
  static void restrictionPolicy(DynamicPropertyRegistry registry) {
    LocalDate today = LocalDate.now();
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> true);
    registry.add(
        "sairo.privacy.subprocessing-consent.post-grace-policy",
        () -> "RESTRICT_NEW_CUSTOMER_DATA_WRITES");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.plusDays(300).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.minusDays(1).toString());
  }

  @Test
  void 이행_기간이_끝난_뒤에는_동의_없는_기존_사무소의_고객_쓰기도_403이다() throws Exception {
    long operatorId =
        jdbcTemplate.queryForObject(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES ('grace-op', '운영자', 'ACTIVE', true, 'x')"
                + " RETURNING id",
            Long.class);
    for (String docType : new String[] {"PROCESSING_OUTSOURCING", "SUBPROCESSORS"}) {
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
    var owner = newStaff(OfficeMembershipRole.OWNER);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/customers",
                customerBody("제한 시험", "010-7777-0004", owner.membership().getId(), ""),
                cookieOf(owner))),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
  }
}
