package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitRequestIntegrationTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

@IntegrationTest
class StaffCoordinationDisabledIntegrationTest extends VisitRequestIntegrationTestBase {

  @Test
  void 스위치가_꺼져_있으면_쓰기는_막히고_조회는_빈_상태다() throws Exception {
    RequestFixture f = requestFixture();
    String base = "/api/visit-coordinations/" + f.coordinationId();
    String skip = "/candidate-properties/" + f.candidateId() + "/skip";

    for (String path :
        List.of("/customer-availability", "/phone-confirmations", skip, "/companions")) {
      assertError(
          mockMvc.perform(jsonPostAs(base + path, "{}", f.cookie()).header("If-Match", "1")),
          ErrorCode.FEATURE_NOT_OPEN);
    }
    mockMvc
        .perform(MockMvcRequestBuilders.get(base + "/staff-coordination").cookie(f.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.customerAvailability").isEmpty())
        .andExpect(jsonPath("$.phoneConfirmations.length()").value(0));
  }

  @Test
  void 스위치를_꺼도_이미_함께_보기로_한_고객의_방문과_겹치면_신청하지_못한다() throws Exception {
    RequestFixture f = requestFixture();
    long officeId = f.owner().office().getId();
    RequestFixture own =
        requestFixture(staffIn(f.owner().office(), OfficeMembershipRole.AGENT), true, true);
    jdbcTemplate.update(
        "INSERT INTO visit_coordination_companion (coordination_id, office_id, customer_id,"
            + " added_by_membership_id, added_at) VALUES (?, ?, ?, ?, now())",
        f.coordinationId(),
        officeId,
        own.customer(),
        f.owner().membership().getId());
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result) VALUES (?, ?, ?,"
            + " ?::timestamptz, ?::timestamptz, 1, 'SCHEDULED')",
        f.coordinationId(),
        officeId,
        f.candidateId(),
        today().plusDays(3) + "T10:00:00+09:00",
        today().plusDays(3) + "T10:30:00+09:00");

    assertError(
            mockMvc.perform(
                jsonPostAs(requestUrl(own.coordinationId()), validBody(own), own.cookie())),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", hasItem("CUSTOMER_CONFLICT")));
  }
}
