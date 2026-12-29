package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

@IntegrationTest
class StaffCoordinationDisabledIntegrationTest extends VisitOutcomeTestBase {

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

  @Test
  void 꺼져_있으면_건너뛰기와_동행을_되돌리는_요청도_막는다() throws Exception {
    RequestFixture f = requestFixture();
    String base = coordinationUrl(f.coordinationId());

    for (String path :
        List.of(
            "/candidate-properties/" + f.candidateId() + "/skip", "/companions/" + f.customer())) {
      assertError(
          mockMvc.perform(deleteAs(base + path, f.cookie()).header("If-Match", "1")),
          ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  @Test
  void 꺼져_있으면_상세의_승인자_응답_칸은_운영처럼_비어_있다() throws Exception {
    RequestFixture f = requestFixture();
    jdbcTemplate.update(
        "UPDATE visit_approver_condition SET source = 'DIRECT', recorded_by_membership_id = NULL"
            + " WHERE approval_id = ?",
        f.approvalId());

    mockMvc
        .perform(authedGet(coordinationUrl(f.coordinationId()), f.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].approvalId").value(f.approvalId()))
        .andExpect(jsonPath("$.candidateProperties[0].approverRespondedAt").value(nullValue()))
        .andExpect(jsonPath("$.candidateProperties[0].approverTimeSlots").isEmpty());
  }

  @Test
  void 꺼져_있으면_같은_시간을_다시_보낸_고객_응답은_운영처럼_재전송으로_본다() throws Exception {
    RequestFixture f = requestFixture();
    long customer =
        insertCustomer(f.owner().office().getId(), f.owner().membership().getId(), "김재전송");
    long id =
        createCoordination(
                f.cookie(), customer, null, today(), today().plusDays(10), f.propertyId())
            .get("coordinationId")
            .longValue();
    String token = issueToken(f.cookie(), id);
    String body =
        "{\"timeSlots\":[{\"startsAt\":\""
            + visitDay()
            + "T10:00:00+09:00\",\"endsAt\":\""
            + visitDay()
            + "T12:00:00+09:00\"}],\"acknowledgedNoticeVersion\":\""
            + NOTICE_VERSION
            + "\","
            + CONSENT_FIELD
            + "}";
    for (String key : List.of("times-1", "times-2")) {
      mockMvc
          .perform(
              jsonPostAs(
                      "/api/public/customer-visit-links/" + token + "/available-times", body, null)
                  .header("Idempotency-Key", key))
          .andExpect(status().isOk());
    }

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT response_version FROM visit_customer_link WHERE coordination_id = ?",
                Integer.class,
                id))
        .isEqualTo(1);
  }

  @Test
  void 꺼져_있어도_철회된_방문이_남으면_재조율로_두고_이동시간은_운영처럼_그대로_둔다() throws Exception {
    SelectionFixture first = confirmedBesideAnother();
    RequestFixture f = first.base();
    long itemId = scheduledItem(f.coordinationId());
    java.sql.Timestamp travelEnd = travelEnd(itemId);
    mockMvc
        .perform(
            jsonPostAs(
                    coordinationUrl(f.coordinationId()) + "/access-revocations",
                    "{\"approvalId\":"
                        + f.approvalId()
                        + ",\"revokedAt\":\""
                        + minutesAgo(1)
                        + "\",\"revocationReason\":\"점유자 요청\"}",
                    f.cookie())
                .header("If-Match", String.valueOf(coordinationVersion(f.coordinationId()))))
        .andExpect(status().isOk());

    selectNow(first.token(), first.requestId())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    assertThat(travelEnd(itemId)).isEqualTo(travelEnd);
  }

  private java.sql.Timestamp travelEnd(long itemId) {
    return jdbcTemplate.queryForObject(
        "SELECT travel_ends_at FROM visit_schedule_item WHERE id = ?",
        java.sql.Timestamp.class,
        itemId);
  }

  private SelectionFixture confirmedBesideAnother() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long first = submit(f);
    long second =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(f.coordinationId()),
                            requestBody(extra.candidateId(), visitDay(), "13:00", "13:30"),
                            f.cookie()))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();
    selectNow(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), first)
        .andExpect(status().isOk());
    return new SelectionFixture(
        f, second, issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()));
  }
}
