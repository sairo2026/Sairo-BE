package com.sairo.be.domain.visit.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ApproverAccountTestBase;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/** 부분 재조율 대안의 방문 순서와, 서로 다른 매물 선택이 같은 중개사·고객 자원에서 동시에 확정되는 경우를 검사한다. */
@IntegrationTest
class VisitRescheduleOrderIntegrationTest extends ApproverAccountTestBase {

  private record Desk(TestData.Staff staff, Cookie cookie) {

    long membershipId() {
      return staff.membership().getId();
    }
  }

  private record Approval(long propertyId, long approvalId, String token) {}

  private record Trip(
      Desk desk,
      long coordinationId,
      Approval first,
      Approval middle,
      Approval last,
      long firstItem,
      long middleItem,
      long lastItem) {}

  private Desk owner() {
    TestData.Staff staff = newStaff(OfficeMembershipRole.OWNER);
    return new Desk(staff, cookieOf(staff));
  }

  private Approval approvalWithCondition(Desk desk, long propertyId) throws Exception {
    long approvalId = registerApproval(desk.cookie(), propertyId, null, -1, 30);
    String token = issueApproverToken(desk.cookie(), propertyId, approvalId);
    mockMvc
        .perform(jsonPutAs(conditionsUrl(token), conditionJson(false), null, null))
        .andExpect(status().isOk());
    return new Approval(propertyId, approvalId, token);
  }

  private long coordination(Desk desk, long customerId, Long... propertyIds) throws Exception {
    return createCoordination(
            desk.cookie(), customerId, null, today(), today().plusDays(10), propertyIds)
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

  private static String slot(LocalDate day, String from, String to) {
    return "{\"startsAt\":\""
        + day
        + "T"
        + from
        + ":00+09:00\",\"endsAt\":\""
        + day
        + "T"
        + to
        + ":00+09:00\"}";
  }

  private void customerTimes(Desk desk, long coordinationId, String... slots) throws Exception {
    String token = issueToken(desk.cookie(), coordinationId);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/public/customer-visit-links/" + token + "/available-times",
                "{\"timeSlots\":["
                    + String.join(",", slots)
                    + "],\"acknowledgedNoticeVersion\":\""
                    + NOTICE_VERSION
                    + "\","
                    + CONSENT_FIELD
                    + "}",
                null))
        .andExpect(status().isOk());
  }

  private void composeWithTravel(
      Desk desk, long coordinationId, int travelMinutes, long... candidateIds) throws Exception {
    String items =
        LongStream.range(0, candidateIds.length)
            .mapToObj(
                index ->
                    "{\"candidatePropertyId\":"
                        + candidateIds[(int) index]
                        + ",\"sortOrder\":"
                        + (index + 1)
                        + ",\"visitDurationMinutes\":30,\"travelDurationMinutes\":"
                        + travelMinutes
                        + "}")
            .collect(Collectors.joining(",", "{\"items\":[", "]}"));
    mockMvc
        .perform(
            jsonPutAs(
                "/api/visit-coordinations/" + coordinationId + "/schedule",
                items,
                desk.cookie(),
                coordinationVersion(coordinationId)))
        .andExpect(status().isOk());
  }

  private long submitRequest(
      Desk desk, long coordinationId, long candidateId, LocalDate day, String from, String to)
      throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        requestUrl(coordinationId),
                        requestBody(candidateId, day, from, to),
                        desk.cookie()))
                .andExpect(status().isCreated())
                .andReturn())
        .get("requestId")
        .longValue();
  }

  private Instant column(long itemId, String name) {
    return jdbcTemplate.queryForObject(
        "SELECT " + name + " FROM visit_schedule_item WHERE id = ?",
        (rs, rowNum) -> rs.getTimestamp(1).toInstant(),
        itemId);
  }

  /** P1 10:00, P2 11:00, P3 12:00(각 30분, 이동 15분)을 모두 확정한다. */
  private Trip confirmedTrip(LocalDate day) throws Exception {
    return confirmedTrip(day, "10", "11", "12", "16:00");
  }

  /** P1·P2·P3를 주어진 시 정각부터 30분씩(이동 15분) 모두 확정한다. 고객 가능 시간은 09:00부터 customerUntil까지다. */
  private Trip confirmedTrip(
      LocalDate day, String firstHour, String middleHour, String lastHour, String customerUntil)
      throws Exception {
    Desk desk = owner();
    long first = newProperty(desk.cookie());
    long middle = newProperty(desk.cookie());
    long last = newProperty(desk.cookie());
    long coordinationId =
        coordination(
            desk,
            createCustomer(desk.cookie(), "순서QA", null, desk.membershipId()),
            first,
            middle,
            last);
    Approval firstApproval = approvalWithCondition(desk, first);
    Approval middleApproval = approvalWithCondition(desk, middle);
    Approval lastApproval = approvalWithCondition(desk, last);
    customerTimes(desk, coordinationId, slot(day, "09:00", customerUntil));
    long c1 = candidateOf(coordinationId, first);
    long c2 = candidateOf(coordinationId, middle);
    long c3 = candidateOf(coordinationId, last);
    composeWithTravel(desk, coordinationId, 15, c1, c2, c3);
    long r1 = submitRequest(desk, coordinationId, c1, day, firstHour + ":00", firstHour + ":30");
    long r2 = submitRequest(desk, coordinationId, c2, day, middleHour + ":00", middleHour + ":30");
    long r3 = submitRequest(desk, coordinationId, c3, day, lastHour + ":00", lastHour + ":30");
    selectNow(firstApproval.token(), r1).andExpect(status().isOk());
    selectNow(middleApproval.token(), r2).andExpect(status().isOk());
    selectNow(lastApproval.token(), r3).andExpect(status().isOk());
    assertThat(coordinationStatus(coordinationId)).isEqualTo("CONFIRMED");
    return new Trip(
        desk,
        coordinationId,
        firstApproval,
        middleApproval,
        lastApproval,
        itemOfCandidate(coordinationId, c1),
        itemOfCandidate(coordinationId, c2),
        itemOfCandidate(coordinationId, c3));
  }

  /** 가운데 매물의 그날 허용 시간을 마지막 방문 뒤(12:30~13:30)로만 바꾼다. */
  private void moveMiddleWindowAfterLast(Trip trip, LocalDate day) throws Exception {
    String window =
        "[{\"windowType\":\"DATE\",\"weekday\":null,\"windowDate\":\""
            + day
            + "\",\"startsTime\":\"12:30\",\"endsTime\":\"13:30\",\"isException\":false}]";
    mockMvc
        .perform(
            jsonPutAs(
                conditionsUrl(trip.middle().token()),
                conditionJson(false, Map.of("windows", window, "impactAcknowledged", "true")),
                null,
                null))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(trip.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
  }

  @Test
  void 재조율_대안은_고정된_앞뒤_방문_사이에서_방문_순서와_이동시간을_지킨다() throws Exception {
    LocalDate day = visitDay();
    Trip trip = confirmedTrip(day);
    moveMiddleWindowAfterLast(trip, day);

    Instant earliest = column(trip.firstItem(), "travel_ends_at");
    Instant lastStart = column(trip.lastItem(), "scheduled_start_at");
    JsonNode detail =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet(
                        "/api/visit-coordinations/" + trip.coordinationId(), trip.desk().cookie()))
                .andExpect(status().isOk())
                .andReturn());
    List<String> outOfOrder = new ArrayList<>();
    for (JsonNode alternative : detail.get("alternatives")) {
      if (alternative.get("scheduleItemId").longValue() != trip.middleItem()) {
        continue;
      }
      Instant start = OffsetDateTime.parse(alternative.get("startAt").asString()).toInstant();
      Instant end = OffsetDateTime.parse(alternative.get("endAt").asString()).toInstant();
      if (start.isBefore(earliest) || end.plus(15, ChronoUnit.MINUTES).isAfter(lastStart)) {
        outOfOrder.add(alternative.get("startAt").asString());
      }
    }
    assertThat(outOfOrder).as("P1 이동 종료와 P3 시작 사이를 벗어난 P2 대안").isEmpty();
  }

  private void replaceMiddleWindow(Trip trip, LocalDate day, LocalTime from, LocalTime to) {
    long conditionId = activeConditionId(trip.middle().approvalId());
    jdbcTemplate.update(
        "DELETE FROM visit_approver_condition_window WHERE condition_id = ?", conditionId);
    jdbcTemplate.update(
        "INSERT INTO visit_approver_condition_window (condition_id, window_type, weekday,"
            + " window_date, starts_time, ends_time, is_exception) VALUES (?, 'DATE', NULL, ?, ?,"
            + " ?, false)",
        conditionId,
        day,
        from,
        to);
  }

  private static List<Long> longs(JsonNode array) {
    List<Long> values = new ArrayList<>();
    for (JsonNode element : array) {
      values.add(element.longValue());
    }
    return values;
  }

  private static Map<Long, String> stateOf(JsonNode scheduleItems) {
    Map<Long, String> states = new HashMap<>();
    for (JsonNode item : scheduleItems) {
      states.put(item.get("itemId").longValue(), item.get("state").asString());
    }
    return states;
  }

  private void assertTripUnmoved(Trip trip, Instant... starts) {
    assertThat(column(trip.firstItem(), "scheduled_start_at")).isEqualTo(starts[0]);
    assertThat(column(trip.middleItem(), "scheduled_start_at")).isEqualTo(starts[1]);
    assertThat(column(trip.lastItem(), "scheduled_start_at")).isEqualTo(starts[2]);
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE coordination_id = ? AND result ="
                    + " 'SCHEDULED'",
                trip.coordinationId()))
        .isEqualTo(3L);
  }

  @Test
  void 순서를_깨야만_가능한_허용_시간이면_가운데_방문의_대안은_없고_앞뒤_방문은_영향_없이_유지된다() throws Exception {
    LocalDate day = visitDay();
    Trip trip = confirmedTrip(day);
    Instant[] starts = {
      column(trip.firstItem(), "scheduled_start_at"),
      column(trip.middleItem(), "scheduled_start_at"),
      column(trip.lastItem(), "scheduled_start_at")
    };
    moveMiddleWindowAfterLast(trip, day);

    JsonNode detail =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet(
                        "/api/visit-coordinations/" + trip.coordinationId(), trip.desk().cookie()))
                .andExpect(status().isOk())
                .andReturn());

    assertThat(detail.get("alternatives")).isEmpty();
    assertThat(stateOf(detail.get("scheduleItems")))
        .containsEntry(trip.firstItem(), "VALID")
        .containsEntry(trip.middleItem(), "RESCHEDULE_REQUIRED")
        .containsEntry(trip.lastItem(), "VALID");
    assertTripUnmoved(trip, starts);
  }

  @Test
  void 재조율_전환_응답은_순서를_깨야만_가능한_가운데_방문을_대안_없음으로_알리고_앞뒤_방문은_옮기지_않는다() throws Exception {
    LocalDate day = visitDay();
    Trip trip = confirmedTrip(day);
    Instant[] starts = {
      column(trip.firstItem(), "scheduled_start_at"),
      column(trip.middleItem(), "scheduled_start_at"),
      column(trip.lastItem(), "scheduled_start_at")
    };
    replaceMiddleWindow(trip, day, LocalTime.of(12, 30), LocalTime.of(13, 30));

    JsonNode response =
        AuthFlowSupport.json(
            postVersioned(
                    "/api/visit-coordinations/" + trip.coordinationId() + "/reschedule",
                    "{}",
                    trip.desk().cookie(),
                    coordinationVersion(trip.coordinationId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESCHEDULE_REQUIRED"))
                .andReturn());

    assertThat(longs(response.get("noAlternativeScheduleItemIds")))
        .containsExactly(trip.middleItem());
    for (JsonNode alternative : response.get("alternatives")) {
      assertThat(alternative.get("scheduleItemId").longValue())
          .as("가운데 방문에는 대안이 없다")
          .isNotEqualTo(trip.middleItem());
    }
    assertTripUnmoved(trip, starts);
  }

  @Test
  void 재조율_중_일정_구성이_제안한_시각은_유지_방문의_순서와_이동시간을_지켜_그대로_변경_신청하면_접수된다() throws Exception {
    LocalDate day = visitDay();
    Trip trip = confirmedTrip(day, "13", "14", "16", "17:00");
    // 가운데 매물의 그날 허용 시간을 앞 방문보다 이른 오전과, 앞뒤 방문 사이의 14:45~15:30으로 바꾼다.
    String window =
        "[{\"windowType\":\"DATE\",\"weekday\":null,\"windowDate\":\""
            + day
            + "\",\"startsTime\":\"09:00\",\"endsTime\":\"11:00\",\"isException\":false},"
            + "{\"windowType\":\"DATE\",\"weekday\":null,\"windowDate\":\""
            + day
            + "\",\"startsTime\":\"14:45\",\"endsTime\":\"15:30\",\"isException\":false}]";
    mockMvc
        .perform(
            jsonPutAs(
                conditionsUrl(trip.middle().token()),
                conditionJson(false, Map.of("windows", window, "impactAcknowledged", "true")),
                null,
                null))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(trip.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");
    long c1 = candidateOf(trip.coordinationId(), trip.first().propertyId());
    long c2 = candidateOf(trip.coordinationId(), trip.middle().propertyId());

    JsonNode composed =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPutAs(
                        "/api/visit-coordinations/" + trip.coordinationId() + "/schedule",
                        "{\"items\":[{\"candidatePropertyId\":"
                            + c1
                            + ",\"sortOrder\":1,\"visitDurationMinutes\":30,"
                            + "\"travelDurationMinutes\":15},{\"candidatePropertyId\":"
                            + c2
                            + ",\"sortOrder\":2,\"visitDurationMinutes\":30,"
                            + "\"travelDurationMinutes\":15}]}",
                        trip.desk().cookie(),
                        coordinationVersion(trip.coordinationId())))
                .andExpect(status().isOk())
                .andReturn());
    String suggestedStart = null;
    String suggestedEnd = null;
    for (JsonNode item : composed.get("items")) {
      if (item.get("candidatePropertyId").longValue() == c2) {
        suggestedStart = item.get("suggestedStartAt").asString();
        suggestedEnd = item.get("suggestedEndAt").asString();
      }
    }
    assertThat(suggestedStart).isNotNull();
    assertThat(OffsetDateTime.parse(suggestedStart).toInstant())
        .as("P1 이동 종료보다 이른 P2 제안")
        .isAfterOrEqualTo(column(trip.firstItem(), "travel_ends_at"));

    mockMvc
        .perform(
            jsonPostAs(
                "/api/visit-schedule-items/" + trip.middleItem() + "/change-requests",
                "{\"requestedStartAt\":\""
                    + suggestedStart
                    + "\",\"requestedEndAt\":\""
                    + suggestedEnd
                    + "\",\"expectedDurationMinutes\":30}",
                trip.desk().cookie()))
        .andExpect(status().isCreated());
  }

  @Test
  void 마지막_방문_뒤로_순서를_바꾸는_변경_신청은_접수되지_않는다() throws Exception {
    LocalDate day = visitDay();
    Trip trip = confirmedTrip(day);
    moveMiddleWindowAfterLast(trip, day);

    mockMvc
        .perform(
            jsonPostAs(
                "/api/visit-schedule-items/" + trip.middleItem() + "/change-requests",
                "{\"requestedStartAt\":\""
                    + day
                    + "T12:30:00+09:00\",\"requestedEndAt\":\""
                    + day
                    + "T13:00:00+09:00\",\"expectedDurationMinutes\":30}",
                trip.desk().cookie()))
        .andExpect(status().isUnprocessableContent())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                "$.violatedRules", org.hamcrest.Matchers.hasItem("TRAVEL_CONFLICT")));
  }

  @Test
  void 앞뒤_방문이_확정된_뒤_가운데_매물의_새_신청은_방문_순서와_이동시간_안에서만_접수된다() throws Exception {
    LocalDate day = visitDay();
    Desk desk = owner();
    long first = newProperty(desk.cookie());
    long middle = newProperty(desk.cookie());
    long last = newProperty(desk.cookie());
    long coordinationId =
        coordination(
            desk,
            createCustomer(desk.cookie(), "순서신규QA", null, desk.membershipId()),
            first,
            middle,
            last);
    Approval firstApproval = approvalWithCondition(desk, first);
    approvalWithCondition(desk, middle);
    Approval lastApproval = approvalWithCondition(desk, last);
    customerTimes(desk, coordinationId, slot(day, "09:00", "16:00"));
    long c1 = candidateOf(coordinationId, first);
    long c2 = candidateOf(coordinationId, middle);
    long c3 = candidateOf(coordinationId, last);
    composeWithTravel(desk, coordinationId, 15, c1, c2, c3);
    long r1 = submitRequest(desk, coordinationId, c1, day, "10:00", "10:30");
    long r3 = submitRequest(desk, coordinationId, c3, day, "12:00", "12:30");
    selectNow(firstApproval.token(), r1).andExpect(status().isOk());
    selectNow(lastApproval.token(), r3).andExpect(status().isOk());
    Instant earliest = column(itemOfCandidate(coordinationId, c1), "travel_ends_at");
    Instant lastStart = column(itemOfCandidate(coordinationId, c3), "scheduled_start_at");

    JsonNode detail =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/visit-coordinations/" + coordinationId, desk.cookie()))
                .andExpect(status().isOk())
                .andReturn());
    for (JsonNode candidate : detail.get("candidateProperties")) {
      if (candidate.get("candidatePropertyId").longValue() != c2) {
        continue;
      }
      for (JsonNode slot : candidate.get("applicableSlots")) {
        Instant start = OffsetDateTime.parse(slot.get("startsAt").asString()).toInstant();
        Instant end = OffsetDateTime.parse(slot.get("endsAt").asString()).toInstant();
        assertThat(start).isAfterOrEqualTo(earliest);
        assertThat(end.plus(15, ChronoUnit.MINUTES)).isBeforeOrEqualTo(lastStart);
      }
    }

    mockMvc
        .perform(
            jsonPostAs(
                requestUrl(coordinationId), requestBody(c2, day, "12:45", "13:15"), desk.cookie()))
        .andExpect(status().isUnprocessableContent())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                "$.violatedRules", org.hamcrest.Matchers.hasItem("TRAVEL_CONFLICT")));
    submitRequest(desk, coordinationId, c2, day, "11:00", "11:30");
  }

  @Test
  void 앞뒤_방문_사이에_맞는_대안은_검사_결과와_함께_나오고_변경_신청은_재승인_요청_알림을_남긴다() throws Exception {
    LocalDate day = visitDay();
    Trip trip = confirmedTrip(day);
    String window =
        "[{\"windowType\":\"DATE\",\"weekday\":null,\"windowDate\":\""
            + day
            + "\",\"startsTime\":\"11:15\",\"endsTime\":\"11:45\",\"isException\":false}]";
    mockMvc
        .perform(
            jsonPutAs(
                conditionsUrl(trip.middle().token()),
                conditionJson(false, Map.of("windows", window, "impactAcknowledged", "true")),
                null,
                null))
        .andExpect(status().isOk());
    assertThat(coordinationStatus(trip.coordinationId())).isEqualTo("RESCHEDULE_REQUIRED");

    JsonNode detail =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet(
                        "/api/visit-coordinations/" + trip.coordinationId(), trip.desk().cookie()))
                .andExpect(status().isOk())
                .andReturn());
    List<String> starts = new ArrayList<>();
    for (JsonNode alternative : detail.get("alternatives")) {
      assertThat(alternative.get("scheduleItemId").longValue()).isEqualTo(trip.middleItem());
      JsonNode checks = alternative.get("checks");
      for (String key :
          List.of("customer", "broker", "approverCondition", "confirmedVisits", "travel")) {
        assertThat(checks.get(key).asString()).as(key).isEqualTo("PASSED");
      }
      starts.add(
          OffsetDateTime.parse(alternative.get("startAt").asString()).toLocalTime().toString());
    }
    assertThat(starts).containsExactly("11:15");

    long changeId =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/visit-schedule-items/" + trip.middleItem() + "/change-requests",
                            "{\"requestedStartAt\":\""
                                + day
                                + "T11:15:00+09:00\",\"requestedEndAt\":\""
                                + day
                                + "T11:45:00+09:00\",\"expectedDurationMinutes\":30}",
                            trip.desk().cookie()))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("requestId")
            .longValue();
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_notice WHERE request_id = ? AND notice_type ="
                    + " 'REAPPROVAL_REQUESTED' AND recipient_membership_id = ?",
                changeId,
                trip.desk().membershipId()))
        .isEqualTo(1L);
  }

  private record Reply(long requestId, String requestStatus, String failureCode) {}

  private List<MvcResult> race(List<Callable<MvcResult>> calls) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(calls.size());
    CountDownLatch start = new CountDownLatch(1);
    try {
      List<Future<MvcResult>> futures = new ArrayList<>();
      for (Callable<MvcResult> call : calls) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return call.call();
                }));
      }
      start.countDown();
      List<MvcResult> results = new ArrayList<>();
      for (Future<MvcResult> future : futures) {
        results.add(future.get(60, TimeUnit.SECONDS));
      }
      return results;
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 서로_다른_매물의_승인자가_같은_중개사_고객의_겹치는_신청을_동시에_선택하면_하나만_확정된다() throws Exception {
    LocalDate day = visitDay();
    Desk desk = owner();
    long first = newProperty(desk.cookie());
    long second = newProperty(desk.cookie());
    long coordinationId =
        coordination(
            desk, createCustomer(desk.cookie(), "동시QA", null, desk.membershipId()), first, second);
    Approval firstApproval = approvalWithCondition(desk, first);
    Approval secondApproval = approvalWithCondition(desk, second);
    customerTimes(desk, coordinationId, slot(day, "09:00", "16:00"));
    long c1 = candidateOf(coordinationId, first);
    long c2 = candidateOf(coordinationId, second);
    composeWithTravel(desk, coordinationId, 15, c1, c2);
    long r1 = submitRequest(desk, coordinationId, c1, day, "10:00", "10:30");
    long r2 = submitRequest(desk, coordinationId, c2, day, "10:10", "10:40");

    List<MvcResult> results =
        race(
            List.of(
                () -> selectNow(firstApproval.token(), r1).andReturn(),
                () -> selectNow(secondApproval.token(), r2).andReturn()));

    List<Reply> replies = new ArrayList<>();
    for (MvcResult result : results) {
      assertThat(result.getResponse().getStatus()).isEqualTo(200);
      JsonNode body = AuthFlowSupport.json(result);
      JsonNode code = body.get("revalidation").get("failureCode");
      replies.add(
          new Reply(
              body.get("requestId").longValue(),
              body.get("requestStatus").asString(),
              code == null || code.isNull() ? null : code.asString()));
    }
    assertThat(replies)
        .extracting(Reply::requestStatus)
        .containsExactlyInAnyOrder("CONFIRMED", "REVALIDATION_FAILED");
    assertThat(
            replies.stream()
                .filter(reply -> "REVALIDATION_FAILED".equals(reply.requestStatus()))
                .findFirst()
                .orElseThrow()
                .failureCode())
        .isIn("CUSTOMER_CONFLICT", "BROKER_CONFLICT", "TRAVEL_CONFLICT");
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE coordination_id = ? AND result ="
                    + " 'SCHEDULED'",
                coordinationId))
        .isEqualTo(1L);
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_revalidation WHERE request_id IN (?, ?)",
                r1,
                r2))
        .isEqualTo(2L);
  }

  @Test
  void 확정_취소_뒤_마감된_신청은_그대로_두고_같은_중개사의_새_신청만_승인자_선택과_재검증으로_확정된다() throws Exception {
    LocalDate day = visitDay();
    Desk desk = owner();
    TestData.Staff agentStaff = staffIn(desk.staff().office(), OfficeMembershipRole.AGENT);
    Desk agent = new Desk(agentStaff, cookieOf(agentStaff));
    long property = newProperty(desk.cookie());
    Approval approval = approvalWithCondition(desk, property);
    long ownerCoordination =
        coordination(
            desk, createCustomer(desk.cookie(), "취소QA", null, desk.membershipId()), property);
    long agentCoordination =
        coordination(
            agent, createCustomer(agent.cookie(), "재신청QA", null, agent.membershipId()), property);
    customerTimes(desk, ownerCoordination, slot(day, "09:00", "16:00"));
    customerTimes(agent, agentCoordination, slot(day, "09:00", "16:00"));
    long ownerCandidate = candidateOf(ownerCoordination, property);
    long agentCandidate = candidateOf(agentCoordination, property);
    composeWithTravel(desk, ownerCoordination, 0, ownerCandidate);
    composeWithTravel(agent, agentCoordination, 0, agentCandidate);
    long ownerRequest =
        submitRequest(desk, ownerCoordination, ownerCandidate, day, "10:00", "10:30");
    long closedRequest =
        submitRequest(agent, agentCoordination, agentCandidate, day, "10:15", "10:45");
    selectNow(approval.token(), ownerRequest).andExpect(status().isOk());
    assertThat(requestStatus(closedRequest)).isEqualTo("TIME_CLOSED");

    long ownerItem = itemOfCandidate(ownerCoordination, ownerCandidate);
    patchResultAsScheduled(
            desk.cookie(),
            ownerItem,
            "{\"result\":\"CANCELLED\",\"cancelReasonCode\":\"CUSTOMER_REASON\"}",
            coordinationVersion(ownerCoordination))
        .andExpect(status().isOk());
    assertThat(requestStatus(closedRequest)).isEqualTo("TIME_CLOSED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE candidate_property_id = ?",
                agentCandidate))
        .isZero();

    long again = submitRequest(agent, agentCoordination, agentCandidate, day, "10:15", "10:45");
    assertThat(again).isNotEqualTo(closedRequest);
    selectNow(approval.token(), again)
        .andExpect(status().isOk())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.revalidation.result")
                .value("PASSED"));
    assertThat(requestStatus(again)).isEqualTo("CONFIRMED");
    assertThat(requestStatus(closedRequest)).isEqualTo("TIME_CLOSED");
    assertThat(
            count(
                "SELECT count(*) FROM visit_request_revalidation WHERE request_id = ? AND result ="
                    + " 'PASSED'",
                again))
        .isEqualTo(1L);
  }
}
