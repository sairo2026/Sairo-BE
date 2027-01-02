package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class VisitOutcomeIntegrationTest extends VisitOutcomeTestBase {

  @Test
  void 방문_완료를_기록하면_이력이_남고_평가_기한을_알리며_조율이_방문_완료로_집계된다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    long version = coordinationVersion(s.coordinationId());

    patchResult(s.cookie(), item, completedBody(30), version)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.itemId").value(item))
        .andExpect(jsonPath("$.result").value("COMPLETED"))
        .andExpect(jsonPath("$.correctionCount").value(0))
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_COMPLETED"))
        .andExpect(jsonPath("$.affectedItems.length()").value(0))
        .andExpect(jsonPath("$.reviewWindowEndsAt").isNotEmpty());

    assertThat(itemResult(item)).isEqualTo("COMPLETED");
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("VISIT_COMPLETED");
    assertThat(coordinationVersion(s.coordinationId())).isGreaterThan(version);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?"
                    + " AND result = 'COMPLETED' AND previous_result = 'SCHEDULED' AND"
                    + " supersedes_history_id IS NULL",
                item))
        .isEqualTo(1L);
  }

  @Test
  void 아직_시작하지_않은_방문에는_완료와_불참을_기록할_수_없고_취소는_할_수_있다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    long version = coordinationVersion(s.coordinationId());

    scheduleVisit(item, Duration.ofDays(3), 30);
    assertFieldError(
        patchResultAsScheduled(s.cookie(), item, completedBody(1), version),
        "result",
        "OUT_OF_RANGE");
    assertFieldError(
        patchResultAsScheduled(s.cookie(), item, "{\"result\":\"NO_SHOW\"}", version),
        "result",
        "OUT_OF_RANGE");

    scheduleVisit(item, Duration.ofMinutes(1), 30);
    assertFieldError(
        patchResultAsScheduled(s.cookie(), item, completedBody(1), version),
        "result",
        "OUT_OF_RANGE");

    assertThat(itemResult(item)).isEqualTo("SCHEDULED");
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
    assertThat(coordinationVersion(s.coordinationId())).isEqualTo(version);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?",
                item))
        .isZero();

    patchResultAsScheduled(
            s.cookie(), item, "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"OTHER\"}", version)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("CANCELLED"))
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_INCOMPLETE"));
  }

  @Test
  void 시작한_방문은_진행_중이어도_완료를_기록하고_지난_방문은_불참도_기록한다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());

    scheduleVisit(item, Duration.ofMinutes(-1), 30);
    patchResultAsScheduled(
            s.cookie(), item, completedBody(0), coordinationVersion(s.coordinationId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("COMPLETED"))
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_COMPLETED"));

    SelectionFixture t = confirmed();
    long past = scheduledItem(t.coordinationId());
    startVisit(past);
    patchResultAsScheduled(
            t.cookie(), past, "{\"result\":\"NO_SHOW\"}", coordinationVersion(t.coordinationId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("NO_SHOW"))
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_INCOMPLETE"));
  }

  @Test
  void 정정은_사유가_필요하고_이전_이력을_대체하며_조율_집계를_다시_계산한다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    recordResult(s, item, completedBody(30)).andExpect(status().isOk());

    recordResult(s, item, "{\"result\":\"NO_SHOW\"}").andExpect(status().isBadRequest());
    recordResult(s, item, "{\"result\":\"NO_SHOW\",\"correctionReason\":\"고객이 오지 않았다\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("NO_SHOW"))
        .andExpect(jsonPath("$.actualVisitedAt").value(nullValue()))
        .andExpect(jsonPath("$.reviewWindowEndsAt").value(nullValue()))
        .andExpect(jsonPath("$.correctionCount").value(1))
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_INCOMPLETE"));
    assertError(
        recordResult(s, item, "{\"result\":\"CANCELLED\",\"correctionReason\":\"취소로 바꾼다\"}"),
        ErrorCode.INVALID_TRANSITION);

    mockMvc
        .perform(authedGet(itemUrl(item) + "/result-history", s.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(2))
        .andExpect(jsonPath("$.items[0].previousResult").value("COMPLETED"))
        .andExpect(jsonPath("$.items[0].newResult").value("NO_SHOW"))
        .andExpect(jsonPath("$.items[0].correctionReason").value("고객이 오지 않았다"))
        .andExpect(jsonPath("$.items[0].recordedByName").isNotEmpty())
        .andExpect(jsonPath("$.items[1].previousResult").value("SCHEDULED"));
  }

  @Test
  void 결과_기록_입력과_버전과_권한을_검사한다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    long version = coordinationVersion(s.coordinationId());
    String future = OffsetDateTime.now(KST).plusHours(1).withNano(0).toString();

    patchResult(s.cookie(), item, "{\"result\":\"COMPLETED\"}", version)
        .andExpect(status().isBadRequest());
    patchResult(
            s.cookie(),
            item,
            "{\"result\":\"COMPLETED\",\"actualVisitedAt\":\"" + future + "\"}",
            version)
        .andExpect(status().isBadRequest());
    patchResult(
            s.cookie(),
            item,
            "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CHANGE_REPLACED\"}",
            version)
        .andExpect(status().isBadRequest());
    patchResult(s.cookie(), item, "{\"result\":\"SCHEDULED\"}", version)
        .andExpect(status().isBadRequest());
    patchResult(s.cookie(), item, completedBody(10), null).andExpect(status().isBadRequest());
    assertError(
        patchResult(s.cookie(), item, completedBody(10), version + 5), ErrorCode.VERSION_CONFLICT);
    assertError(
        patchResult(s.cookie(), 987654L, completedBody(10), version), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(patchResult(null, item, completedBody(10), version), ErrorCode.UNAUTHENTICATED);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        patchResult(cookieOf(stranger), item, completedBody(10), version),
        ErrorCode.RESOURCE_NOT_FOUND);
    var deputy = staffIn(s.base().owner().office(), OfficeMembershipRole.DEPUTY);
    assertError(
        patchResult(cookieOf(deputy), item, completedBody(10), version), ErrorCode.FORBIDDEN);
    assertThat(itemResult(item)).isEqualTo("SCHEDULED");

    assertError(
        mockMvc.perform(authedGet(itemUrl(item) + "/result-history", null)),
        ErrorCode.UNAUTHENTICATED);
    assertError(
        mockMvc.perform(authedGet(itemUrl(item) + "/result-history", cookieOf(stranger))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(authedGet(itemUrl(item) + "/result-history", cookieOf(deputy))),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 방문_하나를_취소하면_확정_신청이_취소되고_빈자리_알림을_남기며_다시_입력할_수_없다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    long closed =
        insertRequestRow(
            s.base().ref(),
            s.candidateId(),
            s.base().propertyId(),
            s.base().approvalId(),
            s.base().owner().office().getId(),
            "TIME_CLOSED",
            "'" + visitDay() + "T10:10:00+09:00'::timestamptz");

    recordResult(s, item, "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.result").value("CANCELLED"))
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_INCOMPLETE"));

    assertThat(requestStatus(s.requestId())).isEqualTo("CANCELLED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_status_history WHERE request_id = ? AND"
                    + " to_status = 'CANCELLED' AND source = 'BROKER' AND actor_membership_id ="
                    + " ?",
                s.requestId(),
                s.base().owner().membership().getId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?"
                    + " AND cancel_reason_code = 'CUSTOMER_REASON'",
                item))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND notice_type ="
                    + " 'SLOT_REOPENED'",
                closed))
        .isEqualTo(1L);
    assertError(recordResult(s, item, completedBody(5)), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 조율_건을_결과_기록_전에_취소하면_취소_상태가_되고_고객_링크가_폐기된다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());

    cancel(s.cookie(), s.coordinationId(), "{\"reason\":\"고객이 계약을 접었다\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.scheduleItems[0].result").value("CANCELLED"))
        .andExpect(jsonPath("$.affectedItems.length()").value(0))
        .andExpect(jsonPath("$.candidateProperties.length()").value(1))
        .andExpect(jsonPath("$.officeId").value(s.base().owner().office().getId()));

    assertThat(itemResult(item)).isEqualTo("CANCELLED");
    assertThat(requestStatus(s.requestId())).isEqualTo("CANCELLED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT cancel_reason FROM visit_coordination WHERE id = ?",
                String.class,
                s.coordinationId()))
        .isEqualTo("고객이 계약을 접었다");
    assertThat(
            count(
                "SELECT count(*) FROM visit_customer_link WHERE coordination_id = ? AND revoked_at"
                    + " IS NULL",
                s.coordinationId()))
        .isZero();
    assertError(cancel(s.cookie(), s.coordinationId(), "{}"), ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 신청_진행_중에_취소하면_대기_신청이_철회로_끝난다() throws Exception {
    RequestFixture f = requestFixture();
    long requestId = submit(f);

    cancel(f.cookie(), f.coordinationId(), "{}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.scheduleItems.length()").value(0));
    assertThat(requestStatus(requestId)).isEqualTo("WITHDRAWN");
  }

  @Test
  void 일부_결과_기록_뒤_취소는_남은_예정만_취소하고_방문_완료로_집계한다() throws Exception {
    TwoVisits two = twoConfirmed();
    long coordination = two.base().coordinationId();
    assertThat(coordinationStatus(coordination)).isEqualTo("CONFIRMED");
    patchResult(
            two.base().cookie(),
            two.firstItemId(),
            completedBody(20),
            coordinationVersion(coordination))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));

    cancel(two.base().cookie(), coordination, "{\"reason\":\"나머지는 취소\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VISIT_COMPLETED"));

    assertThat(itemResult(two.firstItemId())).isEqualTo("COMPLETED");
    assertThat(itemResult(two.secondItemId())).isEqualTo("CANCELLED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT cancel_reason FROM visit_coordination WHERE id = ?",
                String.class,
                coordination))
        .isNull();
  }

  @Test
  void 일부만_다녀온_뒤_고객이_시간을_다시_보낸_조율도_취소하면_결과를_남기고_방문_완료로_끝난다() throws Exception {
    PartlyVisited visit = partlyVisited(completedBody(20));
    sendCustomerTimes(visit.customerToken(), resubmittedSlot());
    assertThat(coordinationStatus(visit.coordinationId())).isEqualTo("COORDINATABLE");

    cancel(visit.cookie(), visit.coordinationId(), "{\"reason\":\"나머지는 취소\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VISIT_COMPLETED"));

    assertEnded(visit, "COMPLETED", "VISIT_COMPLETED", "COORDINATABLE");
  }

  @Test
  void 일부만_다녀온_뒤_고객이_시간을_거둔_조율도_취소하면_결과를_남기고_방문_완료로_끝난다() throws Exception {
    PartlyVisited visit = partlyVisited(completedBody(20));
    sendCustomerTimes(visit.customerToken(), resubmittedSlot());
    sendCustomerTimes(visit.customerToken(), "");
    assertThat(coordinationStatus(visit.coordinationId())).isEqualTo("TIME_COLLECTING");

    cancel(visit.cookie(), visit.coordinationId(), "{}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VISIT_COMPLETED"));

    assertEnded(visit, "COMPLETED", "VISIT_COMPLETED", "TIME_COLLECTING");
  }

  @Test
  void 나타나지_않은_방문만_있으면_시간을_다시_보낸_뒤_취소해도_방문_미완료로_끝난다() throws Exception {
    PartlyVisited visit = partlyVisited("{\"result\":\"NO_SHOW\"}");
    sendCustomerTimes(visit.customerToken(), resubmittedSlot());

    cancel(visit.cookie(), visit.coordinationId(), "{}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VISIT_INCOMPLETE"));

    assertEnded(visit, "NO_SHOW", "VISIT_INCOMPLETE", "COORDINATABLE");
  }

  private record PartlyVisited(
      Cookie cookie, long coordinationId, long visitedItemId, String customerToken) {}

  private PartlyVisited partlyVisited(String resultBody) throws Exception {
    RequestFixture f = requestFixture();
    addCandidateWithApproval(f);
    long requestId = submit(f);
    selectNow(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()), requestId)
        .andExpect(status().isOk());
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("FINAL_CONFIRMATION_REQUIRED");
    long item = itemOfCandidate(f.coordinationId(), f.candidateId());
    patchResult(f.cookie(), item, resultBody, coordinationVersion(f.coordinationId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.coordinationStatus").value("FINAL_CONFIRMATION_REQUIRED"));
    return new PartlyVisited(
        f.cookie(), f.coordinationId(), item, reissueCustomerToken(f.cookie(), f.coordinationId()));
  }

  private static String resubmittedSlot() {
    return "{\"startsAt\":\""
        + visitDay()
        + "T14:00:00+09:00\",\"endsAt\":\""
        + visitDay()
        + "T17:00:00+09:00\"}";
  }

  private void sendCustomerTimes(String token, String slots) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + token + "/available-times",
                "{\"timeSlots\":["
                    + slots
                    + "],\"acknowledgedNoticeVersion\":\""
                    + NOTICE_VERSION
                    + "\","
                    + CONSENT_FIELD
                    + "}",
                null))
        .andExpect(status().isOk());
  }

  private void assertEnded(PartlyVisited visit, String result, String ended, String from) {
    assertThat(itemResult(visit.visitedItemId())).isEqualTo(result);
    assertThat(coordinationStatus(visit.coordinationId())).isEqualTo(ended);
    assertThat(
            count(
                "SELECT count(*) FROM visit_customer_link WHERE coordination_id = ? AND revoked_at"
                    + " IS NULL",
                visit.coordinationId()))
        .isZero();
    assertThat(
            count(
                "SELECT count(*) FROM visit_coordination_status_history WHERE coordination_id = ?"
                    + " AND from_status = ? AND to_status = ?",
                visit.coordinationId(),
                from,
                ended))
        .isEqualTo(1);
  }

  @Test
  void 취소_재조율_철회_접수는_If_Match와_권한과_다른_사무소를_검사한다() throws Exception {
    SelectionFixture s = confirmed();
    long version = coordinationVersion(s.coordinationId());
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(s.base().owner().office(), OfficeMembershipRole.DEPUTY);
    String revocation =
        "{\"approvalId\":"
            + s.base().approvalId()
            + ",\"revokedAt\":\""
            + minutesAgo(1)
            + "\",\"revocationReason\":\"점유자 요청\"}";
    for (String path : new String[] {"/cancel", "/reschedule", "/access-revocations"}) {
      String url = coordinationUrl(s.coordinationId()) + path;
      String body = path.equals("/access-revocations") ? revocation : "{}";
      postVersioned(url, body, s.cookie(), null).andExpect(status().isBadRequest());
      assertError(postVersioned(url, body, null, version), ErrorCode.UNAUTHENTICATED);
      assertError(
          postVersioned(url, body, cookieOf(stranger), version), ErrorCode.RESOURCE_NOT_FOUND);
      assertError(postVersioned(url, body, cookieOf(deputy), version), ErrorCode.FORBIDDEN);
      assertError(postVersioned(url, body, s.cookie(), version + 7), ErrorCode.VERSION_CONFLICT);
    }
    postVersioned(
            coordinationUrl(s.coordinationId()) + "/cancel", "{\"reason\":1}", s.cookie(), version)
        .andExpect(status().isBadRequest());
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 재조율_필요로_바꾸면_영향_방문과_대안_후보를_돌려주고_상세도_같은_대안을_보인다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());

    JsonNode response =
        AuthFlowSupport.json(
            postVersioned(
                    coordinationUrl(s.coordinationId()) + "/reschedule",
                    "{\"reason\":\"점유자가 바뀌었다\"}",
                    s.cookie(),
                    coordinationVersion(s.coordinationId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"))
                .andExpect(jsonPath("$.scheduleItems[0].state").value("RESCHEDULE_REQUIRED"))
                .andExpect(jsonPath("$.affectedItems[0].scheduleItemId").value(item))
                .andExpect(jsonPath("$.affectedItems[0].reason").value("NO_PERMISSION"))
                .andExpect(jsonPath("$.fixedScheduleItemIds.length()").value(0))
                .andExpect(jsonPath("$.alternatives.length()").value(3))
                .andExpect(jsonPath("$.alternatives[0].checks.travel").value("PASSED"))
                .andExpect(jsonPath("$.noAlternativeScheduleItemIds.length()").value(0))
                .andReturn());
    assertThat(
            OffsetDateTime.parse(response.get("alternatives").get(0).get("startAt").asString())
                .toInstant())
        .isEqualTo(at(visitDay(), "10:30"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reschedule_trigger_type FROM visit_coordination WHERE id = ?",
                String.class,
                s.coordinationId()))
        .isEqualTo("OCCUPANT_CHANGED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_customer_link WHERE coordination_id = ? AND revoked_at"
                    + " IS NULL",
                s.coordinationId()))
        .isZero();
    mockMvc
        .perform(authedGet(coordinationUrl(s.coordinationId()), s.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.rescheduleAlert.triggerType").value("OCCUPANT_CHANGED"))
        .andExpect(jsonPath("$.scheduleItems[0].state").value("RESCHEDULE_REQUIRED"))
        .andExpect(jsonPath("$.alternatives.length()").value(3));

    assertError(
        postVersioned(
            coordinationUrl(s.coordinationId()) + "/reschedule",
            "{}",
            s.cookie(),
            coordinationVersion(s.coordinationId())),
        ErrorCode.INVALID_TRANSITION);
  }

  @Test
  void 재조율_중_변경_신청이_확정되면_기존_방문을_대체하고_확정_완료로_돌아간다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    postVersioned(
            coordinationUrl(s.coordinationId()) + "/reschedule",
            "{}",
            s.cookie(),
            coordinationVersion(s.coordinationId()))
        .andExpect(status().isOk());

    long changeId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            itemUrl(item) + "/change-requests",
                            "{\"requestedStartAt\":\""
                                + visitDay()
                                + "T10:15:00+09:00\",\"requestedEndAt\":\""
                                + visitDay()
                                + "T10:45:00+09:00\",\"expectedDurationMinutes\":30}",
                            s.cookie()))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.requestKind").value("CHANGE"))
                    .andExpect(jsonPath("$.replacesScheduleItemId").value(item))
                    .andExpect(jsonPath("$.status").value("PENDING"))
                    .andReturn())
            .get("requestId")
            .longValue();
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");

    selectNow(s.token(), changeId)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
    assertThat(itemResult(item)).isEqualTo("CANCELLED");
    assertThat(requestStatus(s.requestId())).isEqualTo("CANCELLED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?"
                    + " AND cancel_reason_code = 'CHANGE_REPLACED' AND recorded_by_membership_id ="
                    + " ?",
                item,
                s.base().owner().membership().getId()))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_status_history WHERE request_id = ? AND"
                    + " to_status = 'CANCELLED' AND source = 'SYSTEM' AND actor_membership_id IS"
                    + " NULL",
                s.requestId()))
        .isEqualTo(1L);
    long replacement = scheduledItem(s.coordinationId());
    assertThat(replacement).isNotEqualTo(item);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT confirmed_request_id FROM visit_schedule_item WHERE id = ?",
                Long.class,
                replacement))
        .isEqualTo(changeId);
  }

  @Test
  void 변경_신청은_조율_상태를_바꾸지_않고_입력과_권한과_대상_상태를_검사한다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    String url = itemUrl(item) + "/change-requests";
    String body =
        "{\"requestedStartAt\":\""
            + visitDay()
            + "T11:00:00+09:00\",\"requestedEndAt\":\""
            + visitDay()
            + "T11:30:00+09:00\",\"expectedDurationMinutes\":30}";

    mockMvc
        .perform(jsonPostAs(url, "{\"candidatePropertyId\":1}", s.cookie()))
        .andExpect(status().isBadRequest());
    assertError(mockMvc.perform(jsonPostAs(url, body, null)), ErrorCode.UNAUTHENTICATED);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(jsonPostAs(url, body, cookieOf(stranger))), ErrorCode.RESOURCE_NOT_FOUND);
    var deputy = staffIn(s.base().owner().office(), OfficeMembershipRole.DEPUTY);
    assertError(mockMvc.perform(jsonPostAs(url, body, cookieOf(deputy))), ErrorCode.FORBIDDEN);

    mockMvc.perform(jsonPostAs(url, body, s.cookie())).andExpect(status().isCreated());
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
    assertError(
        mockMvc.perform(jsonPostAs(url, body, s.cookie())),
        ErrorCode.VISIT_REQUEST_DUPLICATE_ACTIVE);

    recordResult(s, item, completedBody(5)).andExpect(status().isOk());
    assertError(
        mockMvc.perform(jsonPostAs(url, body, s.cookie())), ErrorCode.VISIT_REQUEST_INVALID_STATE);
  }

  @Test
  void 출입승인_철회를_접수하면_재조율_경보가_되고_후속_접수는_최초_사실을_돌려준다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    String first = minutesAgo(3);
    String url = coordinationUrl(s.coordinationId()) + "/access-revocations";

    JsonNode response =
        AuthFlowSupport.json(
            postVersioned(
                    url,
                    "{\"approvalId\":"
                        + s.base().approvalId()
                        + ",\"revokedAt\":\""
                        + first
                        + "\",\"revocationReason\":\"점유자 요청\"}",
                    s.cookie(),
                    coordinationVersion(s.coordinationId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.approvalId").value(s.base().approvalId()))
                .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"))
                .andExpect(jsonPath("$.revokedByUserId").isNumber())
                .andReturn());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT reschedule_approval_id FROM visit_coordination WHERE id = ?",
                Long.class,
                s.coordinationId()))
        .isEqualTo(s.base().approvalId());
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND notice_type ="
                    + " 'CONDITION_CHANGE_IMPACT'",
                s.requestId()))
        .isEqualTo(1L);
    mockMvc
        .perform(authedGet(coordinationUrl(s.coordinationId()), s.cookie()))
        .andExpect(jsonPath("$.scheduleItems[0].state").value("RESCHEDULE_REQUIRED"));

    postVersioned(
            url,
            "{\"approvalId\":"
                + s.base().approvalId()
                + ",\"revokedAt\":\""
                + minutesAgo(1)
                + "\",\"revocationReason\":\"다른 사유\"}",
            s.cookie(),
            coordinationVersion(s.coordinationId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revokedAt").value(response.get("revokedAt").asString()));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT revocation_reason FROM property_access_approval WHERE id = ?",
                String.class,
                s.base().approvalId()))
        .isEqualTo("점유자 요청");

    recordResult(s, item, "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"APPROVER_REASON\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_INCOMPLETE"));
  }

  @Test
  void 철회_접수_입력과_대상_출입승인을_검사한다() throws Exception {
    SelectionFixture s = confirmed();
    String url = coordinationUrl(s.coordinationId()) + "/access-revocations";
    long version = coordinationVersion(s.coordinationId());
    String future = OffsetDateTime.now(KST).plusHours(1).withNano(0).toString();

    postVersioned(
            url,
            "{\"approvalId\":"
                + s.base().approvalId()
                + ",\"revokedAt\":\""
                + future
                + "\",\"revocationReason\":\"사유\"}",
            s.cookie(),
            version)
        .andExpect(status().isBadRequest());
    postVersioned(url, "{\"approvalId\":" + s.base().approvalId() + "}", s.cookie(), version)
        .andExpect(status().isBadRequest());
    long otherProperty = newProperty(s.cookie());
    long otherApproval = registerApproval(s.cookie(), otherProperty, null, -1, 30);
    assertError(
        postVersioned(
            url,
            "{\"approvalId\":"
                + otherApproval
                + ",\"revokedAt\":\""
                + minutesAgo(1)
                + "\",\"revocationReason\":\"사유\"}",
            s.cookie(),
            version),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(coordinationStatus(s.coordinationId())).isEqualTo("CONFIRMED");
  }

  @Test
  void 취소된_조율만_새_기간으로_복제하고_링크는_복제하지_않는다() throws Exception {
    SelectionFixture s = confirmed();
    String url = coordinationUrl(s.coordinationId()) + "/clone";
    String body =
        "{\"periodStartDate\":\""
            + today().plusDays(1)
            + "\",\"periodEndDate\":\""
            + today().plusDays(8)
            + "\"}";
    assertError(mockMvc.perform(jsonPostAs(url, body, s.cookie())), ErrorCode.INVALID_TRANSITION);
    cancel(s.cookie(), s.coordinationId(), "{}").andExpect(status().isOk());

    JsonNode cloned =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(url, body, s.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("TIME_COLLECTING"))
                .andExpect(jsonPath("$.candidateProperties.length()").value(1))
                .andExpect(
                    jsonPath("$.candidateProperties[0].propertyId").value(s.base().propertyId()))
                .andExpect(jsonPath("$.officeId").value(s.base().owner().office().getId()))
                .andReturn());
    long newId = cloned.get("coordinationId").longValue();
    assertThat(newId).isNotEqualTo(s.coordinationId());
    assertThat(count("SELECT count(*) FROM visit_customer_link WHERE coordination_id = ?", newId))
        .isZero();

    mockMvc
        .perform(
            jsonPostAs(
                url,
                "{\"periodStartDate\":\""
                    + today()
                    + "\",\"periodEndDate\":\""
                    + today().plusDays(40)
                    + "\"}",
                s.cookie()))
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("PERIOD_TOO_LONG"));
    mockMvc.perform(jsonPostAs(url, "{}", s.cookie())).andExpect(status().isBadRequest());
    assertError(mockMvc.perform(jsonPostAs(url, body, null)), ErrorCode.UNAUTHENTICATED);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    assertError(
        mockMvc.perform(jsonPostAs(url, body, cookieOf(stranger))), ErrorCode.RESOURCE_NOT_FOUND);
  }

  private void setOffer(long propertyId, String status) {
    jdbcTemplate.update("DELETE FROM property_offer WHERE property_id = ?", propertyId);
    jdbcTemplate.update(
        "INSERT INTO property_offer (property_id, deal_type, status, deposit_amount) VALUES (?,"
            + " 'JEONSE', ?, 300000000)",
        propertyId,
        status);
  }

  @Test
  void 복제할_때_계약이_끝난_매물은_빼고_모두_끝났으면_거절한다() throws Exception {
    SelectionFixture s = confirmed();
    long extra = newProperty(s.cookie());
    jdbcTemplate.update(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 2)",
        s.coordinationId(),
        s.base().owner().office().getId(),
        extra,
        s.base().owner().office().getId());
    cancel(s.cookie(), s.coordinationId(), "{}").andExpect(status().isOk());
    setOffer(s.base().propertyId(), "COMPLETED");
    setOffer(extra, "AVAILABLE");
    String url = coordinationUrl(s.coordinationId()) + "/clone";
    String body =
        "{\"periodStartDate\":\""
            + today().plusDays(1)
            + "\",\"periodEndDate\":\""
            + today().plusDays(8)
            + "\"}";

    mockMvc
        .perform(jsonPostAs(url, body, s.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties.length()").value(1))
        .andExpect(jsonPath("$.candidateProperties[0].propertyId").value(extra));

    setOffer(extra, "COMPLETED");
    assertError(
        mockMvc.perform(jsonPostAs(url, body, s.cookie())), ErrorCode.CANDIDATE_NOT_ALLOWED);
  }

  @Test
  void 결과가_기록된_방문이_있으면_나머지_방문만_변경_확정되고_결과가_기록된_방문의_일정과_결과와_확정_신청은_그대로다() throws Exception {
    TwoVisits two = twoConfirmed();
    long coordination = two.base().coordinationId();
    long past = two.firstItemId();
    long future = two.secondItemId();
    patchResult(two.base().cookie(), past, completedBody(20), coordinationVersion(coordination))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
    Map<String, Object> pastItem = itemSnapshot(past);
    long pastRequestId = ((Number) pastItem.get("confirmed_request_id")).longValue();
    Map<String, Object> pastRequest = requestSnapshot(pastRequestId);
    String pastHistorySql =
        "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?";
    long pastHistory = count(pastHistorySql, past);

    long changeId = submitChange(two.base().cookie(), future, "14:00", "14:30");
    assertThat(coordinationStatus(coordination)).isEqualTo("CONFIRMED");
    selectNow(two.secondToken(), changeId)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(itemSnapshot(past)).isEqualTo(pastItem);
    assertThat(requestSnapshot(pastRequestId)).isEqualTo(pastRequest);
    assertThat(count(pastHistorySql, past)).isEqualTo(pastHistory);
    assertThat(itemResult(future)).isEqualTo("CANCELLED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item_result_history WHERE schedule_item_id = ?"
                    + " AND cancel_reason_code = 'CHANGE_REPLACED'",
                future))
        .isEqualTo(1L);
    long replacement = scheduledItem(coordination);
    assertThat(replacement).isNotIn(past, future);
    Map<String, Object> replaced = itemSnapshot(replacement);
    assertThat(((Number) replaced.get("confirmed_request_id")).longValue()).isEqualTo(changeId);
    assertThat(((java.sql.Timestamp) replaced.get("scheduled_start_at")).toInstant())
        .isEqualTo(at(visitDay(), "14:00"));
    assertThat(coordinationStatus(coordination)).isEqualTo("CONFIRMED");

    long requests =
        count("SELECT count(*) FROM visit_request WHERE coordination_id = ?", coordination);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                itemUrl(future) + "/change-requests",
                changeBody("15:00", "15:30"),
                two.base().cookie())),
        ErrorCode.VISIT_REQUEST_INVALID_STATE);
    assertThat(count("SELECT count(*) FROM visit_request WHERE coordination_id = ?", coordination))
        .isEqualTo(requests);
  }

  @Test
  void 결과가_기록된_방문에는_변경_신청을_낼_수_없고_결과가_기록된_방문과_나머지_방문이_바뀌지_않는다() throws Exception {
    TwoVisits two = twoConfirmed();
    long coordination = two.base().coordinationId();
    long past = two.firstItemId();
    long future = two.secondItemId();
    patchResult(two.base().cookie(), past, completedBody(20), coordinationVersion(coordination))
        .andExpect(status().isOk());
    Map<String, Object> pastItem = itemSnapshot(past);
    Map<String, Object> futureItem = itemSnapshot(future);
    long version = coordinationVersion(coordination);
    long requests =
        count("SELECT count(*) FROM visit_request WHERE coordination_id = ?", coordination);

    assertError(
        mockMvc.perform(
            jsonPostAs(
                itemUrl(past) + "/change-requests",
                changeBody("14:00", "14:30"),
                two.base().cookie())),
        ErrorCode.VISIT_REQUEST_INVALID_STATE);

    assertThat(itemSnapshot(past)).isEqualTo(pastItem);
    assertThat(itemSnapshot(future)).isEqualTo(futureItem);
    assertThat(coordinationVersion(coordination)).isEqualTo(version);
    assertThat(coordinationStatus(coordination)).isEqualTo("CONFIRMED");
    assertThat(count("SELECT count(*) FROM visit_request WHERE coordination_id = ?", coordination))
        .isEqualTo(requests);
    assertThat(
            count("SELECT count(*) FROM visit_request WHERE replaces_schedule_item_id = ?", past))
        .isZero();
  }
}
