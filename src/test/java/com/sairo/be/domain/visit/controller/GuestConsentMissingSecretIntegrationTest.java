package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.privacy.guest-consent.enabled=true")
class GuestConsentMissingSecretIntegrationTest extends VisitIntegrationTestBase {

  @Test
  void 정보주체_키가_비어_있으면_동의_조회와_기록이_닫힌다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "키 QA", "010-7777-1010", owner.membership().getId());
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    String token = issueToken(staff, coordinationId);

    assertError(
        mockMvc.perform(authedGet("/api/public/customer-visit-links/" + token + "/consents", null)),
        ErrorCode.FEATURE_NOT_OPEN);
  }
}
