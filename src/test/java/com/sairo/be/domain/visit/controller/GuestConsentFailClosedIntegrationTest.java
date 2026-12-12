package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.GuestConsentCopy;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.privacy.guest-consent.enabled=true",
      "sairo.privacy.guest-consent.subject-hmac-secret=guest-consent-test-subject-secret-0123456789",
      "sairo.privacy.subprocessing-consent.enabled=true"
    })
class GuestConsentFailClosedIntegrationTest extends VisitIntegrationTestBase {

  @Test
  void 수탁사_목록_버전이_없으면_이메일_인증_동의_기록을_막고_기록이_생기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "폐쇄 QA", "010-7777-9999", owner.membership().getId());
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    String token = issueToken(staff, coordinationId);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + token + "/consents",
                "{\"noticeVersion\":\""
                    + NOTICE_VERSION
                    + "\",\"copyVersion\":\""
                    + GuestConsentCopy.EMAIL_VERSION
                    + "\",\"purposeCodes\":[\"CUSTOMER_EMAIL_VERIFICATION\"]}",
                null)),
        ErrorCode.FEATURE_NOT_OPEN);

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM guest_privacy_consent_event", Long.class))
        .isZero();
  }
}
