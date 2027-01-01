package com.sairo.be.domain.legal.controller;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitRequestIntegrationTestBase;
import org.junit.jupiter.api.Test;

@IntegrationTest
class DeletionEffectCrossOfficeIntegrationTest extends VisitRequestIntegrationTestBase {

  private void assertVisits(RequestFixture owner, int count) throws Exception {
    mockMvc
        .perform(
            authedGet("/api/deletion-effects/properties/" + owner.propertyId(), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.links[?(@.type == 'VISIT')].count").value(count));
  }

  private void assertArchiveMessage(RequestFixture owner, boolean pendingRequest) throws Exception {
    String expired = "대기 중인 방문 신청은 만료되며";
    mockMvc
        .perform(
            authedGet("/api/deletion-effects/properties/" + owner.propertyId(), owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("ARCHIVE"))
        .andExpect(
            jsonPath(
                "$.message",
                pendingRequest ? containsString(expired) : not(containsString(expired))));
  }

  @Test
  void 다른_사무소가_후보에만_담은_방문은_세지_않고_신청이_공개된_뒤에만_센다() throws Exception {
    RequestFixture owner = requestFixture();
    RequestFixture other = requestFixture(newStaff(OfficeMembershipRole.OWNER), false, false);
    assertVisits(owner, 1);
    long candidate =
        insertCoordinationWithCandidate(
            other.ref(),
            other.customer(),
            owner.propertyId(),
            owner.owner().office().getId(),
            "TIME_COLLECTING");
    assertVisits(owner, 1);

    jdbcTemplate.update(
        "INSERT INTO visit_property_apply_grant (approval_id, property_id, owner_office_id,"
            + " grantee_office_id, granted_by_membership_id) VALUES (?, ?, ?, ?, ?)",
        owner.approvalId(),
        owner.propertyId(),
        owner.owner().office().getId(),
        other.owner().office().getId(),
        owner.owner().membership().getId());
    jdbcTemplate.update(
        "INSERT INTO visit_request (condition_id, approval_id, property_id, applicant_office_id,"
            + " applicant_membership_id, coordination_id, candidate_property_id,"
            + " requested_start_at, requested_end_at, expected_duration_minutes, status,"
            + " property_office_id, access_grant_id) VALUES ((SELECT id FROM"
            + " visit_approver_condition WHERE approval_id = ? AND status = 'ACTIVE'), ?, ?, ?, ?,"
            + " ?, ?, now() + interval '1 day', now() + interval '1 day 30 minutes', 30,"
            + " 'PENDING', ?, (SELECT max(id) FROM visit_property_apply_grant))",
        owner.approvalId(),
        owner.approvalId(),
        owner.propertyId(),
        other.owner().office().getId(),
        other.owner().membership().getId(),
        coordinationOfCandidate(candidate),
        candidate,
        owner.owner().office().getId());
    assertVisits(owner, 2);

    jdbcTemplate.update(
        "UPDATE visit_coordination SET status = 'VISIT_COMPLETED' WHERE office_id = ?",
        owner.owner().office().getId());
    assertArchiveMessage(owner, true);

    jdbcTemplate.update("UPDATE visit_request SET status = 'SELECTED'");
    assertVisits(owner, 1);
    assertArchiveMessage(owner, false);
  }
}
