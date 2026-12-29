package com.sairo.be.domain.visit.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class VisitNoticeRecipientIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private VisitCoordinationHandover handover;
  @Autowired private TransactionTemplate transactions;

  private record Scene(SelectionFixture base, TestData.Staff agent, SecondRequest visit) {

    long ownerId() {
      return base.base().owner().membership().getId();
    }

    long agentId() {
      return agent.membership().getId();
    }
  }

  private Scene agentVisit(String from, String to) throws Exception {
    SelectionFixture s = selectionFixture();
    TestData.Staff agent = staffIn(s.base().owner().office(), OfficeMembershipRole.AGENT);
    RequestFixture f = s.base();
    RequestFixture own =
        new RequestFixture(
            f.owner(),
            cookieOf(agent),
            f.customer(),
            f.coordinationId(),
            f.propertyId(),
            f.candidateId(),
            f.approvalId());
    SecondRequest visit = secondRequest(own, cookieOf(agent), from, to, 9, 17);
    assertThat(managerOf(visit.coordinationId())).isEqualTo(agent.membership().getId());
    return new Scene(s, agent, visit);
  }

  private long managerOf(long coordinationId) {
    return count(
        "SELECT manager_membership_id FROM visit_coordination WHERE id = ?", coordinationId);
  }

  private TestData.Staff changeManager(Scene s) throws Exception {
    TestData.Staff next = staffIn(s.base().base().owner().office(), OfficeMembershipRole.AGENT);
    changeManager(s, next.membership().getId());
    return next;
  }

  private void changeManager(Scene s, long membershipId) throws Exception {
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/visit-coordinations/" + s.visit().coordinationId() + "/manager",
                "{\"managerMembershipId\":" + membershipId + "}",
                s.base().cookie(),
                coordinationVersion(s.visit().coordinationId())))
        .andExpect(status().isOk());
  }

  private void selectVisit(Scene s) throws Exception {
    selectNow(s.base().token(), s.visit().requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));
  }

  private List<Map<String, Object>> notices(long requestId) {
    return jdbcTemplate.queryForList(
        "SELECT notice_type, recipient_membership_id FROM visit_request_notice WHERE request_id ="
            + " ? ORDER BY id",
        requestId);
  }

  private static Map<String, Object> notice(String type, long recipient) {
    return Map.of("notice_type", type, "recipient_membership_id", recipient);
  }

  private long applicantOf(long requestId) {
    return count("SELECT applicant_membership_id FROM visit_request WHERE id = ?", requestId);
  }

  @Test
  void 인계_뒤_승인하면_결과_알림은_넘겨받은_담당자에게_한_번씩_간다() throws Exception {
    Scene s = agentVisit("11:00", "11:30");
    long requestId = s.visit().requestId();
    jdbcTemplate.update(
        "INSERT INTO visit_request_notice (request_id, recipient_membership_id, notice_type)"
            + " VALUES (?, ?, 'REAPPROVAL_REQUESTED')",
        requestId,
        s.agentId());
    long officeId = s.base().base().owner().office().getId();
    Integer moved =
        transactions.execute(
            tx -> handover.handOver(officeId, s.agentId(), s.ownerId(), Instant.now()));
    assertThat(moved).isEqualTo(1);
    assertThat(managerOf(s.visit().coordinationId())).isEqualTo(s.ownerId());

    selectVisit(s);

    assertThat(notices(requestId))
        .containsExactly(
            notice("REAPPROVAL_REQUESTED", s.agentId()),
            notice("SELECTED", s.ownerId()),
            notice("CONFIRMED", s.ownerId()));
    assertThat(applicantOf(requestId)).isEqualTo(s.agentId());
  }

  @Test
  void 담당자를_바꾼_뒤_승인하면_새_담당자가_알림_목록에서_보고_신청자에게는_새_알림이_없다() throws Exception {
    Scene s = agentVisit("11:00", "11:30");
    TestData.Staff next = changeManager(s);

    selectVisit(s);

    assertThat(notices(s.visit().requestId()))
        .containsExactly(
            notice("SELECTED", next.membership().getId()),
            notice("CONFIRMED", next.membership().getId()));
    mockMvc
        .perform(authedGet("/api/visit-request-notices", cookieOf(next)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].requestId").value(s.visit().requestId()));
    mockMvc
        .perform(authedGet("/api/visit-request-notices", cookieOf(s.agent())))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(0));
    assertThat(applicantOf(s.visit().requestId())).isEqualTo(s.agentId());
  }

  @Test
  void 담당자였던_신청자가_나가면_결과_알림은_대표에게_간다() throws Exception {
    Scene s = agentVisit("11:00", "11:30");
    mockMvc
        .perform(jsonPostAs("/api/memberships/me/leave", "", cookieOf(s.agent())))
        .andExpect(status().isNoContent());
    assertThat(managerOf(s.visit().coordinationId())).isEqualTo(s.ownerId());

    selectVisit(s);

    assertThat(notices(s.visit().requestId()))
        .containsExactly(notice("SELECTED", s.ownerId()), notice("CONFIRMED", s.ownerId()));
  }

  @Test
  void 다른_담당자의_방문에_신청한_직원이_나가면_결과_알림은_그_담당자에게_간다() throws Exception {
    SelectionFixture s = selectionFixture();
    TestData.Staff manager = staffIn(s.base().owner().office(), OfficeMembershipRole.AGENT);
    TestData.Staff applicant = staffIn(s.base().owner().office(), OfficeMembershipRole.AGENT);
    RequestFixture f = s.base();
    SecondRequest visit =
        secondRequest(
            new RequestFixture(
                f.owner(),
                cookieOf(manager),
                f.customer(),
                f.coordinationId(),
                f.propertyId(),
                f.candidateId(),
                f.approvalId()),
            cookieOf(applicant),
            "11:00",
            "11:30",
            9,
            17);
    mockMvc
        .perform(jsonPostAs("/api/memberships/me/leave", "", cookieOf(applicant)))
        .andExpect(status().isNoContent());
    assertThat(managerOf(visit.coordinationId())).isEqualTo(manager.membership().getId());

    selectNow(s.token(), visit.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(notices(visit.requestId()))
        .containsExactly(
            notice("SELECTED", manager.membership().getId()),
            notice("CONFIRMED", manager.membership().getId()));
  }

  @Test
  void 현재_담당자가_사무소를_나간_상태면_대표에게_간다() throws Exception {
    Scene s = agentVisit("11:00", "11:30");
    TestData.Staff next = changeManager(s);
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'REVOKED', revoked_at = now(), revoked_by_type ="
            + " 'SELF' WHERE id = ?",
        next.membership().getId());

    selectVisit(s);

    assertThat(notices(s.visit().requestId()))
        .containsExactly(notice("SELECTED", s.ownerId()), notice("CONFIRMED", s.ownerId()));
  }

  @Test
  void 담당자가_바뀌지_않았으면_담당자가_아닌_신청자도_지금처럼_알림을_받는다() throws Exception {
    SelectionFixture s = selectionFixture();
    TestData.Staff agent = staffIn(s.base().owner().office(), OfficeMembershipRole.AGENT);
    long agentId = agent.membership().getId();
    SecondRequest visit = secondRequest(s.base(), cookieOf(agent), "11:00", "11:30", 9, 17);
    assertThat(managerOf(visit.coordinationId())).isNotEqualTo(agentId);

    selectNow(s.token(), visit.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(notices(visit.requestId()))
        .containsExactly(notice("SELECTED", agentId), notice("CONFIRMED", agentId));
  }

  @Test
  void 담당자가_바뀐_뒤에_낸_신청의_알림은_그_신청자가_받는다() throws Exception {
    Scene s = agentVisit("11:00", "11:30");
    mockMvc
        .perform(
            jsonPostAs(
                "/api/visit-requests/" + s.visit().requestId() + "/withdraw",
                "{}",
                cookieOf(s.agent())))
        .andExpect(status().isOk());
    changeManager(s);
    long requestId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(s.visit().coordinationId()),
                            requestBody(s.visit().candidateId(), visitDay(), "13:00", "13:30"),
                            cookieOf(s.agent())))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();

    selectNow(s.base().token(), requestId).andExpect(status().isOk());

    assertThat(notices(requestId))
        .containsExactly(notice("SELECTED", s.agentId()), notice("CONFIRMED", s.agentId()));
  }

  @Test
  void 시간_마감과_빈자리_알림도_바뀐_담당자에게_한_번씩_간다() throws Exception {
    Scene s = agentVisit("10:10", "10:40");
    TestData.Staff next = changeManager(s);

    selectNow(s.base().token(), s.base().requestId()).andExpect(status().isOk());
    assertThat(requestStatus(s.visit().requestId())).isEqualTo("TIME_CLOSED");
    recordResult(
            s.base(),
            scheduledItem(s.base().coordinationId()),
            "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}")
        .andExpect(status().isOk());

    assertThat(notices(s.visit().requestId()))
        .containsExactly(
            notice("TIME_CLOSED", next.membership().getId()),
            notice("SLOT_REOPENED", next.membership().getId()));
  }

  @Test
  void 확정된_뒤_담당자가_바뀌면_다음_조건_변경_영향은_새_담당자에게_한_번만_알린다() throws Exception {
    Scene s = agentVisit("11:00", "11:30");
    selectVisit(s);
    String url =
        approvalsUrl(s.base().base().propertyId())
            + "/"
            + s.base().base().approvalId()
            + "/approver-conditions/proxy";
    String body =
        conditionJson(
            true,
            Map.of(
                "dateRules",
                "[{\"ruleDate\":\""
                    + visitDay()
                    + "\",\"singleVisitMaxMinutes\":{\"kind\":\"VALUE\",\"value\":10}}]"));

    mockMvc.perform(jsonPutAs(url, body, s.base().cookie(), null)).andExpect(status().isOk());
    TestData.Staff next = changeManager(s);
    mockMvc.perform(jsonPutAs(url, body, s.base().cookie(), null)).andExpect(status().isOk());
    mockMvc.perform(jsonPutAs(url, body, s.base().cookie(), null)).andExpect(status().isOk());

    assertThat(notices(s.visit().requestId()))
        .containsExactly(
            notice("SELECTED", s.agentId()),
            notice("CONFIRMED", s.agentId()),
            notice("CONDITION_CHANGE_IMPACT", s.agentId()),
            notice("CONDITION_CHANGE_IMPACT", next.membership().getId()));
  }
}
