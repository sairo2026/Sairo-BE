package com.sairo.be.domain.legal.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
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

  private void insertPendingRequest(RequestFixture owner, RequestFixture other, long candidate) {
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
  }

  @Test
  void 다른_사무소의_예정된_방문은_막기만_하고_신청이_공개된_뒤에만_종류와_건수를_알린다() throws Exception {
    RequestFixture owner = requestFixture();
    RequestFixture other = requestFixture(newStaff(OfficeMembershipRole.OWNER), false, false);
    jdbcTemplate.update(
        "UPDATE visit_coordination SET status = 'VISIT_COMPLETED' WHERE office_id = ?",
        owner.owner().office().getId());
    long candidate =
        insertCoordinationWithCandidate(
            other.ref(),
            other.customer(),
            owner.propertyId(),
            owner.owner().office().getId(),
            "CONFIRMED");
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result) VALUES (?, ?, ?,"
            + " now() + interval '3 days', now() + interval '3 days 30 minutes', 1, 'SCHEDULED')",
        coordinationOfCandidate(candidate),
        other.owner().office().getId(),
        candidate);
    String url = "/api/deletion-effects/properties/" + owner.propertyId();
    mockMvc
        .perform(authedGet(url, owner.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.blockedBy.length()").value(0))
        .andExpect(jsonPath("$.message").value("다른 연결된 기록이 있어 삭제하거나 보관할 수 없습니다."));
    assertError(
        mockMvc.perform(deleteAs("/api/properties/" + owner.propertyId(), owner.cookie())),
        ErrorCode.PROPERTY_HAS_ACTIVE_COORDINATION);

    insertPendingRequest(owner, other, candidate);
    mockMvc
        .perform(authedGet(url, owner.cookie()))
        .andExpect(jsonPath("$.effect").value("BLOCKED"))
        .andExpect(jsonPath("$.blockedBy.length()").value(1))
        .andExpect(jsonPath("$.blockedBy[0].type").value("ACTIVE_VISIT"))
        .andExpect(jsonPath("$.blockedBy[0].count").value(1));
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

    insertPendingRequest(owner, other, candidate);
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
