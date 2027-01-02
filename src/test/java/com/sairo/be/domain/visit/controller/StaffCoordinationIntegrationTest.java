package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.visit.service.ScheduleLockKeys;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitSelectionTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.visit.staff-coordination-enabled=true",
      "sairo.visit.deferred-customer-enabled=true"
    })
class StaffCoordinationIntegrationTest extends VisitSelectionTestBase {

  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private AdvisoryLock advisoryLock;

  private static String base(long coordinationId) {
    return "/api/visit-coordinations/" + coordinationId;
  }

  private static String minutesAgo(int minutes) {
    return Instant.now()
        .minus(minutes, ChronoUnit.MINUTES)
        .truncatedTo(ChronoUnit.SECONDS)
        .toString();
  }

  private static String confirmBody(
      long candidateId, LocalDate day, String from, String to, String extra) {
    return "{\"candidatePropertyId\":"
        + candidateId
        + ",\"startAt\":\""
        + day
        + "T"
        + from
        + ":00+09:00\",\"endAt\":\""
        + day
        + "T"
        + to
        + ":00+09:00\",\"recordKind\":\"PHONE_AGREED\""
        + extra
        + "}";
  }

  private static String approverConsent() {
    return ",\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\"" + minutesAgo(5) + "\"";
  }

  private static String customerConsent() {
    return ",\"customerConsentMethod\":\"PHONE\",\"customerConsentedAt\":\"" + minutesAgo(3) + "\"";
  }

  private static String customerConsentNow() {
    return ",\"customerConsentMethod\":\"PHONE\",\"customerConsentedAt\":\"" + Instant.now() + "\"";
  }

  private ResultActions confirm(long coordinationId, String body, Cookie cookie) throws Exception {
    return mockMvc.perform(jsonPostAs(base(coordinationId) + "/phone-confirmations", body, cookie));
  }

  private long confirmedItem(RequestFixture f, String from, String to) throws Exception {
    return AuthFlowSupport.json(
            confirm(
                    f.coordinationId(),
                    confirmBody(f.candidateId(), today().plusDays(3), from, to, approverConsent()),
                    f.cookie())
                .andExpect(status().isCreated())
                .andReturn())
        .get("scheduleItemId")
        .longValue();
  }

  private ResultActions skip(long coordinationId, long candidateId, Cookie cookie)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
                base(coordinationId) + "/candidate-properties/" + candidateId + "/skip",
                "{\"reasonCode\":\"CUSTOMER_DECLINED\"}",
                cookie)
            .header("If-Match", String.valueOf(coordinationVersion(coordinationId))));
  }

  private ResultActions addCompanion(long coordinationId, long customerId, Cookie cookie)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
                base(coordinationId) + "/companions", "{\"customerId\":" + customerId + "}", cookie)
            .header("If-Match", String.valueOf(coordinationVersion(coordinationId))));
  }

  private ResultActions get(String url, Cookie cookie) throws Exception {
    return mockMvc.perform(MockMvcRequestBuilders.get(url).cookie(cookie));
  }

  private String result(long itemId) {
    return jdbcTemplate.queryForObject(
        "SELECT result FROM visit_schedule_item WHERE id = ?", String.class, itemId);
  }

  private long candidateOf(long coordinationId) {
    Long id =
        jdbcTemplate.queryForObject(
            "SELECT id FROM visit_candidate_property WHERE coordination_id = ?",
            Long.class,
            coordinationId);
    return id == null ? -1 : id;
  }

  private long freshCoordination(RequestFixture f, String customerName) throws Exception {
    long customer =
        insertCustomer(f.owner().office().getId(), f.owner().membership().getId(), customerName);
    return createCoordination(
            f.cookie(), customer, null, today(), today().plusDays(10), f.propertyId())
        .get("coordinationId")
        .longValue();
  }

  @Test
  void 승인자_동의_방법과_시각이_모두_있어야_확정한다() throws Exception {
    RequestFixture f = requestFixture();
    LocalDate day = today().plusDays(3);

    assertFieldError(
        confirm(
            f.coordinationId(),
            confirmBody(f.candidateId(), day, "10:00", "10:30", ""),
            f.cookie()),
        "approverConsentMethod",
        "REQUIRED");
    assertFieldError(
        confirm(
            f.coordinationId(),
            confirmBody(
                f.candidateId(), day, "10:00", "10:30", ",\"approverConsentMethod\":\"PHONE\""),
            f.cookie()),
        "approverConsentedAt",
        "REQUIRED");
    assertFieldError(
        confirm(
            f.coordinationId(),
            confirmBody(
                f.candidateId(),
                day,
                "10:00",
                "10:30",
                ",\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\""
                    + minutesAgo(-10)
                    + "\""),
            f.cookie()),
        "approverConsentedAt",
        "OUT_OF_RANGE");
    assertThat(scheduleItemCount(f.coordinationId())).isZero();
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("FINAL_CONFIRMATION_REQUIRED");
  }

  @Test
  void 전화로_확정하고_남은_매물을_건너뛰면_조율이_확정된다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);

    confirm(
            f.coordinationId(),
            confirmBody(f.candidateId(), today().plusDays(3), "10:00", "10:30", approverConsent()),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("FINAL_CONFIRMATION_REQUIRED"))
        .andExpect(jsonPath("$.closedRequestCount").value(0))
        .andExpect(jsonPath("$.version").value(coordinationVersion(f.coordinationId())));
    assertError(
        skip(f.coordinationId(), f.candidateId(), f.cookie()),
        ErrorCode.VISIT_REQUEST_INVALID_STATE);

    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CONFIRMED"));

    get(base(f.coordinationId()), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduleItems.length()").value(1))
        .andExpect(jsonPath("$.scheduleItems[0].state").value("VALID"))
        .andExpect(jsonPath("$.confirmedScheduleVersion").value(1))
        .andExpect(jsonPath("$.candidateProperties[0].skipped").value(false))
        .andExpect(jsonPath("$.candidateProperties[1].skipped").value(true));
    get(base(f.coordinationId()) + "/staff-coordination", f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(true))
        .andExpect(
            jsonPath("$.skippedCandidates[0].candidatePropertyId").value(extra.candidateId()))
        .andExpect(jsonPath("$.phoneConfirmations.length()").value(1))
        .andExpect(jsonPath("$.phoneConfirmations[0].approverConsentMethod").value("PHONE"))
        .andExpect(jsonPath("$.phoneConfirmations[0].outsideApprovedTime").value(false));
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT h.to_status || ':' || h.source FROM visit_request_status_history h JOIN"
                    + " visit_request r ON r.id = h.request_id WHERE r.coordination_id = ? ORDER"
                    + " BY h.id",
                String.class,
                f.coordinationId()))
        .containsExactly("PENDING:BROKER", "SELECTED:BROKER", "CONFIRMED:BROKER");
  }

  @Test
  void 건너뛴_매물은_신청할_수_없고_되돌리면_다시_신청한다() throws Exception {
    RequestFixture f = requestFixture();
    addCandidateWithApproval(f);

    skip(f.coordinationId(), f.candidateId(), f.cookie()).andExpect(status().isOk());
    skip(f.coordinationId(), f.candidateId(), f.cookie()).andExpect(status().isOk());
    assertError(
        mockMvc.perform(jsonPostAs(requestUrl(f.coordinationId()), validBody(f), f.cookie())),
        ErrorCode.VISIT_REQUEST_INVALID_STATE);

    mockMvc
        .perform(
            deleteAs(
                    base(f.coordinationId()) + "/candidate-properties/" + f.candidateId() + "/skip",
                    f.cookie())
                .header("If-Match", String.valueOf(coordinationVersion(f.coordinationId()))))
        .andExpect(status().isOk());
    submit(f);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT event_type FROM visit_coordination_staff_event WHERE coordination_id = ?"
                    + " ORDER BY id",
                String.class,
                f.coordinationId()))
        .containsExactly("CANDIDATE_SKIPPED", "CANDIDATE_RESTORED");
  }

  @Test
  void 고객_응답_없이도_고객_동의를_기록하면_바로_확정한다() throws Exception {
    RequestFixture f = requestFixture();
    long coordinationId = freshCoordination(f, "김즉시");
    long candidateId = candidateOf(coordinationId);
    LocalDate day = today().plusDays(4);

    assertError(
            confirm(
                coordinationId,
                confirmBody(candidateId, day, "10:00", "10:30", approverConsent()),
                f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("CUSTOMER_TIME_MISMATCH")));
    assertThat(coordinationStatus(coordinationId)).isEqualTo("TIME_COLLECTING");

    confirm(
            coordinationId,
            confirmBody(candidateId, day, "10:00", "10:30", approverConsent() + customerConsent()),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
  }

  @Test
  void 승인자_조건_밖_시간은_예외_동의를_밝혀야_확정하고_조건이_바뀌면_다시_살핀다() throws Exception {
    RequestFixture f = requestFixture();
    jdbcTemplate.update(
        "UPDATE visit_approver_condition SET registered_at = now() - interval '1 hour' WHERE"
            + " approval_id = ?",
        f.approvalId());
    LocalDate day = today().plusDays(3);
    String consents = approverConsent() + customerConsentNow();

    assertError(
            confirm(
                f.coordinationId(),
                confirmBody(f.candidateId(), day, "19:00", "19:30", consents),
                f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("WINDOW_MISMATCH")));

    confirm(
            f.coordinationId(),
            confirmBody(
                f.candidateId(), day, "19:00", "19:30", consents + ",\"outsideApprovedTime\":true"),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
    get(base(f.coordinationId()), f.cookie())
        .andExpect(jsonPath("$.scheduleItems[0].state").value("VALID"));

    mockMvc
        .perform(
            jsonPutAs(
                approvalsUrl(f.propertyId()) + "/" + f.approvalId() + "/approver-conditions/proxy",
                conditionJson(true, Map.of("impactAcknowledged", "true")),
                f.cookie(),
                null))
        .andExpect(status().isOk());
    get(base(f.coordinationId()), f.cookie())
        .andExpect(jsonPath("$.scheduleItems[0].state").value("RESCHEDULE_REQUIRED"));
  }

  @Test
  void 같은_멱등_키로_다시_보내면_한_번만_확정한다() throws Exception {
    RequestFixture f = requestFixture();
    String body =
        confirmBody(f.candidateId(), today().plusDays(3), "10:00", "10:30", approverConsent());
    JsonNode first =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(base(f.coordinationId()) + "/phone-confirmations", body, f.cookie())
                        .header("Idempotency-Key", "phone-1"))
                .andExpect(status().isCreated())
                .andReturn());
    JsonNode second =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(base(f.coordinationId()) + "/phone-confirmations", body, f.cookie())
                        .header("Idempotency-Key", "phone-1"))
                .andExpect(status().isCreated())
                .andReturn());

    assertThat(second).isEqualTo(first);
    assertThat(scheduleItemCount(f.coordinationId())).isEqualTo(1);
    assertError(
        confirm(f.coordinationId(), body, f.cookie()), ErrorCode.VISIT_REQUEST_INVALID_STATE);
  }

  @Test
  void 전화로_일정을_바꾸면_이전_방문은_취소되고_새_방문만_남는다() throws Exception {
    RequestFixture f = requestFixture();
    long before = confirmedItem(f, "10:00", "10:30");

    JsonNode changed =
        AuthFlowSupport.json(
            confirm(
                    f.coordinationId(),
                    confirmBody(
                        f.candidateId(),
                        today().plusDays(3),
                        "14:00",
                        "14:30",
                        approverConsent() + ",\"replacesScheduleItemId\":" + before),
                    f.cookie())
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.replacedScheduleItemId").value(before))
                .andReturn());

    assertThat(result(before)).isEqualTo("CANCELLED");
    assertThat(result(changed.get("scheduleItemId").longValue())).isEqualTo("SCHEDULED");
    assertError(
        confirm(
            f.coordinationId(),
            confirmBody(
                f.candidateId(),
                today().plusDays(3),
                "15:00",
                "15:30",
                approverConsent() + ",\"replacesScheduleItemId\":" + before),
            f.cookie()),
        ErrorCode.VISIT_REQUEST_INVALID_STATE);
  }

  @Test
  void 전화_확정은_같은_매물의_겹치는_신청을_마감하고_대기_신청이_있는_매물에는_쓰지_못한다() throws Exception {
    RequestFixture f = requestFixture();
    SecondRequest pending = secondRequest(f, f.cookie(), "10:00", "10:30", 9, 17);

    assertError(
        confirm(
            pending.coordinationId(),
            confirmBody(
                pending.candidateId(), today().plusDays(3), "11:00", "11:30", approverConsent()),
            f.cookie()),
        ErrorCode.VISIT_REQUEST_DUPLICATE_ACTIVE);

    confirm(
            f.coordinationId(),
            confirmBody(f.candidateId(), today().plusDays(3), "10:00", "10:30", approverConsent()),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.closedRequestCount").value(1));
    assertThat(requestStatus(pending.requestId())).isEqualTo("TIME_CLOSED");
    assertThat(coordinationStatus(pending.coordinationId()))
        .isEqualTo("FINAL_CONFIRMATION_REQUIRED");
  }

  @Test
  void 동의가_있어도_담당자와_매물이_겹치는_시간에는_확정하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    confirmedItem(f, "10:00", "10:30");
    long other = freshCoordination(f, "김겹침");

    assertError(
            confirm(
                other,
                confirmBody(
                    candidateOf(other),
                    today().plusDays(3),
                    "10:00",
                    "10:30",
                    approverConsent() + customerConsent() + ",\"outsideApprovedTime\":true"),
                f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", hasItem("BROKER_CONFLICT")))
        .andExpect(jsonPath("$.violatedRules", hasItem("PROPERTY_CONFLICT")));
    assertThat(scheduleItemCount(other)).isZero();
    assertThat(coordinationStatus(other)).isEqualTo("TIME_COLLECTING");
  }

  @Test
  void 고객_가능_시간_대리_기록과_링크_응답_중_나중_것을_쓴다() throws Exception {
    RequestFixture f = requestFixture();
    long coordinationId = freshCoordination(f, "김대리");
    LocalDate day = today().plusDays(4);
    String body =
        "{\"contactMethod\":\"PHONE\",\"heardAt\":\""
            + minutesAgo(10)
            + "\",\"timeSlots\":[{\"startsAt\":\""
            + day
            + "T13:00:00+09:00\",\"endsAt\":\""
            + day
            + "T15:00:00+09:00\"}]}";

    mockMvc
        .perform(jsonPostAs(base(coordinationId) + "/customer-availability", body, f.cookie()))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("COORDINATABLE"));
    get(base(coordinationId), f.cookie())
        .andExpect(jsonPath("$.customerTimeSlots.length()").value(1))
        .andExpect(jsonPath("$.customerTimeSlots[0].startsAt").value(day + "T13:00:00+09:00"))
        .andExpect(jsonPath("$.customerRespondedAt").isNotEmpty());
    get(base(coordinationId) + "/staff-coordination", f.cookie())
        .andExpect(jsonPath("$.customerAvailability.inUse").value(true))
        .andExpect(jsonPath("$.customerAvailability.recordedByName").isNotEmpty());

    submitCustomerSlots(f.cookie(), coordinationId, day, 9, 11);
    get(base(coordinationId), f.cookie())
        .andExpect(jsonPath("$.customerTimeSlots[0].startsAt").value(day + "T09:00:00+09:00"));
    get(base(coordinationId) + "/staff-coordination", f.cookie())
        .andExpect(jsonPath("$.customerAvailability.inUse").value(false));

    assertError(
        mockMvc.perform(
            jsonPostAs(
                base(coordinationId) + "/customer-availability",
                body.replace(day.toString(), today().plusDays(30).toString()),
                f.cookie())),
        ErrorCode.TIME_OUT_OF_RANGE);
  }

  @Test
  void 함께_볼_고객의_다른_방문과_겹치는_시간은_확정하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long companion =
        insertCustomer(f.owner().office().getId(), f.owner().membership().getId(), "박동행");
    addCompanion(f.coordinationId(), companion, f.cookie()).andExpect(status().isOk());
    addCompanion(f.coordinationId(), companion, f.cookie()).andExpect(status().isOk());
    get(base(f.coordinationId()) + "/staff-coordination", f.cookie())
        .andExpect(jsonPath("$.companions.length()").value(1))
        .andExpect(jsonPath("$.companions[0].customerName").value("박동행"));
    confirmedItem(f, "10:00", "10:30");

    var agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT);
    Cookie agentCookie = cookieOf(agent);
    long property = newProperty(agentCookie);
    long approvalId = registerApproval(agentCookie, property, null, -1, 30);
    mockMvc
        .perform(
            jsonPutAs(
                approvalsUrl(property) + "/" + approvalId + "/approver-conditions/proxy",
                conditionJson(true),
                agentCookie,
                null))
        .andExpect(status().isOk());
    long own =
        createCoordination(agentCookie, companion, null, today(), today().plusDays(10), property)
            .get("coordinationId")
            .longValue();
    assertError(
            confirm(
                own,
                confirmBody(
                    candidateOf(own),
                    today().plusDays(3),
                    "10:00",
                    "10:30",
                    approverConsent() + customerConsent()),
                agentCookie),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("CUSTOMER_CONFLICT")));

    mockMvc
        .perform(
            deleteAs(base(f.coordinationId()) + "/companions/" + companion, f.cookie())
                .header("If-Match", String.valueOf(coordinationVersion(f.coordinationId()))))
        .andExpect(status().isOk());
    confirm(
            own,
            confirmBody(
                candidateOf(own),
                today().plusDays(3),
                "10:00",
                "10:30",
                approverConsent() + customerConsent()),
            agentCookie)
        .andExpect(status().isCreated());
    assertError(
            addCompanion(f.coordinationId(), companion, f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("CUSTOMER_CONFLICT")));
  }

  @Test
  void 다른_사무소와_중개보조원과_고객_미연결_조율은_막는다() throws Exception {
    RequestFixture f = requestFixture();
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    long strangerCustomer =
        insertCustomer(stranger.office().getId(), stranger.membership().getId(), "외부인");
    String body =
        confirmBody(f.candidateId(), today().plusDays(3), "10:00", "10:30", approverConsent());

    assertError(
        confirm(f.coordinationId(), body, cookieOf(stranger)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        get(base(f.coordinationId()) + "/staff-coordination", cookieOf(stranger)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        addCompanion(f.coordinationId(), strangerCustomer, f.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
    Cookie deputy = cookieOf(staffIn(f.owner().office(), OfficeMembershipRole.DEPUTY));
    assertError(confirm(f.coordinationId(), body, deputy), ErrorCode.FORBIDDEN);
    assertError(skip(f.coordinationId(), f.candidateId(), deputy), ErrorCode.FORBIDDEN);

    long unlinked = openWithoutCustomer(f.cookie(), f.propertyId());
    assertError(
        confirm(
            unlinked,
            confirmBody(
                candidateOf(unlinked),
                today().plusDays(3),
                "10:00",
                "10:30",
                approverConsent() + customerConsent()),
            f.cookie()),
        ErrorCode.VISIT_REQUEST_INVALID_STATE);
  }

  private long openWithoutCustomer(Cookie cookie, long propertyId) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/visit-coordinations",
                        "{\"candidatePropertyIds\":["
                            + propertyId
                            + "],\"periodStartDate\":\""
                            + today()
                            + "\",\"periodEndDate\":\""
                            + today().plusDays(5)
                            + "\"}",
                        cookie))
                .andExpect(status().isCreated())
                .andReturn())
        .get("coordinationId")
        .longValue();
  }

  @Test
  void 고객이_없어도_상세에서_승인자가_연_시간대를_보여_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = newProperty(cookie);
    String path = base(openWithoutCustomer(cookie, property));
    long approval = registerApproval(cookie, property, null, 0, 30);
    jdbcTemplate.update(
        "UPDATE property_access_approval SET valid_from = now() - interval '1 day' WHERE id = ?",
        approval);
    mockMvc
        .perform(MockMvcRequestBuilders.get(path).cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].approvalId").value(approval))
        .andExpect(jsonPath("$.candidateProperties[0].approverRespondedAt").value(nullValue()))
        .andExpect(jsonPath("$.candidateProperties[0].approverTimeSlots").isEmpty());

    String token = issueApproverToken(cookie, property, approval);
    mockMvc
        .perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null))
        .andExpect(status().isOk());

    JsonNode candidate =
        AuthFlowSupport.json(
                mockMvc
                    .perform(MockMvcRequestBuilders.get(path).cookie(cookie))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("candidateProperties")
            .get(0);
    assertThat(candidate.get("approverRespondedAt").isNull()).isFalse();
    assertThat(candidate.get("applicableSlots")).isEmpty();
    JsonNode slots = candidate.get("approverTimeSlots");
    JsonNode last = slots.get(slots.size() - 1);
    assertThat(last.get("startsAt").asString()).startsWith(today().plusDays(5) + "T09:00");
    assertThat(last.get("endsAt").asString()).startsWith(today().plusDays(5) + "T18:00");

    mockMvc
        .perform(jsonPostAs(path + "/cancel", "{}", cookie).header("If-Match", 1))
        .andExpect(status().isOk());
    mockMvc
        .perform(MockMvcRequestBuilders.get(path).cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.candidateProperties[0].approverTimeSlots").isEmpty());
  }

  private static String availability(LocalDate day, int from, int to, String heardAt) {
    return "{\"contactMethod\":\"PHONE\",\"heardAt\":\""
        + heardAt
        + "\",\"timeSlots\":["
        + slot(day, from, to)
        + "]}";
  }

  private static String slot(LocalDate day, int from, int to) {
    return "{\"startsAt\":\""
        + day
        + "T"
        + String.format("%02d", from)
        + ":00:00+09:00\",\"endsAt\":\""
        + day
        + "T"
        + String.format("%02d", to)
        + ":00:00+09:00\"}";
  }

  private ResultActions recordTimes(long coordinationId, String body, Cookie cookie)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(base(coordinationId) + "/customer-availability", body, cookie));
  }

  private void sendTimes(String token, String slots, String key) throws Exception {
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
                    null)
                .header("Idempotency-Key", key))
        .andExpect(status().isOk());
  }

  private ResultActions restore(long coordinationId, long candidateId, Cookie cookie)
      throws Exception {
    return mockMvc.perform(
        deleteAs(base(coordinationId) + "/candidate-properties/" + candidateId + "/skip", cookie)
            .header("If-Match", String.valueOf(coordinationVersion(coordinationId))));
  }

  private record OwnVisit(Cookie cookie, long customerId, long coordinationId, long candidateId) {}

  private OwnVisit otherManagersVisit(RequestFixture f, long customerId) throws Exception {
    return visitOf(cookieOf(staffIn(f.owner().office(), OfficeMembershipRole.AGENT)), customerId);
  }

  private OwnVisit visitOf(Cookie cookie, long customerId) throws Exception {
    long property = newProperty(cookie);
    long approvalId = registerApproval(cookie, property, null, -1, 30);
    mockMvc
        .perform(
            jsonPutAs(
                approvalsUrl(property) + "/" + approvalId + "/approver-conditions/proxy",
                conditionJson(true),
                cookie,
                null))
        .andExpect(status().isOk());
    long id =
        createCoordination(cookie, customerId, null, today(), today().plusDays(10), property)
            .get("coordinationId")
            .longValue();
    return new OwnVisit(cookie, customerId, id, candidateOf(id));
  }

  private long customerOf(RequestFixture f, String name) {
    return insertCustomer(f.owner().office().getId(), f.owner().membership().getId(), name);
  }

  private static String mergeBody(long primary, long merged) {
    return "{\"primaryCustomerId\":"
        + primary
        + ",\"mergedCustomerId\":"
        + merged
        + ",\"conflictResolutionNote\":\"중복 등록\",\"mergedCustomerVersion\":1}";
  }

  private ResultActions merge(long primary, long merged, Cookie cookie) throws Exception {
    return mockMvc.perform(
        jsonPostAs("/api/customers/merge", mergeBody(primary, merged), cookie)
            .header("If-Match", "1"));
  }

  @Test
  void 고객이_시간을_거둔_뒤_늦게_적은_이전_통화는_이력으로만_남는다() throws Exception {
    RequestFixture f = requestFixture();
    long id = freshCoordination(f, "김철회");
    LocalDate day = today().plusDays(4);
    String token = issueToken(f.cookie(), id);
    sendTimes(token, slot(day, 9, 11), "times-1");
    sendTimes(token, "", "times-2");
    assertThat(coordinationStatus(id)).isEqualTo("TIME_COLLECTING");

    recordTimes(id, availability(day, 9, 11, minutesAgo(10)), f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("TIME_COLLECTING"));

    get(base(id), f.cookie())
        .andExpect(jsonPath("$.status").value("TIME_COLLECTING"))
        .andExpect(jsonPath("$.customerTimeSlots.length()").value(0));
    get(base(id) + "/staff-coordination", f.cookie())
        .andExpect(jsonPath("$.customerAvailability.inUse").value(false))
        .andExpect(jsonPath("$.customerAvailability.timeSlots.length()").value(1));
  }

  @Test
  void 나중에_입력해도_먼저_들은_시간은_더_최근에_들은_시간을_덮지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long id = freshCoordination(f, "김순서");
    LocalDate day = today().plusDays(4);
    recordTimes(id, availability(day, 13, 15, minutesAgo(10)), f.cookie())
        .andExpect(status().isCreated());
    recordTimes(id, availability(day, 9, 11, minutesAgo(60)), f.cookie())
        .andExpect(status().isCreated());

    get(base(id), f.cookie())
        .andExpect(jsonPath("$.customerTimeSlots.length()").value(1))
        .andExpect(jsonPath("$.customerTimeSlots[0].startsAt").value(day + "T13:00:00+09:00"));
  }

  @Test
  void 직원_기록_뒤에_고객이_같은_시간을_새로_보내면_고객_응답을_쓰고_재전송이면_그대로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    long id = freshCoordination(f, "김재응답");
    LocalDate day = today().plusDays(4);
    String token = issueToken(f.cookie(), id);
    sendTimes(token, slot(day, 9, 11), "times-1");
    recordTimes(id, availability(day, 13, 15, Instant.now().toString()), f.cookie())
        .andExpect(status().isCreated());

    sendTimes(token, slot(day, 9, 11), "times-1");
    get(base(id), f.cookie())
        .andExpect(jsonPath("$.customerTimeSlots[0].startsAt").value(day + "T13:00:00+09:00"));

    sendTimes(token, slot(day, 9, 11), "times-2");
    get(base(id), f.cookie())
        .andExpect(jsonPath("$.customerTimeSlots.length()").value(1))
        .andExpect(jsonPath("$.customerTimeSlots[0].startsAt").value(day + "T09:00:00+09:00"));
  }

  @Test
  void 이동하는_동안_다른_방문이_있는_고객은_함께_볼_고객으로_넣지_못한다() throws Exception {
    RequestFixture f = requestFixture();
    addCandidateWithApproval(f);
    jdbcTemplate.update(
        "UPDATE visit_candidate_property SET travel_duration_minutes = 20 WHERE id = ?",
        f.candidateId());
    confirmedItem(f, "10:00", "10:30");
    OwnVisit own = otherManagersVisit(f, customerOf(f, "박이동"));
    insertBusyItem(
        own.coordinationId(),
        own.candidateId(),
        f.owner().office().getId(),
        today().plusDays(3),
        "10:40",
        "11:10",
        null);

    assertError(
            addCompanion(f.coordinationId(), own.customerId(), f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("CUSTOMER_CONFLICT")));
  }

  @Test
  void 건너뛰어_확정된_조율도_되돌리면_확정_방문을_남긴_채_다시_조율한다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long kept = confirmedItem(f, "10:00", "10:30");
    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CONFIRMED"));

    restore(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("FINAL_CONFIRMATION_REQUIRED"));

    assertThat(result(kept)).isEqualTo("SCHEDULED");
    confirm(
            f.coordinationId(),
            confirmBody(
                extra.candidateId(), today().plusDays(3), "14:00", "14:30", approverConsent()),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
    assertThat(result(kept)).isEqualTo("SCHEDULED");
  }

  @Test
  void 동행_일정과_겹치는_고객은_병합하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long companion = customerOf(f, "박동행");
    addCompanion(f.coordinationId(), companion, f.cookie()).andExpect(status().isOk());
    confirmedItem(f, "10:00", "10:30");
    OwnVisit own = otherManagersVisit(f, customerOf(f, "박동행 중복"));
    confirm(
            own.coordinationId(),
            confirmBody(
                own.candidateId(),
                today().plusDays(3),
                "10:00",
                "10:30",
                approverConsent() + customerConsent()),
            own.cookie())
        .andExpect(status().isCreated());

    assertError(merge(companion, own.customerId(), f.cookie()), ErrorCode.SCHEDULE_CONFLICT);
    assertError(merge(own.customerId(), companion, f.cookie()), ErrorCode.SCHEDULE_CONFLICT);
  }

  @Test
  void 고객_병합은_그_고객의_방문_확정이_끝날_때까지_기다린다() throws Exception {
    RequestFixture f = requestFixture();
    long primary = customerOf(f, "박대표");
    long merged = customerOf(f, "박중복");
    var pool = Executors.newSingleThreadExecutor();
    try {
      var merging =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    advisoryLock.lockForTransaction(
                        ScheduleLockKeys.customer(f.owner().office().getId(), merged));
                    var submitted = pool.submit(() -> merge(primary, merged, f.cookie()));
                    assertThat(waitsForUs(submitted)).isTrue();
                    return submitted;
                  });
      merging.get(60, TimeUnit.SECONDS).andExpect(status().isOk());
    } finally {
      pool.shutdownNow();
    }
  }

  private boolean waitsForUs(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() ="
                      + " ANY (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    return waiting;
  }

  @Test
  void 같은_고객의_대표_방문과_동행_방문을_동시에_확정해도_하나만_확정된다() throws Exception {
    RequestFixture f = requestFixture();
    long companion = customerOf(f, "박동시");
    addCompanion(f.coordinationId(), companion, f.cookie()).andExpect(status().isOk());
    OwnVisit own = otherManagersVisit(f, companion);
    LocalDate day = today().plusDays(3);
    String consents = approverConsent() + customerConsent();

    requireOneWinner(
        race(
            () ->
                confirm(
                    f.coordinationId(),
                    confirmBody(f.candidateId(), day, "10:00", "10:30", consents),
                    f.cookie()),
            () ->
                confirm(
                    own.coordinationId(),
                    confirmBody(own.candidateId(), day, "10:00", "10:30", consents),
                    own.cookie())),
        "CUSTOMER_CONFLICT");
    assertThat(scheduleItemCount(f.coordinationId()) + scheduleItemCount(own.coordinationId()))
        .isEqualTo(1);
  }

  private List<ResultActions> race(Callable<ResultActions> first, Callable<ResultActions> second)
      throws Exception {
    CountDownLatch start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<ResultActions>> running = new ArrayList<>();
      for (Callable<ResultActions> each : List.of(first, second)) {
        running.add(
            pool.submit(
                () -> {
                  start.await();
                  return each.call();
                }));
      }
      start.countDown();
      return List.of(
          running.get(0).get(60, TimeUnit.SECONDS), running.get(1).get(60, TimeUnit.SECONDS));
    } finally {
      pool.shutdownNow();
    }
  }

  private void requireOneWinner(List<ResultActions> results, String rule) throws Exception {
    List<ResultActions> losers =
        results.stream()
            .filter(result -> result.andReturn().getResponse().getStatus() >= 300)
            .toList();
    assertThat(losers).hasSize(1);
    assertError(losers.get(0), ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains(rule)));
  }

  private <R> R waiting(Runnable hold, Callable<R> other, Runnable whileWaiting) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<R> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    hold.run();
                    Future<R> submitted = pool.submit(other);
                    assertThat(waitsForUs(submitted)).isTrue();
                    whileWaiting.run();
                    return submitted;
                  });
      return running.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private void lockRow(String table, long id, String option) {
    jdbcTemplate.queryForObject(
        "SELECT id FROM " + table + " WHERE id = ? FOR UPDATE" + option, Long.class, id);
  }

  private String reissuedToken(Cookie cookie, long coordinationId) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs(base(coordinationId) + "/customer-link/reissue", "", cookie))
                .andExpect(status().isOk())
                .andReturn())
        .get("token")
        .asString();
  }

  private void requireCustomerMismatch(ResultActions result) throws Exception {
    assertError(result, ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("CUSTOMER_TIME_MISMATCH")));
  }

  @Test
  void 고객이_시간을_거두거나_바꾸기_전에_받은_전화_동의로는_확정하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    LocalDate day = today().plusDays(4);
    for (String answer : new String[] {"", slot(day, 13, 15)}) {
      long id = freshCoordination(f, "김번복");
      String token = issueToken(f.cookie(), id);
      sendTimes(token, slot(day, 9, 11), "times-1");
      sendTimes(token, answer, "times-2");
      String before =
          confirmBody(
              candidateOf(id), day, "10:00", "10:30", approverConsent() + customerConsent());

      requireCustomerMismatch(confirm(id, before, f.cookie()));
      reissuedToken(f.cookie(), id);
      requireCustomerMismatch(confirm(id, before, f.cookie()));
      assertThat(scheduleItemCount(id)).isZero();
    }
    long agreed = freshCoordination(f, "김합의");
    String token = issueToken(f.cookie(), agreed);
    sendTimes(token, slot(day, 9, 11), "times-1");
    sendTimes(token, "", "times-2");
    confirm(
            agreed,
            confirmBody(
                candidateOf(agreed),
                day,
                "10:00",
                "10:30",
                approverConsent() + customerConsentNow()),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
  }

  @Test
  void 전화로_시간을_바꿔_말했으면_그_전_통화의_동의로는_확정하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long id = freshCoordination(f, "김변경");
    LocalDate day = today().plusDays(4);
    recordTimes(id, availability(day, 13, 15, minutesAgo(1)), f.cookie())
        .andExpect(status().isCreated());

    requireCustomerMismatch(
        confirm(
            id,
            confirmBody(
                candidateOf(id), day, "10:00", "10:30", approverConsent() + customerConsent()),
            f.cookie()));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 승인자_조건이_바뀌기_전에_받은_전화_동의로는_예외_확정을_하지_않는다(boolean direct) throws Exception {
    RequestFixture f = requestFixture();
    jdbcTemplate.update(
        "UPDATE visit_approver_condition SET registered_at = now()"
            + (direct ? ", source = 'DIRECT', recorded_by_membership_id = NULL" : "")
            + " WHERE approval_id = ?",
        f.approvalId());
    LocalDate day = today().plusDays(3);
    String outside = customerConsentNow() + ",\"outsideApprovedTime\":true";

    assertError(
            confirm(
                f.coordinationId(),
                confirmBody(f.candidateId(), day, "19:00", "19:30", approverConsent() + outside),
                f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("WINDOW_MISMATCH")));
    confirm(
            f.coordinationId(),
            confirmBody(
                f.candidateId(),
                day,
                "19:00",
                "19:30",
                ",\"approverConsentMethod\":\"PHONE\",\"approverConsentedAt\":\""
                    + Instant.now()
                    + "\""
                    + outside),
            f.cookie())
        .andExpect(status().isCreated());
  }

  @Test
  void 고객이_같은_시간을_다시_보낸_뒤_늦게_적은_그_전_통화는_재응답을_덮지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long id = freshCoordination(f, "김재확인");
    LocalDate day = today().plusDays(4);
    String token = issueToken(f.cookie(), id);
    sendTimes(token, slot(day, 9, 11), "times-1");
    String heardAt = Instant.now().toString();
    sendTimes(token, slot(day, 9, 11), "times-2");

    recordTimes(id, availability(day, 13, 15, heardAt), f.cookie()).andExpect(status().isCreated());

    get(base(id), f.cookie())
        .andExpect(jsonPath("$.customerTimeSlots.length()").value(1))
        .andExpect(jsonPath("$.customerTimeSlots[0].startsAt").value(day + "T09:00:00+09:00"));
    get(base(id) + "/staff-coordination", f.cookie())
        .andExpect(jsonPath("$.customerAvailability.inUse").value(false));
  }

  private void revokeApproval(RequestFixture f) throws Exception {
    revokeApproval(f, f.coordinationId());
  }

  private void revokeApproval(RequestFixture f, long coordinationId) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                    base(coordinationId) + "/access-revocations",
                    "{\"approvalId\":"
                        + f.approvalId()
                        + ",\"revokedAt\":\""
                        + minutesAgo(1)
                        + "\",\"revocationReason\":\"점유자 요청\"}",
                    f.cookie())
                .header("If-Match", String.valueOf(coordinationVersion(coordinationId))))
        .andExpect(status().isOk());
  }

  private void requireRevokedReschedule(RequestFixture f, long kept) throws Exception {
    assertThat(result(kept)).isEqualTo("SCHEDULED");
    get(base(f.coordinationId()), f.cookie())
        .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"))
        .andExpect(jsonPath("$.scheduleItems[0].state").value("RESCHEDULE_REQUIRED"));
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT reschedule_trigger_type, reschedule_approval_id FROM visit_coordination"
                    + " WHERE id = ?",
                f.coordinationId()))
        .containsEntry("reschedule_trigger_type", "ACCESS_REVOKED")
        .containsEntry("reschedule_approval_id", f.approvalId());
  }

  @Test
  void 되돌린_뒤_승인이_철회된_방문이_있으면_다시_건너뛰어도_전체를_확정하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long kept = confirmedItem(f, "10:00", "10:30");
    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(jsonPath("$.status").value("CONFIRMED"));
    restore(f.coordinationId(), extra.candidateId(), f.cookie()).andExpect(status().isOk());
    revokeApproval(f);

    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"));

    requireRevokedReschedule(f, kept);
  }

  @Test
  void 마지막_매물을_전화로_확정해도_승인이_철회된_방문이_남아_있으면_재조율로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long kept = confirmedItem(f, "10:00", "10:30");
    revokeApproval(f);

    confirm(
            f.coordinationId(),
            confirmBody(
                extra.candidateId(), today().plusDays(3), "14:00", "14:30", approverConsent()),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("RESCHEDULE_REQUIRED"));

    requireRevokedReschedule(f, kept);
  }

  @Test
  void 승인자가_마지막_매물을_골라도_승인이_철회된_방문이_남아_있으면_재조율로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long kept = confirmedItem(f, "10:00", "10:30");
    revokeApproval(f);
    long requestId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            requestUrl(f.coordinationId()),
                            requestBody(extra.candidateId(), today().plusDays(3), "14:00", "14:30"),
                            f.cookie()))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();

    selectNow(issueApproverToken(f.cookie(), extra.propertyId(), extra.approvalId()), requestId)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    requireRevokedReschedule(f, kept);
  }

  @Test
  void 고객이_시간을_거두면_확정한_방문도_다시_합의해야_전체를_확정한다() throws Exception {
    RequestFixture f = requestFixture();
    LocalDate day = today().plusDays(3);
    ExtraCandidate extra = addCandidateWithApproval(f);
    String token = reissuedToken(f.cookie(), f.coordinationId());
    sendTimes(token, slot(day, 10, 16), "times-1");
    long kept = confirmedItem(f, "10:00", "10:30");
    sendTimes(token, "", "times-2");

    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"));
    get(base(f.coordinationId()), f.cookie())
        .andExpect(jsonPath("$.scheduleItems[0].state").value("RESCHEDULE_REQUIRED"));

    confirm(
            f.coordinationId(),
            confirmBody(
                f.candidateId(),
                day,
                "11:00",
                "11:30",
                approverConsent() + customerConsentNow() + ",\"replacesScheduleItemId\":" + kept),
            f.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
  }

  @Test
  void 출입승인_철회는_승인을_기다리는_동안_조율을_잡고_있지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long kept = confirmedItem(f, "10:00", "10:30");

    waiting(
        () -> lockRow("property_access_approval", f.approvalId(), ""),
        () -> {
          revokeApproval(f);
          return true;
        },
        () -> lockRow("visit_coordination", f.coordinationId(), " NOWAIT"));

    requireRevokedReschedule(f, kept);
  }

  @Test
  void 전화_확정은_승인을_기다리는_동안_조율을_잡고_있지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    String body =
        confirmBody(f.candidateId(), today().plusDays(3), "10:00", "10:30", approverConsent());

    waiting(
            () -> lockRow("property_access_approval", f.approvalId(), ""),
            () -> confirm(f.coordinationId(), body, f.cookie()),
            () -> lockRow("visit_coordination", f.coordinationId(), " NOWAIT"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.coordinationStatus").value("CONFIRMED"));
  }

  @Test
  void 잠금을_기다리는_사이_담당자가_바뀌면_건너뛰지_않고_충돌로_응답한다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long office = f.owner().office().getId();
    long agent = staffIn(f.owner().office(), OfficeMembershipRole.AGENT).membership().getId();

    ResultActions skipped =
        waiting(
            () ->
                advisoryLock.lockForTransaction(
                    ScheduleLockKeys.manager(office, f.owner().membership().getId())),
            () -> skip(f.coordinationId(), extra.candidateId(), f.cookie()),
            () ->
                jdbcTemplate.update(
                    "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
                    agent,
                    f.coordinationId()));

    assertError(skipped, ErrorCode.VERSION_CONFLICT);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT skipped_at IS NULL FROM visit_candidate_property WHERE id = ?",
                Boolean.class,
                extra.candidateId()))
        .isTrue();
  }

  @Test
  void 다른_조율의_신청을_마감하는_확정은_조율을_번호_순서로_잠근다() throws Exception {
    RequestFixture f = requestFixture();
    long pending = submit(f);
    long later = freshCoordination(f, "김나중");
    String body =
        confirmBody(
            candidateOf(later),
            today().plusDays(3),
            "10:00",
            "10:30",
            approverConsent() + customerConsent());

    waiting(
            () -> lockRow("visit_coordination", f.coordinationId(), ""),
            () -> confirm(later, body, f.cookie()),
            () -> lockRow("visit_coordination", later, " NOWAIT"))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.closedRequestCount").value(1));

    assertThat(requestStatus(pending)).isEqualTo("TIME_CLOSED");
  }

  private void requireNoServerError(List<ResultActions> results) {
    assertThat(results)
        .allSatisfy(
            result ->
                assertThat(result.andReturn().getResponse().getStatus())
                    .as(result.andReturn().getResponse().getContentAsString())
                    .isLessThan(500));
  }

  @Test
  void 승인자_선택도_마감할_다른_조율까지_번호_순서로_잠근다() throws Exception {
    RequestFixture f = requestFixture();
    long pending = submit(f);
    SecondRequest later = secondRequest(f, f.cookie(), "10:00", "10:30", 9, 12);
    String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

    waiting(
            () -> lockRow("visit_coordination", f.coordinationId(), ""),
            () -> selectNow(token, later.requestId()),
            () -> lockRow("visit_coordination", later.coordinationId(), " NOWAIT"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.requestStatus").value("CONFIRMED"));

    assertThat(requestStatus(pending)).isEqualTo("TIME_CLOSED");
  }

  @Test
  void 전화_확정과_승인자_선택이_같은_매물의_같은_시간에_겹치면_하나만_확정된다() throws Exception {
    for (int round = 0; round < 3; round++) {
      RequestFixture f = requestFixture();
      long pending = submit(f);
      long later = freshCoordination(f, "김동시");
      String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());
      String body =
          confirmBody(
              candidateOf(later),
              today().plusDays(3),
              "10:00",
              "10:30",
              approverConsent() + customerConsent());

      requireNoServerError(
          race(() -> selectNow(token, pending), () -> confirm(later, body, f.cookie())));

      assertThat(scheduleItemCount(f.coordinationId()) + scheduleItemCount(later)).isEqualTo(1);
    }
  }

  @Test
  void 함께_볼_고객_추가와_그_고객의_확정이_겹치면_하나만_된다() throws Exception {
    RequestFixture f = requestFixture();
    long companion = customerOf(f, "박추가");
    confirmedItem(f, "10:00", "10:30");
    OwnVisit own = otherManagersVisit(f, companion);
    String body =
        confirmBody(
            own.candidateId(),
            today().plusDays(3),
            "10:00",
            "10:30",
            approverConsent() + customerConsent());

    requireOneWinner(
        race(
            () -> addCompanion(f.coordinationId(), companion, f.cookie()),
            () -> confirm(own.coordinationId(), body, own.cookie())),
        "CUSTOMER_CONFLICT");
  }

  @Test
  void 출입승인_철회와_승인자_선택이_겹쳐도_서버_오류가_나지_않는다() throws Exception {
    for (int round = 0; round < 3; round++) {
      RequestFixture f = requestFixture();
      long pending = submit(f);
      long other = freshCoordination(f, "김철회");
      String token = issueApproverToken(f.cookie(), f.propertyId(), f.approvalId());

      requireNoServerError(
          race(
              () -> selectNow(token, pending),
              () ->
                  mockMvc.perform(
                      jsonPostAs(
                              base(other) + "/access-revocations",
                              "{\"approvalId\":"
                                  + f.approvalId()
                                  + ",\"revokedAt\":\""
                                  + minutesAgo(1)
                                  + "\",\"revocationReason\":\"점유자 요청\"}",
                              f.cookie())
                          .header("If-Match", String.valueOf(coordinationVersion(other))))));
    }
  }

  @Test
  void 건너뛰는_사이_다른_조율에서_출입승인을_철회하면_확정하지_않고_재조율로_둔다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long kept = confirmedItem(f, "10:00", "10:30");
    long other = freshCoordination(f, "김철회");

    waiting(
            () -> {
              try {
                revokeApproval(f, other);
              } catch (Exception failed) {
                throw new IllegalStateException(failed);
              }
            },
            () -> skip(f.coordinationId(), extra.candidateId(), f.cookie()),
            () -> {})
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"));

    requireRevokedReschedule(f, kept);
  }

  private Integer travelMinutes(long coordinationId) {
    return jdbcTemplate.queryForObject(
        "SELECT (extract(epoch FROM travel_ends_at - scheduled_end_at) / 60)::int FROM"
            + " visit_schedule_item WHERE coordination_id = ? AND result <> 'CANCELLED'",
        Integer.class,
        coordinationId);
  }

  private void moveVisit(long coordinationId, int startedMinutesAgo, int endedMinutesAgo) {
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = now() - ? * interval '1 minute',"
            + " scheduled_end_at = now() - ? * interval '1 minute' WHERE coordination_id = ?",
        startedMinutesAgo,
        endedMinutesAgo,
        coordinationId);
  }

  @Test
  void 되돌렸다가_다시_건너뛰면_마지막_방문의_이동시간을_비운다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = skippedNext(f);
    assertThat(travelMinutes(f.coordinationId())).isNull();

    restore(f.coordinationId(), extra.candidateId(), f.cookie()).andExpect(status().isOk());
    assertThat(travelMinutes(f.coordinationId())).isEqualTo(15);

    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CONFIRMED"));
    assertThat(travelMinutes(f.coordinationId())).isNull();
  }

  @Test
  void 방문이_끝난_뒤_되돌려도_아직_남은_이동시간은_잡는다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = skippedNext(f);
    moveVisit(f.coordinationId(), 40, 5);

    restore(f.coordinationId(), extra.candidateId(), f.cookie()).andExpect(status().isOk());

    assertThat(travelMinutes(f.coordinationId())).isEqualTo(15);
  }

  @Test
  void 이동까지_끝난_방문은_되돌려도_이동시간을_새로_잡지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = skippedNext(f);
    moveVisit(f.coordinationId(), 60, 20);

    restore(f.coordinationId(), extra.candidateId(), f.cookie()).andExpect(status().isOk());

    assertThat(travelMinutes(f.coordinationId())).isNull();
  }

  @Test
  void 마친_방문만_남기고_건너뛰면_방문_완료로_끝낸다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = addCandidateWithApproval(f);
    long done = confirmedItem(f, "10:00", "10:30");
    moveVisit(f.coordinationId(), 90, 60);
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/visit-schedule-items/" + done + "/result",
                "{\"result\":\"COMPLETED\",\"actualVisitedAt\":\"" + minutesAgo(80) + "\"}",
                f.cookie(),
                coordinationVersion(f.coordinationId())))
        .andExpect(status().isOk());

    skip(f.coordinationId(), extra.candidateId(), f.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("VISIT_COMPLETED"));
  }

  @Test
  void 이동시간이_다른_방문과_겹치는_고객은_병합하지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    addCandidateWithApproval(f);
    jdbcTemplate.update(
        "UPDATE visit_candidate_property SET travel_duration_minutes = 20 WHERE id = ?",
        f.candidateId());
    confirmedItem(f, "10:00", "10:30");
    OwnVisit own = otherManagersVisit(f, customerOf(f, "이수요 중복"));
    insertBusyItem(
        own.coordinationId(),
        own.candidateId(),
        f.owner().office().getId(),
        today().plusDays(3),
        "10:40",
        "11:10",
        null);

    assertError(merge(f.customer(), own.customerId(), f.cookie()), ErrorCode.SCHEDULE_CONFLICT);
    assertError(merge(own.customerId(), f.customer(), f.cookie()), ErrorCode.SCHEDULE_CONFLICT);
  }

  private ExtraCandidate skippedNext(RequestFixture f) throws Exception {
    ExtraCandidate extra = addCandidateWithApproval(f);
    jdbcTemplate.update(
        "UPDATE visit_candidate_property SET travel_duration_minutes = 15 WHERE id = ?",
        f.candidateId());
    skip(f.coordinationId(), extra.candidateId(), f.cookie()).andExpect(status().isOk());
    confirmedItem(f, "10:00", "10:30");
    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
    return extra;
  }

  @Test
  void 매물을_되돌리면_앞서_확정한_방문의_이동시간을_다시_잡는다() throws Exception {
    RequestFixture f = requestFixture();
    LocalDate day = today().plusDays(3);
    ExtraCandidate extra = skippedNext(f);

    restore(f.coordinationId(), extra.candidateId(), f.cookie()).andExpect(status().isOk());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT travel_starts_at = scheduled_end_at AND travel_ends_at = scheduled_end_at"
                    + " + interval '15 minutes' FROM visit_schedule_item WHERE coordination_id = ?",
                Boolean.class,
                f.coordinationId()))
        .isTrue();
    long next = freshCoordination(f, "김다음");
    assertError(
            confirm(
                next,
                confirmBody(
                    candidateOf(next),
                    day,
                    "10:35",
                    "11:05",
                    approverConsent() + customerConsentNow()),
                f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", hasItem("TRAVEL_CONFLICT")));
  }

  @Test
  void 되돌리면_필요한_이동시간에_다른_방문이_있으면_되돌리지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = skippedNext(f);
    long other = freshCoordination(f, "김겹침");
    insertBusyItem(
        other,
        candidateOf(other),
        f.owner().office().getId(),
        today().plusDays(3),
        "10:35",
        "11:05",
        null);

    assertError(
            restore(f.coordinationId(), extra.candidateId(), f.cookie()),
            ErrorCode.APPROVER_CONDITION_VIOLATED)
        .andExpect(jsonPath("$.violatedRules", contains("TRAVEL_CONFLICT")));

    assertThat(coordinationStatus(f.coordinationId())).isEqualTo("CONFIRMED");
    get(base(f.coordinationId()) + "/staff-coordination", f.cookie())
        .andExpect(jsonPath("$.skippedCandidates.length()").value(1));
  }

  @Test
  void 같은_매물을_동시에_되돌려도_한_번만_되돌린다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = skippedNext(f);

    for (ResultActions result :
        race(
            () -> restore(f.coordinationId(), extra.candidateId(), f.cookie()),
            () -> restore(f.coordinationId(), extra.candidateId(), f.cookie()))) {
      result
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.status").value("FINAL_CONFIRMATION_REQUIRED"));
    }

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM visit_coordination_staff_event WHERE coordination_id = ? AND"
                    + " event_type = 'CANDIDATE_RESTORED'",
                Long.class,
                f.coordinationId()))
        .isEqualTo(1);
    assertThat(travelMinutes(f.coordinationId())).isEqualTo(15);
  }

  @Test
  void 되돌리기와_그_이동시간에_드는_확정이_겹치면_하나만_된다() throws Exception {
    RequestFixture f = requestFixture();
    ExtraCandidate extra = skippedNext(f);
    OwnVisit next = visitOf(f.cookie(), customerOf(f, "김다음"));
    String body =
        confirmBody(
            next.candidateId(),
            today().plusDays(3),
            "10:35",
            "11:05",
            approverConsent() + customerConsent());

    requireOneWinner(
        race(
            () -> restore(f.coordinationId(), extra.candidateId(), f.cookie()),
            () -> confirm(next.coordinationId(), body, f.cookie())),
        "TRAVEL_CONFLICT");

    boolean restored = travelMinutes(f.coordinationId()) != null;
    assertThat(scheduleItemCount(next.coordinationId())).isEqualTo(restored ? 0 : 1);
    assertThat(coordinationStatus(f.coordinationId()))
        .isEqualTo(restored ? "FINAL_CONFIRMATION_REQUIRED" : "CONFIRMED");
  }

  @Test
  void 같은_멱등_키로_보낸_고객_시간_기록은_첫_응답을_그대로_돌려준다() throws Exception {
    RequestFixture f = requestFixture();
    long id = freshCoordination(f, "김재전송");
    String body = availability(today().plusDays(4), 13, 15, minutesAgo(10));
    JsonNode[] replies = new JsonNode[2];
    for (int i = 0; i < 2; i++) {
      replies[i] =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(base(id) + "/customer-availability", body, f.cookie())
                          .header("Idempotency-Key", "heard-1"))
                  .andExpect(status().isCreated())
                  .andReturn());
    }
    assertThat(replies[1]).isEqualTo(replies[0]);
  }
}
