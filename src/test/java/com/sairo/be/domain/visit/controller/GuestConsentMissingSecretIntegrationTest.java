package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.regex.Pattern;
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

  @Test
  void 키가_없어_세션을_만들_수_없으면_인증번호를_소모하지_않고_닫는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie staff = cookieOf(owner);
    long customerId = createCustomer(staff, "키 QA", "010-7777-1011", owner.membership().getId());
    jdbcTemplate.update(
        "UPDATE customer SET email = ? WHERE id = ?", "missing-key@example.test", customerId);
    LocalDate start = today().plusDays(10);
    long coordinationId =
        createCoordination(staff, customerId, null, start, start.plusDays(3), newProperty(staff))
            .get("coordinationId")
            .longValue();
    String token = issueToken(staff, coordinationId);
    mockMvc
        .perform(
            jsonPostAs("/api/public/customer-visit-links/" + token + "/portal/otp", "{}", null))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
    var matcher =
        Pattern.compile("([0-9]{6})")
            .matcher(mailSender.sent().get(mailSender.sent().size() - 1).body());
    assertThat(matcher.find()).isTrue();
    String verify = "/api/public/customer-visit-links/" + token + "/portal/verify";
    String body = "{\"code\":\"" + matcher.group(1) + "\"}";

    assertError(mockMvc.perform(jsonPostAs(verify, body, null)), ErrorCode.FEATURE_NOT_OPEN);
    assertError(mockMvc.perform(jsonPostAs(verify, body, null)), ErrorCode.FEATURE_NOT_OPEN);
  }
}
