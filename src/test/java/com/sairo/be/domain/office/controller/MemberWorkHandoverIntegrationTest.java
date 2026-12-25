package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

@IntegrationTest
class MemberWorkHandoverIntegrationTest extends VisitOutcomeTestBase {

  private long createTask(Cookie cookie, long assignee) throws Exception {
    String body =
        "{\"title\":\"인계 업무\",\"assigneeMembershipId\":"
            + assignee
            + ",\"dueDate\":\""
            + LocalDate.now()
            + "\"}";
    String response =
        mockMvc
            .perform(jsonPostAs("/api/tasks", body, cookie))
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    return Long.parseLong(response.replaceAll(".*\"taskId\":(\\d+).*", "$1"));
  }

  @Test
  void 대표가_한_중개사의_담당_업무를_다른_중개사에게_일괄_인계한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long fromId = from.membership().getId();
    long toId = to.membership().getId();
    long customer = insertCustomer(officeId, fromId, "인계고객");
    long task = createTask(ownerCookie, fromId);
    long ownersTask = createTask(ownerCookie, owner.membership().getId());
    long contractTask =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date, source_type,"
                + " source_id) VALUES (?, '잔금 업무', ?, CURRENT_DATE, 'CONTRACT_BALANCE', 987654321)"
                + " RETURNING id",
            Long.class,
            officeId,
            fromId);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/offices/current/memberships/" + fromId + "/work-handover",
                "{\"toMembershipId\":" + toId + ",\"kinds\":[\"CUSTOMER\",\"TASK\"]}",
                ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.handedOver.CUSTOMER").value(1))
        .andExpect(jsonPath("$.handedOver.TASK").value(1))
        .andExpect(jsonPath("$.contractsHandedOver").value(false));

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT managing_membership_id FROM customer WHERE id = ?", Long.class, customer))
        .isEqualTo(toId);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT assignee_membership_id FROM task WHERE id = ?", Long.class, task))
        .isEqualTo(toId);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT assignee_membership_id FROM task WHERE id = ?", Long.class, contractTask))
        .isEqualTo(fromId);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT assignee_membership_id FROM task WHERE id = ?", Long.class, ownersTask))
        .isEqualTo(owner.membership().getId());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_membership_status_history WHERE membership_id = ? AND reason"
                    + " LIKE 'WORK_HANDOVER:%'",
                Long.class, fromId))
        .isEqualTo(1L);
  }

  @Test
  void 대표도_자기_담당_업무를_중개사에게_넘길_수_있다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    long task = createTask(ownerCookie, owner.membership().getId());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/offices/current/memberships/" + owner.membership().getId() + "/work-handover",
                "{\"toMembershipId\":" + agent.membership().getId() + ",\"kinds\":[\"TASK\"]}",
                ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.handedOver.TASK").value(1));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT assignee_membership_id FROM task WHERE id = ?", Long.class, task))
        .isEqualTo(agent.membership().getId());
  }

  @Test
  void 중개보조원에게는_넘길_수_없고_중개사는_호출할_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    TestData.Staff other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    String path =
        "/api/offices/current/memberships/" + agent.membership().getId() + "/work-handover";

    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                path, "{\"toMembershipId\":" + deputy.membership().getId() + "}", cookieOf(owner))),
        "toMembershipId",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                path, "{\"toMembershipId\":" + agent.membership().getId() + "}", cookieOf(owner))),
        "toMembershipId",
        "NOT_ALLOWED");
    mockMvc
        .perform(
            jsonPostAs(
                path, "{\"toMembershipId\":" + other.membership().getId() + "}", cookieOf(agent)))
        .andExpect(status().isForbidden());
  }

  @Test
  void 다른_사무소의_구성원은_넘기거나_받을_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff stranger = newStaff(OfficeMembershipRole.AGENT);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/offices/current/memberships/" + agent.membership().getId() + "/work-handover",
                "{\"toMembershipId\":" + stranger.membership().getId() + "}",
                cookieOf(owner)))
        .andExpect(status().isNotFound());
  }
}
