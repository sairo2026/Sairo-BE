package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitSelectionTestBase;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ExistingVisitLinkRestrictionIntegrationTest extends VisitSelectionTestBase {

  @DynamicPropertySource
  static void restrictionPolicy(DynamicPropertyRegistry registry) {
    LocalDate today = LocalDate.now();
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> true);
    registry.add(
        "sairo.privacy.subprocessing-consent.post-grace-policy",
        () -> "RESTRICT_NEW_CUSTOMER_DATA_WRITES");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.minusDays(10).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.plusDays(20).toString());
  }

  private void restrict(RequestFixture f) {
    jdbcTemplate.update(
        "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
            + " registration_authority, real_estate_license_number, business_registration_number,"
            + " requested_office_name, requested_representative_name,"
            + " requested_representative_phone, requested_address,"
            + " applicant_registration_relation, resulting_office_id, reviewed_at)"
            + " VALUES (?, 'APPROVED', 'INDIVIDUAL', '서울', ?, '1234567890', '사무소', '홍대표',"
            + " '010-0000-0000', '서울', '대표', ?, now())",
        f.owner().user().getId(),
        "LIC-" + f.owner().office().getId(),
        f.owner().office().getId());
  }

  @Test
  void 제한_사무소의_기존_고객과_승인자_링크를_서버_기한에서_교체한다() throws Exception {
    var selection = selectionFixture();
    RequestFixture f = selection.base();
    String approverUrl = approverUrl(f);
    long oldId =
        AuthFlowSupport.json(mockMvc.perform(authedGet(approverUrl, f.cookie())).andReturn())
            .get("linkId")
            .longValue();
    jdbcTemplate.update(
        "UPDATE visit_approver_property_link SET expires_at = now() - interval '1 hour',"
            + " issued_at = now() - interval '2 days' WHERE id = ?",
        oldId);
    var oldExpiry =
        jdbcTemplate.queryForObject(
            "SELECT expires_at FROM visit_approver_property_link WHERE id = ?",
            OffsetDateTime.class,
            oldId);
    String customerUrl = "/api/visit-coordinations/" + f.coordinationId() + "/customer-link";
    restrict(f);

    mockMvc
        .perform(authedGet("/api/offices/current/subprocessing-consent", f.cookie()))
        .andExpect(jsonPath("$.restricted").value(true))
        .andExpect(jsonPath("$.allowedTasks[?(@ == 'LINK_EXTEND')]").exists())
        .andExpect(jsonPath("$.allowedTasks[?(@ == 'RETURN')]").exists())
        .andExpect(jsonPath("$.allowedTasks[?(@ == 'CONSENT_SCREEN')]").exists());
    assertError(
        mockMvc.perform(jsonPostAs(approverUrl, "", f.cookie())),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    assertError(
        mockMvc.perform(jsonPostAs(customerUrl, "", f.cookie())),
        ErrorCode.SUBPROCESSING_CONSENT_REQUIRED);
    mockMvc
        .perform(jsonPostAs(customerUrl + "/reissue", "", f.cookie()))
        .andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM visit_coordination WHERE id = ?",
                String.class,
                f.coordinationId()))
        .isEqualTo("APPLYING");
    mockMvc
        .perform(authedGet(approverUrl, f.cookie()))
        .andExpect(jsonPath("$.reissueAllowed").value(true));

    JsonNode next =
        AuthFlowSupport.json(
            reissue(approverUrl, oldId, f.cookie()).andExpect(status().isCreated()).andReturn());
    long nextId = next.get("linkId").longValue();
    assertThat(nextId).isNotEqualTo(oldId);
    assertThat(OffsetDateTime.parse(next.get("expiresAt").asString())).isAfter(oldExpiry);
    compare(next.get("token").asString()).andExpect(status().isOk());
    assertError(compare(selection.token()), ErrorCode.PUBLIC_LINK_NOT_FOUND);
    assertError(reissue(approverUrl, oldId, f.cookie()), ErrorCode.VERSION_CONFLICT);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_approver_property_link WHERE approval_id = ?"
                    + " AND revoked_at IS NULL",
                Long.class,
                f.approvalId()))
        .isEqualTo(1L);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT next.retention_until <= old.retention_until FROM"
                    + " visit_approver_property_link next CROSS JOIN visit_approver_property_link"
                    + " old WHERE next.id = ? AND old.id = ?",
                Boolean.class,
                nextId,
                oldId))
        .isTrue();
  }

  @Test
  void 기존_방문과_링크가_없거나_역할과_사무소_상태가_맞지_않으면_교체할_수_없다() throws Exception {
    RequestFixture f = requestFixture();
    String url = approverUrl(f);
    assertError(reissue(url, 1, f.cookie()), ErrorCode.INVALID_TRANSITION);
    issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
    long linkId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(authedGet(url, f.cookie()))
                    .andExpect(jsonPath("$.reissueAllowed").value(false))
                    .andReturn())
            .get("linkId")
            .longValue();
    assertError(reissue(url, linkId, f.cookie()), ErrorCode.INVALID_TRANSITION);
    submit(f);
    var foreign = newStaff(OfficeMembershipRole.OWNER);
    var third = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(f.owner().office(), OfficeMembershipRole.DEPUTY);
    assertError(reissue(url, linkId, cookieOf(foreign)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(reissue(url, linkId, cookieOf(third)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(reissue(url, linkId, cookieOf(deputy)), ErrorCode.FORBIDDEN);

    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", f.owner().office().getId());
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status, ended_at)"
            + " VALUES (?, 'SOLO', 'ENDED', now())",
        f.owner().office().getId());
    mockMvc
        .perform(authedGet(url, f.cookie()))
        .andExpect(jsonPath("$.reissueAllowed").value(false));
    assertError(reissue(url, linkId, f.cookie()), ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  private static String approverUrl(RequestFixture f) {
    return approvalsUrl(f.propertyId()) + "/" + f.approvalId() + "/approver-property-link";
  }

  private ResultActions reissue(String approverUrl, long linkId, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs(approverUrl + "/reissue", "", cookie)
            .param("expectedLinkId", Long.toString(linkId)));
  }
}
