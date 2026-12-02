package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitSelectionTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;

/** 같은 고객의 두 조율을 서로 다른 담당자가 맡을 때 이동 구간이 고객 자원 충돌로 막히는지 실제 DB 경로로 확인한다. */
@IntegrationTest
class VisitCustomerTravelIntegrationTest extends VisitSelectionTestBase {

  private record Agent(TestData.Staff staff, Cookie cookie) {}

  private static LocalDate visitDay() {
    return today().plusDays(3);
  }

  private Agent agentOf(RequestFixture f) {
    TestData.Staff staff = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    return new Agent(staff, cookieOf(staff));
  }

  private long approvedProperty(RequestFixture f) throws Exception {
    long property = newProperty(f.cookie());
    long approvalId = registerApproval(f.cookie(), property, null, -1, 30);
    mockMvc
        .perform(
            jsonPutAs(
                approvalsUrl(property) + "/" + approvalId + "/approver-conditions/proxy",
                conditionJson(true),
                f.cookie(),
                null))
        .andExpect(status().isOk());
    return property;
  }

  private long agentCoordination(RequestFixture f, Agent agent, Long... properties)
      throws Exception {
    return createCoordination(
            agent.cookie(),
            f.customer(),
            agent.staff().membership().getId(),
            today(),
            today().plusDays(10),
            properties)
        .get("coordinationId")
        .longValue();
  }

  private long candidateOf(long coordinationId, long propertyId) {
    Long id =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ? AND property_id = ?",
            Long.class,
            coordinationId,
            propertyId);
    return id == null ? -1 : id;
  }

  private long requestCount(long coordinationId) {
    Long count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM visit_request WHERE coordination_id = ?",
            Long.class,
            coordinationId);
    return count == null ? -1 : count;
  }

  private ResultActions apply(
      Agent agent, long coordinationId, long candidateId, String from, String to) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            requestUrl(coordinationId),
            requestBody(candidateId, visitDay(), from, to),
            agent.cookie()));
  }

  private void composeFirstWithTravel(
      Agent agent, long coordinationId, int travelMinutes, long first, long second)
      throws Exception {
    String items =
        "{\"items\":[{\"candidatePropertyId\":"
            + first
            + ",\"sortOrder\":1,\"visitDurationMinutes\":30,\"travelDurationMinutes\":"
            + travelMinutes
            + "},{\"candidatePropertyId\":"
            + second
            + ",\"sortOrder\":2,\"visitDurationMinutes\":30,\"travelDurationMinutes\":0}]}";
    mockMvc
        .perform(
            jsonPutAs(
                "/api/visit-coordinations/" + coordinationId + "/schedule",
                items,
                agent.cookie(),
                coordinationVersion(coordinationId)))
        .andExpect(status().isOk());
  }

  @Test
  void 다른_담당자의_같은_고객_앞_방문_이동_구간과_겹치는_신청은_고객_일정_충돌로_막힌다() throws Exception {
    RequestFixture f = requestFixture();
    Agent agent = agentOf(f);
    long property = approvedProperty(f);
    long coordinationId = agentCoordination(f, agent, property);
    long candidateId = candidateOf(coordinationId, property);
    submitCustomerSlots(agent.cookie(), coordinationId, visitDay(), 10, 16);
    setCoordinationStatus(coordinationId, "FINAL_CONFIRMATION_REQUIRED");
    insertBusyItem(
        f.coordinationId(),
        f.candidateId(),
        f.owner().office().getId(),
        visitDay(),
        "09:20",
        "09:50",
        "10:10");

    apply(agent, coordinationId, candidateId, "10:00", "10:30")
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.violatedRules", contains("CUSTOMER_CONFLICT")));
    assertThat(requestCount(coordinationId)).isZero();

    apply(agent, coordinationId, candidateId, "10:10", "10:40").andExpect(status().isCreated());
    assertThat(requestCount(coordinationId)).isEqualTo(1L);
  }

  @Test
  void 다른_담당자의_같은_고객_뒤_방문과_신청_방문_뒤_이동_구간이_겹치면_이동_시간_충돌로_막힌다() throws Exception {
    RequestFixture f = requestFixture();
    Agent agent = agentOf(f);
    long first = approvedProperty(f);
    long second = approvedProperty(f);
    long coordinationId = agentCoordination(f, agent, first, second);
    long firstCandidate = candidateOf(coordinationId, first);
    long secondCandidate = candidateOf(coordinationId, second);
    submitCustomerSlots(agent.cookie(), coordinationId, visitDay(), 9, 16);
    composeFirstWithTravel(agent, coordinationId, 20, firstCandidate, secondCandidate);
    insertBusyItem(
        f.coordinationId(),
        f.candidateId(),
        f.owner().office().getId(),
        visitDay(),
        "10:40",
        "11:10",
        null);

    apply(agent, coordinationId, firstCandidate, "10:00", "10:30")
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.violatedRules", contains("TRAVEL_CONFLICT")));
    assertThat(requestCount(coordinationId)).isZero();

    apply(agent, coordinationId, firstCandidate, "09:50", "10:20").andExpect(status().isCreated());
    assertThat(requestCount(coordinationId)).isEqualTo(1L);
  }
}
