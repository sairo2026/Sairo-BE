package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.auth.entity.AccessCondition;
import com.sairo.be.domain.auth.entity.AppUser;
import com.sairo.be.domain.auth.service.AccessContextService;
import com.sairo.be.domain.billing.service.LiveBillingOpenings;
import com.sairo.be.domain.legal.entity.LegalNoticeRoute;
import com.sairo.be.domain.legal.service.LegalNoticeCatalog;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

@IntegrationTest
@TestPropertySource(
    properties = {"sairo.internal-test-office.enabled=true", "sairo.legal-notice.enforced=true"})
class InternalTestOfficeApplicationIntegrationTest extends OpsConsoleTestBase {

  private static final String APPLICATION = "/api/me/internal-test-office-application";
  private static final String STAFF = "/api/me/internal-test-office-staff";
  private static final String OPS_INVITATION = "/api/ops/internal-test-office-invitations";
  private static final String OPS_REVIEW = "/api/ops/internal-test-office-applications";
  private static final String MEMBER_INVITE = "/api/offices/current/memberships/invite";
  private static final String TEST_OFFICE_NAME = "합성 내부 시험 사무소";

  @Autowired private AccessContextService access;
  @Autowired private LiveBillingOpenings openings;

  @Test
  void onlyBoundAccountsCanUseTheSeparateAdmissionAndStaffApprovalFlow() throws Exception {
    AppUser applicant = user("owner");
    AppUser targetStaff = user("staff");
    AppUser other = user("other");
    Cookie applicantSession = kakaoSessionFor(applicant);
    Cookie targetStaffSession = kakaoSessionFor(targetStaff);
    Cookie otherSession = kakaoSessionFor(other);
    Cookie reviewer = sessionOf(operator("합성 심사", OperatorRole.REVIEW));
    Cookie billing = sessionOf(operator("합성 결제", OperatorRole.BILLING));
    String invitation =
        """
        {"applicantUserId":%d,"staffUserId":%d,"officeName":"%s"}
        """
            .formatted(applicant.getId(), targetStaff.getId(), TEST_OFFICE_NAME);
    assertError(mockMvc.perform(get(APPLICATION)), ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(get(APPLICATION).cookie(applicantSession)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(post(OPS_INVITATION, invitation, reviewer), ErrorCode.STEP_UP_REQUIRED);
    stepUp(reviewer);
    stepUp(billing);
    assertError(post(OPS_INVITATION, invitation, billing), ErrorCode.FORBIDDEN);
    post(OPS_INVITATION, invitation, reviewer)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("INVITED"))
        .andExpect(jsonPath("$.officeName").value(TEST_OFFICE_NAME));
    post(OPS_INVITATION, invitation, reviewer).andExpect(status().isOk());
    assertThat(auditCount("INTERNAL_TEST_OFFICE_INVITED")).isEqualTo(1);

    assertError(
        mockMvc.perform(get(APPLICATION).cookie(otherSession)), ErrorCode.RESOURCE_NOT_FOUND);
    post(APPLICATION, "{}", applicantSession).andExpect(status().isBadRequest());
    String ownerNotice = "{" + notice(LegalNoticeRoute.OFFICE_REGISTER) + "}";
    post(APPLICATION, ownerNotice, applicantSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PENDING_REVIEW"));
    post(APPLICATION, ownerNotice, applicantSession).andExpect(status().isOk());
    assertThat(
            count(
                "SELECT count(*) FROM legal_notice_confirmation WHERE user_id = ?",
                applicant.getId()))
        .isEqualTo(1);

    long applicationId =
        jdbcTemplate.queryForObject(
            "SELECT id FROM internal_test_office_application WHERE applicant_user_id = ?",
            Long.class,
            applicant.getId());
    String approve = OPS_REVIEW + "/" + applicationId + "/approve";
    Cookie reviewerWithoutMfa = sessionOf(operator("재인증 전", OperatorRole.REVIEW));
    assertError(post(approve, "{}", reviewerWithoutMfa), ErrorCode.STEP_UP_REQUIRED);
    post(approve, "{}", reviewer)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    post(approve, "{}", reviewer).andExpect(status().isOk());
    assertThat(auditCount("INTERNAL_TEST_OFFICE_APPROVED")).isEqualTo(1);

    long officeId =
        jdbcTemplate.queryForObject(
            "SELECT office_id FROM internal_test_office_application WHERE id = ?",
            Long.class,
            applicationId);
    mockMvc
        .perform(get("/api/ops/offices/{officeId}", officeId).cookie(reviewer))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.internalTest").value(true))
        .andExpect(jsonPath("$.officeId").value(officeId))
        .andExpect(jsonPath("$.businessRegistrationNumber").doesNotExist());
    mockMvc
        .perform(get("/api/ops/offices").param("keyword", TEST_OFFICE_NAME).cookie(reviewer))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].officeId").value(officeId))
        .andExpect(jsonPath("$.items[0].internalTest").value(true));
    assertThat(
            count(
                """
                SELECT count(*) FROM office WHERE id = ? AND internal_test_id IS NOT NULL
                  AND registration_authority IS NULL AND real_estate_license_number IS NULL
                  AND business_registration_number IS NULL AND representative_name IS NULL
                  AND representative_phone IS NULL AND address IS NULL
                """,
                officeId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM office_registration WHERE resulting_office_id = ?", officeId))
        .isZero();
    assertThat(count("SELECT count(*) FROM office_membership WHERE office_id = ?", officeId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM billing_internal_test_office_event WHERE office_id = ?",
                officeId))
        .isEqualTo(1);
    assertThat(access.judge(applicant.getId()).accessCondition()).isEqualTo(AccessCondition.ACTIVE);
    mockMvc
        .perform(get("/api/offices/current").cookie(applicantSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.internalTest").value(true));
    mockMvc
        .perform(get("/api/offices/search").param("name", TEST_OFFICE_NAME).cookie(otherSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
    assertError(
        post("/api/offices/" + officeId + "/memberships", "{}", targetStaffSession),
        ErrorCode.RESOURCE_NOT_FOUND);

    String wrongInvite =
        """
        {"email":"%s","role":"STAFF"}
        """
            .formatted(other.getEmail());
    assertError(post(MEMBER_INVITE, wrongInvite, applicantSession), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(mockMvc.perform(get(STAFF).cookie(otherSession)), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(get(STAFF).cookie(targetStaffSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.officeId").value(officeId));

    String staffInvite =
        """
        {"email":"%s","role":"STAFF"}
        """
            .formatted(targetStaff.getEmail());
    post(MEMBER_INVITE, staffInvite, applicantSession)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("PENDING"));
    long staffMembership =
        jdbcTemplate.queryForObject(
            "SELECT id FROM office_membership WHERE office_id = ? AND user_id = ?",
            Long.class,
            officeId,
            targetStaff.getId());
    String commands = "/api/memberships/" + staffMembership;
    String acceptance = "{" + notice(LegalNoticeRoute.INVITE_ACCEPT) + "}";
    assertError(
        post(commands + "/accept-invitation", acceptance, otherSession),
        ErrorCode.RESOURCE_NOT_FOUND);
    post(commands + "/accept-invitation", acceptance, targetStaffSession)
        .andExpect(status().isOk());
    assertThat(
            count(
                """
                SELECT count(*) FROM office_membership
                 WHERE id = ? AND status = 'PENDING' AND invitation_accepted_at IS NOT NULL
                """,
                staffMembership))
        .isEqualTo(1);
    String approval = "{" + notice(LegalNoticeRoute.STAFF_APPROVE) + "}";
    post(commands + "/approve", approval, applicantSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"))
        .andExpect(jsonPath("$.roleGroup").value("STAFF"));

    assertError(
        post(
            "/api/ops/billing/live-billing-offices/" + officeId + "/open",
            "{\"reason\":\"합성 차단 확인\"}",
            billing),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(
            count(
                "SELECT count(*) FROM billing_live_office_opening_event WHERE office_id = ?",
                officeId))
        .isZero();
    assertRegularPriceExcluded(applicantSession);
    Object approvedOffices = ReflectionTestUtils.getField(openings, "internalTestPaymentOfficeIds");
    ReflectionTestUtils.setField(openings, "internalTestPaymentOfficeIds", Set.of(officeId));
    try {
      post(
              "/api/ops/billing/live-billing-offices/" + officeId + "/open",
              "{\"reason\":\"합성 개방 확인\"}",
              billing)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.open").value(true));
      assertRegularPriceExcluded(applicantSession);
    } finally {
      ReflectionTestUtils.setField(openings, "internalTestPaymentOfficeIds", approvedOffices);
    }
    assertThat(
            count("SELECT count(*) FROM billing_flat_rate_contract WHERE office_id = ?", officeId))
        .isZero();
    assertThat(count("SELECT count(*) FROM billing_invoice WHERE office_id = ?", officeId))
        .isZero();
  }

  private void assertRegularPriceExcluded(Cookie owner) throws Exception {
    mockMvc
        .perform(get("/api/subscriptions/flat-rate-contract").cookie(owner))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.generalFirstPaid.available").value(false))
        .andExpect(jsonPath("$.generalFirstPaid.firstPaymentReady").value(false))
        .andExpect(jsonPath("$.generalFirstPaid.reason").value("INTERNAL_TEST_OFFICE"))
        .andExpect(jsonPath("$.generalFirstPaid.nextAction").value("CONTACT_SUPPORT"));
    assertError(
            post(
                "/api/subscriptions/flat-rate-quotes/" + UUID.randomUUID() + "/accept",
                """
                {"totalAmountWon":39000,"termsVersion":"v","termsContentHash":"h","agreed":true}
                """,
                owner),
            ErrorCode.FEATURE_NOT_OPEN)
        .andExpect(jsonPath("$.reason").value("INTERNAL_TEST_OFFICE"))
        .andExpect(jsonPath("$.nextAction").value("CONTACT_SUPPORT"));
    assertError(
            post(
                "/api/subscriptions/flat-rate-contract",
                """
                {"quoteId":"%s","monthlyAmountWon":39000,"vatAmountWon":3545,"memberLimit":1,
                 "confirmed":true}
                """
                    .formatted(UUID.randomUUID()),
                owner),
            ErrorCode.FEATURE_NOT_OPEN)
        .andExpect(jsonPath("$.reason").value("INTERNAL_TEST_OFFICE"))
        .andExpect(jsonPath("$.nextAction").value("CONTACT_SUPPORT"));
    assertError(
            post(
                "/api/subscriptions/flat-rate-paid-conversion",
                """
                {"contractId":"%s","monthlyAmountWon":39000,"vatAmountWon":3545,"memberLimit":1,
                 "confirmed":true}
                """
                    .formatted(UUID.randomUUID()),
                owner),
            ErrorCode.FEATURE_NOT_OPEN)
        .andExpect(jsonPath("$.reason").value("INTERNAL_TEST_OFFICE"))
        .andExpect(jsonPath("$.nextAction").value("CONTACT_SUPPORT"));
  }

  @Test
  void ownerOnlyAdmissionCanBeApprovedWithoutAnAssignedEmployee() throws Exception {
    AppUser applicant = user("solo");
    AppUser other = user("outside");
    Cookie applicantSession = kakaoSessionFor(applicant);
    Cookie reviewer = sessionOf(operator("합성 단독 심사", OperatorRole.REVIEW));
    stepUp(reviewer);
    String invitation =
        """
        {"applicantUserId":%d,"officeName":"%s"}
        """
            .formatted(applicant.getId(), TEST_OFFICE_NAME);
    post(OPS_INVITATION, invitation, reviewer).andExpect(status().isOk());
    post(APPLICATION, "{" + notice(LegalNoticeRoute.OFFICE_REGISTER) + "}", applicantSession)
        .andExpect(status().isOk());
    long application =
        jdbcTemplate.queryForObject(
            "SELECT id FROM internal_test_office_application WHERE applicant_user_id = ?",
            Long.class,
            applicant.getId());
    post(OPS_REVIEW + "/" + application + "/approve", "{}", reviewer)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    long officeId =
        jdbcTemplate.queryForObject(
            "SELECT office_id FROM internal_test_office_application WHERE id = ? AND staff_user_id"
                + " IS NULL",
            Long.class,
            application);
    assertThat(
            count(
                """
                SELECT count(*) FROM office_membership
                 WHERE office_id = ? AND user_id = ? AND role = 'OWNER' AND status = 'APPROVED'
                """,
                officeId,
                applicant.getId()))
        .isEqualTo(1);
    assertThat(count("SELECT count(*) FROM office_membership WHERE office_id = ?", officeId))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM subscription WHERE office_id = ? AND status = 'PRE_PAYMENT'",
                officeId))
        .isEqualTo(1);
    mockMvc
        .perform(get("/api/offices/current").cookie(applicantSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value(TEST_OFFICE_NAME));
    String staffInvite = "{\"email\":\"" + other.getEmail() + "\",\"role\":\"STAFF\"}";
    assertError(post(MEMBER_INVITE, staffInvite, applicantSession), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(get(STAFF).cookie(kakaoSessionFor(other))), ErrorCode.RESOURCE_NOT_FOUND);
  }

  private AppUser user(String purpose) {
    return appUserRepository.saveAndFlush(
        AppUserBuilder.anAppUser()
            .emailLogin(purpose + "-" + System.nanoTime() + "@example.test", "FixtureOnly-9!")
            .build());
  }

  private static String notice(LegalNoticeRoute route) {
    var notice = LegalNoticeCatalog.of(route);
    return """
    "legalNoticeConfirmation":{"itemCode":"%s","version":"%s","contentHash":"%s"}
    """
        .formatted(notice.itemCode(), notice.version(), notice.contentHash());
  }
}
