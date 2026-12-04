package com.sairo.be.global.security.access;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class LaunchAccessIntegrationTest extends VisitIntegrationTestBase {

  @DynamicPropertySource
  static void closeUnapprovedFeatures(DynamicPropertyRegistry registry) {
    registry.add("sairo.launch.member-signup", () -> false);
    registry.add("sairo.launch.office-admission", () -> false);
    registry.add("sairo.launch.customer-intake", () -> false);
    registry.add("sairo.launch.customer-email-verification", () -> false);
  }

  @Test
  void closedSignupDoesNotSendMailOrSmsAndExistingAccountCanLogInAndRecover() throws Exception {
    String email = "launch-check@example.test";
    String emailBody = "{\"email\":\"" + email + "\"}";
    mockMvc
        .perform(get("/api/public/launch-availability"))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.memberSignup").value(false))
        .andExpect(jsonPath("$.officeAdmission").value(false))
        .andExpect(jsonPath("$.customerIntake").value(false))
        .andExpect(jsonPath("$.customerEmailVerification").value(false));
    mockMvc
        .perform(
            jsonPost(
                "/api/auth/signup/email/verification", "{\"email\":\"unregistered@example.test\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    assertError(
        mockMvc.perform(jsonPost("/api/auth/signup/email", "{}")), ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(
            jsonPost(
                "/api/auth/phone-verification",
                "{\"phone\":\"01023456789\",\"purpose\":\"SIGNUP\"}"))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    assertThat(mailSender.sent()).isEmpty();
    assertThat(smsSender.sent()).isEmpty();

    saveEmailUser(email, null);
    mockMvc
        .perform(jsonPost("/api/auth/signup/email/verification", emailBody))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.accepted").value(true));
    String ticket =
        json(mockMvc
                .perform(
                    jsonPost(
                        "/api/auth/signup/email/verify",
                        "{\"token\":" + quote(flow.lastMailToken(email)) + "}"))
                .andExpect(status().isOk())
                .andReturn())
            .get("verifiedEmailTicket")
            .asText();
    mockMvc
        .perform(get("/api/auth/recovery-options").param("verifiedEmailTicket", ticket))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.existingAccountFound").value(true));
    var session = login(email, PASSWORD);
    mockMvc.perform(get("/api/me").cookie(session)).andExpect(status().isOk());
    assertError(
        mockMvc.perform(jsonPost("/api/office-registrations", "{}", session)),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(jsonPost("/api/auth/password/reset-request", emailBody))
        .andExpect(status().isOk());
    assertThat(mailSender.sent()).hasSize(2);
  }

  @Test
  void kakaoDoesNotCreatePendingAccountWhenClosedAndExistingAccountStillLogsIn() throws Exception {
    String providerKey = "6001931";
    var start = flow.startKakao("/api/auth/kakao/start", null);
    mockMvc
        .perform(
            get("/api/auth/kakao/callback")
                .cookie(start.cookie())
                .param("code", providerKey)
                .param("state", start.state()))
        .andExpect(status().is3xxRedirection())
        .andExpect(
            header()
                .string(
                    "Location", org.hamcrest.Matchers.endsWith("/login?error=FEATURE_NOT_OPEN")));
    assertThat(appUserRepository.findByKakaoProviderKey(providerKey)).isEmpty();

    var existing = AppUserBuilder.anAppUser().kakaoProviderKey(providerKey).build();
    existing.completeKakaoSignup("QA returning member", "010-0000-0193", null, null);
    appUserRepository.saveAndFlush(existing);
    var returning = flow.startKakao("/api/auth/kakao/start", null);
    mockMvc
        .perform(
            get("/api/auth/kakao/callback")
                .cookie(returning.cookie())
                .param("code", providerKey)
                .param("state", returning.state()))
        .andExpect(status().is3xxRedirection())
        .andExpect(header().string("Location", org.hamcrest.Matchers.endsWith("/office/start")));
  }

  @Test
  void existingVisitLinkStillAcceptsTimesWhileExternalEmailAndNewCustomerIntakeAreBlocked()
      throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var session = cookieOf(owner);
    assertError(
        mockMvc.perform(jsonPostAs("/api/customers", "{}", session)), ErrorCode.FEATURE_NOT_OPEN);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "QA Guest");
    assertError(
        mockMvc.perform(jsonPatchAs("/api/customers/" + customer, "{}", session, 1)),
        ErrorCode.FEATURE_NOT_OPEN);
    long property = newProperty(session);
    assertError(
        mockMvc.perform(jsonPostAs("/api/properties/" + property + "/contracts", "{}", session)),
        ErrorCode.FEATURE_NOT_OPEN);
    jdbcTemplate.update("UPDATE customer SET email = ? WHERE id = ?", "qa@example.test", customer);
    LocalDate start = today().plusDays(10);
    long coordination =
        createCoordination(session, customer, null, start, start.plusDays(10), property)
            .get("coordinationId")
            .longValue();
    String link = "/api/public/customer-visit-links/" + issueToken(session, coordination);
    assertError(mockMvc.perform(jsonPost(link + "/portal/otp", "{}")), ErrorCode.FEATURE_NOT_OPEN);
    assertThat(mailSender.sent()).isEmpty();
    String availableTimes =
        """
        {"acknowledgedNoticeVersion":"%s","timeSlots":[
          {"startsAt":"%sT10:00:00+09:00","endsAt":"%sT12:00:00+09:00"}
        ]}
        """
            .formatted(NOTICE_VERSION, start, start);
    mockMvc
        .perform(jsonPostAs(link + "/available-times", availableTimes, null))
        .andExpect(status().isOk());
  }
}
