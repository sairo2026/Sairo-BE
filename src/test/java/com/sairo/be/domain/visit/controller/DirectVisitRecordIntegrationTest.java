package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitSelectionTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(properties = "sairo.visit.direct-record-enabled=true")
class DirectVisitRecordIntegrationTest extends VisitSelectionTestBase {

  private static final String BASE = "/api/visit-coordinations";
  private static final String RECORDS = BASE + "/direct-records";

  private record Office(TestData.Staff owner, Cookie cookie, long officeId, long membershipId) {}

  private Office office() {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    return new Office(owner, cookieOf(owner), owner.office().getId(), owner.membership().getId());
  }

  private static Instant ago(long minutes) {
    return Instant.now().minus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
  }

  private static String visit(long propertyId, Instant start, Instant end) {
    return "{\"propertyId\":"
        + propertyId
        + ",\"visitedAt\":\""
        + start
        + "\""
        + (end == null ? "" : ",\"endedAt\":\"" + end + "\"")
        + "}";
  }

  private static String body(String visits, String extra, Long... customers) {
    return "{\"visits\":["
        + visits
        + "],\"customerIds\":["
        + Arrays.stream(customers).map(String::valueOf).collect(Collectors.joining(","))
        + "]"
        + extra
        + "}";
  }

  private ResultActions record(String body, String key, Cookie cookie) throws Exception {
    var request = jsonPostAs(RECORDS, body, cookie);
    if (key != null) {
      request.header("Idempotency-Key", key);
    }
    return mockMvc.perform(request);
  }

  private ResultActions record(String body, Cookie cookie) throws Exception {
    return record(body, UUID.randomUUID().toString(), cookie);
  }

  private JsonNode recorded(String body, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(record(body, cookie).andExpect(status().isCreated()).andReturn());
  }

  private ResultActions attach(long id, String customers, Object version, Cookie cookie)
      throws Exception {
    var request =
        jsonPostAs(
            BASE + "/" + id + "/direct-record/customers",
            "{\"customerIds\":[" + customers + "]}",
            cookie);
    if (version != null) {
      request.header("If-Match", String.valueOf(version));
    }
    return mockMvc.perform(request);
  }

  private JsonNode read(String url, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
  }

  private long count(String sql, Object... args) {
    Long value = jdbcTemplate.queryForObject(sql, Long.class, args);
    return value == null ? -1 : value;
  }

  private long busy(Office office, long customer, long property, Instant start, Instant end) {
    long candidate =
        insertCoordinationWithCandidate(
            new TestStaffRef(office.officeId(), office.membershipId()),
            customer,
            property,
            "CONFIRMED");
    return busyItem(office.officeId(), candidate, start, end);
  }

  private long busyItem(long officeId, long candidate, Instant start, Instant end) {
    return count(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result) VALUES (?, ?, ?, ?, ?,"
            + " 1, 'SCHEDULED') RETURNING id",
        coordinationOfCandidate(candidate),
        officeId,
        candidate,
        Timestamp.from(start),
        Timestamp.from(end));
  }

  @Test
  void 직접_기록한_방문은_조율_고객_매물_달력_정산에_같은_방문으로_나온다() throws Exception {
    Office o = office();
    long first = insertCustomer(o.officeId(), o.membershipId(), "대표고객");
    long second = insertCustomer(o.officeId(), o.membershipId(), "동행고객");
    long property = newProperty(o.cookie());
    long other = newProperty(o.cookie());
    Instant start = ago(5);
    JsonNode saved =
        recorded(
            body(
                visit(property, start, ago(3)) + "," + visit(other, ago(2), ago(1)),
                "",
                first,
                second),
            o.cookie());
    long id = saved.get("coordinationId").longValue();

    assertThat(saved.get("status").asString()).isEqualTo("VISIT_COMPLETED");
    assertThat(saved.get("customerId").longValue()).isEqualTo(first);
    assertThat(saved.get("visits")).hasSize(2);
    assertThat(saved.get("overlaps")).isEmpty();
    JsonNode direct = saved.get("directRecord");
    assertThat(direct.get("recordedByName").asString()).isNotBlank();
    assertThat(direct.get("recordedAt").asString()).isNotBlank();
    assertThat(direct.get("approverApprovalRecorded").booleanValue()).isFalse();
    assertThat(direct.get("customerConsentRecorded").booleanValue()).isFalse();
    assertThat(direct.get("customers")).hasSize(2);

    mockMvc
        .perform(authedGet(BASE + "?status=VISIT_COMPLETED", o.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.directRecordEnabled").value(true))
        .andExpect(jsonPath("$.items.length()").value(1))
        .andExpect(jsonPath("$.items[0].coordinationId").value(id))
        .andExpect(jsonPath("$.items[0].directlyRecorded").value(true));
    mockMvc
        .perform(authedGet(BASE + "/" + id, o.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.scheduleItems[*].result").value(contains("COMPLETED", "COMPLETED")))
        .andExpect(jsonPath("$.directRecord.approverApprovalRecorded").value(false))
        .andExpect(jsonPath("$.directRecord.customers.length()").value(2))
        .andExpect(jsonPath("$.confirmedScheduleVersion").value(nullValue()));
    for (long customer : new long[] {first, second}) {
      mockMvc
          .perform(authedGet("/api/customers/" + customer, o.cookie()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.visits.length()").value(1))
          .andExpect(jsonPath("$.visits[0].coordinationId").value(id))
          .andExpect(jsonPath("$.visits[0].directlyRecorded").value(true));
    }
    mockMvc
        .perform(authedGet("/api/properties/" + property, o.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visits.length()").value(1))
        .andExpect(jsonPath("$.visits[0].coordinationId").value(id))
        .andExpect(jsonPath("$.visits[0].result").value("COMPLETED"))
        .andExpect(jsonPath("$.visits[0].directlyRecorded").value(true))
        .andExpect(jsonPath("$.unlinkedVisits.length()").value(0));
    LocalDate day = start.atZone(KST).toLocalDate();
    mockMvc
        .perform(authedGet("/api/home/calendar?date=" + day, o.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visits[?(@.coordinationId == " + id + ")]").isNotEmpty());
    JsonNode month = read("/api/settlements/" + YearMonth.from(day), o.cookie());
    assertThat(month.get("visitCompletedCount").longValue()).isPositive();
    assertThat(month.get("coordinationVisitCompletedCount").longValue()).isEqualTo(1);

    assertThat(count("SELECT count(*) FROM visit_request WHERE coordination_id = ?", id)).isZero();
    assertThat(
            count(
                "SELECT count(*) FROM visit_schedule_item WHERE coordination_id = ? AND"
                    + " confirmed_request_id IS NOT NULL",
                id))
        .isZero();
    assertThat(
            count(
                "SELECT count(*) FROM visit_coordination_status_history WHERE coordination_id = ?"
                    + " AND from_status IS NULL AND to_status = 'VISIT_COMPLETED' AND source ="
                    + " 'STAFF' AND actor_membership_id = ?",
                id,
                o.membershipId()))
        .isEqualTo(1);
  }

  @Test
  void 고객_없이_기록하고_나중에_여러_명을_연결할_수_있다() throws Exception {
    Office o = office();
    long property = newProperty(o.cookie());
    JsonNode saved = recorded(body(visit(property, ago(4), null), ""), o.cookie());
    long id = saved.get("coordinationId").longValue();
    assertThat(saved.get("customerId").isNull()).isTrue();

    mockMvc
        .perform(authedGet(BASE + "/" + id, o.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.customerId").value(nullValue()))
        .andExpect(jsonPath("$.customerName").value(""));
    mockMvc
        .perform(authedGet("/api/properties/" + property, o.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visits.length()").value(0))
        .andExpect(jsonPath("$.unlinkedVisits.length()").value(1))
        .andExpect(jsonPath("$.unlinkedVisits[0].coordinationId").value(id))
        .andExpect(jsonPath("$.unlinkedVisits[0].directlyRecorded").value(true));
    YearMonth month = YearMonth.from(ago(4).atZone(KST));
    JsonNode settled =
        read("/api/settlements/" + month + "/details?metric=visitCompletedCount", o.cookie());
    assertThat(settled.get("items")).hasSize(1);
    assertThat(
            read(
                    "/api/settlements/" + month + "/details?metric=coordinationVisitCompletedCount",
                    o.cookie())
                .get("items"))
        .hasSize(1);

    long first = insertCustomer(o.officeId(), o.membershipId(), "나중고객");
    long second = insertCustomer(o.officeId(), o.membershipId(), "함께고객");
    long version = coordinationVersion(id);
    assertError(
        attach(id, String.valueOf(first), version + 1, o.cookie()), ErrorCode.VERSION_CONFLICT);
    attach(id, first + "," + second, version, o.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.directRecord.customers[0].customerId").value(first))
        .andExpect(jsonPath("$.directRecord.customers[0].representative").value(true))
        .andExpect(jsonPath("$.directRecord.customers[1].customerId").value(second))
        .andExpect(jsonPath("$.directRecord.customers[1].representative").value(false));
    attach(id, String.valueOf(second), coordinationVersion(id), o.cookie())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.directRecord.customers.length()").value(2));
    mockMvc
        .perform(authedGet("/api/properties/" + property, o.cookie()))
        .andExpect(jsonPath("$.visits[0].customerId").value(first))
        .andExpect(jsonPath("$.unlinkedVisits.length()").value(0));
    mockMvc
        .perform(authedGet("/api/customers/" + second, o.cookie()))
        .andExpect(jsonPath("$.visits[0].coordinationId").value(id));
  }

  @Test
  void 미래_약속과_오래된_방문과_잘못된_입력은_기록하지_않는다() throws Exception {
    Office o = office();
    long property = newProperty(o.cookie());
    Instant soon = Instant.now().plus(Duration.ofMinutes(10)).truncatedTo(ChronoUnit.SECONDS);
    assertFieldError(
        record(body(visit(property, soon, null), ""), o.cookie()),
        "visits[0].visitedAt",
        "OUT_OF_RANGE");
    assertFieldError(
        record(body(visit(property, ago(25 * 60), null), ""), o.cookie()),
        "visits[0].visitedAt",
        "OUT_OF_RANGE");
    assertFieldError(
        record(body(visit(property, ago(10), ago(10)), ""), o.cookie()),
        "visits[0].endedAt",
        "OUT_OF_RANGE");
    assertFieldError(
        record(
            body(visit(property, ago(10), ago(10).plus(Duration.ofMinutes(241))), ""), o.cookie()),
        "visits[0].endedAt",
        "OUT_OF_RANGE");
    assertFieldError(
        record(
            body(visit(property, ago(10), null) + "," + visit(property, ago(5), null), ""),
            o.cookie()),
        "visits[1].propertyId",
        "INVALID_VALUE");
    assertFieldError(record(body("", ""), o.cookie()), "visits", "REQUIRED");
    assertFieldError(
        record(body(visit(property, ago(5), null), ""), null, o.cookie()),
        "Idempotency-Key",
        "REQUIRED");
    assertThat(count("SELECT count(*) FROM visit_coordination")).isZero();

    recorded(body(visit(property, ago(5), Instant.now().plusSeconds(1200)), ""), o.cookie());
  }

  @Test
  void 확정된_방문과_겹치면_알려_주고_확인해야_저장한다() throws Exception {
    Office o = office();
    long customer = insertCustomer(o.officeId(), o.membershipId(), "겹친고객");
    long property = newProperty(o.cookie());
    long item = busy(o, customer, property, ago(20), Instant.now().plusSeconds(600));
    String visits = visit(property, ago(10), ago(1));

    assertError(record(body(visits, "", customer), o.cookie()), ErrorCode.SCHEDULE_CONFLICT)
        .andExpect(jsonPath("$.details.overlaps.length()").value(1))
        .andExpect(jsonPath("$.details.overlaps[0].scheduleItemId").value(item))
        .andExpect(
            jsonPath("$.details.overlaps[0].kinds")
                .value(containsInAnyOrder("MANAGER", "CUSTOMER", "PROPERTY")));
    assertThat(count("SELECT count(*) FROM visit_coordination")).isEqualTo(1);

    record(body(visits, ",\"acknowledgeOverlaps\":true", customer), o.cookie())
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.overlaps.length()").value(1));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT result FROM visit_schedule_item WHERE id = ?", String.class, item))
        .isEqualTo("SCHEDULED");
  }

  @Test
  void 다른_사무소가_확정한_방문은_식별값_없이_시간만_알린다() throws Exception {
    Office o = office();
    Office outsider = office();
    long property = newProperty(o.cookie());
    long customer = insertCustomer(outsider.officeId(), outsider.membershipId(), "외부고객");
    long candidate =
        insertCoordinationWithCandidate(
            new TestStaffRef(outsider.officeId(), outsider.membershipId()),
            customer,
            property,
            o.officeId(),
            "CONFIRMED");
    busyItem(outsider.officeId(), candidate, ago(20), Instant.now().plusSeconds(600));

    assertError(
            record(body(visit(property, ago(10), ago(1)), ""), o.cookie()),
            ErrorCode.SCHEDULE_CONFLICT)
        .andExpect(jsonPath("$.details.overlaps[0].kinds").value(contains("PROPERTY")))
        .andExpect(jsonPath("$.details.overlaps[0].coordinationId").value(nullValue()))
        .andExpect(jsonPath("$.details.overlaps[0].scheduleItemId").value(nullValue()));
  }

  @Test
  void 같은_멱등_키의_재전송은_방문을_늘리지_않는다() throws Exception {
    Office o = office();
    long property = newProperty(o.cookie());
    String body = body(visit(property, ago(5), ago(1)), "");
    JsonNode first =
        AuthFlowSupport.json(
            record(body, "direct-1", o.cookie()).andExpect(status().isCreated()).andReturn());
    JsonNode second =
        AuthFlowSupport.json(
            record(body, "direct-1", o.cookie()).andExpect(status().isCreated()).andReturn());
    assertThat(second).isEqualTo(first);
    assertThat(count("SELECT count(*) FROM visit_coordination")).isEqualTo(1);
    assertFieldError(
        record(body(visit(property, ago(6), ago(1)), ""), "direct-1", o.cookie()),
        "Idempotency-Key",
        "NOT_ALLOWED");
  }

  @Test
  void 다른_사무소의_매물과_고객과_조율에는_기록할_수_없다() throws Exception {
    Office o = office();
    Office outsider = office();
    long property = newProperty(o.cookie());
    long foreignProperty = newProperty(outsider.cookie());
    long foreignCustomer = insertCustomer(outsider.officeId(), outsider.membershipId(), "외부고객");
    assertError(
        record(body(visit(foreignProperty, ago(5), null), ""), o.cookie()),
        ErrorCode.CANDIDATE_NOT_ALLOWED);
    assertError(
        record(body(visit(property, ago(5), null), "", foreignCustomer), o.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(count("SELECT count(*) FROM visit_coordination")).isZero();

    long id =
        recorded(body(visit(property, ago(5), null), ""), o.cookie())
            .get("coordinationId")
            .longValue();
    assertError(
        attach(id, String.valueOf(foreignCustomer), coordinationVersion(id), outsider.cookie()),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(authedGet(BASE + "/" + id, outsider.cookie())),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 중개보조원은_담당_고객과_매물만_본인_이름으로_기록한다() throws Exception {
    Office o = office();
    TestData.Staff deputy = staffIn(o.owner().office(), OfficeMembershipRole.DEPUTY);
    addAgentToRoster(o.officeId());
    Cookie cookie = cookieOf(deputy);
    long customer = insertCustomer(o.officeId(), o.membershipId(), "담당고객");
    long property = newProperty(o.cookie());
    String body = body(visit(property, ago(5), null), "", customer);
    assertError(record(body, cookie), ErrorCode.FORBIDDEN);

    createCoordination(
        o.cookie(), customer, deputy.membership().getId(), today(), today().plusDays(3), property);
    assertError(
        record(
            body(
                visit(property, ago(5), null),
                ",\"managerMembershipId\":" + o.membershipId(),
                customer),
            cookie),
        ErrorCode.FORBIDDEN);
    record(body, cookie).andExpect(status().isCreated());
    long ownerRecord =
        recorded(body(visit(property, ago(5), null), ""), o.cookie())
            .get("coordinationId")
            .longValue();
    assertError(
        attach(ownerRecord, String.valueOf(customer), coordinationVersion(ownerRecord), cookie),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 고객_없는_기록의_결과도_기존_정정으로_고친다() throws Exception {
    Office o = office();
    long property = newProperty(o.cookie());
    JsonNode saved = recorded(body(visit(property, ago(5), null), ""), o.cookie());
    long id = saved.get("coordinationId").longValue();
    long item = saved.get("visits").get(0).get("scheduleItemId").longValue();
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/visit-schedule-items/" + item + "/result",
                "{\"result\":\"NO_SHOW\",\"correctionReason\":\"잘못 기록\"}",
                o.cookie(),
                coordinationVersion(id)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.coordinationStatus").value("VISIT_INCOMPLETE"));
    assertThat(coordinationStatus(id)).isEqualTo("VISIT_INCOMPLETE");
  }

  @Test
  void 직접_기록이_아닌_조율은_고객_없이_완료되거나_직접_기록으로_바뀔_수_없다() throws Exception {
    Office o = office();
    long customer = insertCustomer(o.officeId(), o.membershipId(), "일반고객");
    long property = newProperty(o.cookie());
    long normal =
        createCoordination(o.cookie(), customer, null, today(), today().plusDays(3), property)
            .get("coordinationId")
            .longValue();
    assertError(
        attach(normal, String.valueOf(customer), coordinationVersion(normal), o.cookie()),
        ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(authedGet(BASE + "/" + normal, o.cookie()))
        .andExpect(jsonPath("$.directRecord").value(nullValue()));
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "INSERT INTO visit_coordination (office_id, manager_membership_id, status,"
                        + " period_start_date, period_end_date) VALUES (?, ?, 'VISIT_COMPLETED',"
                        + " current_date, current_date)",
                    o.officeId(),
                    o.membershipId()))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE visit_coordination SET record_origin = 'STAFF_DIRECT' WHERE id = ?",
                    normal))
        .isInstanceOf(DataIntegrityViolationException.class);

    long direct =
        recorded(body(visit(property, ago(5), null), "", customer), o.cookie())
            .get("coordinationId")
            .longValue();
    long another = insertCustomer(o.officeId(), o.membershipId(), "다른고객");
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE visit_coordination SET customer_id = ? WHERE id = ?", another, direct))
        .isInstanceOf(DataIntegrityViolationException.class);
  }
}
