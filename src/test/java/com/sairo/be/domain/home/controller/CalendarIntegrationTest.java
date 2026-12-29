package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CalendarIntegrationTest extends CustomerIntegrationTestBase {

  private static final String RANGE = "from=2027-01-01&to=2027-01-31";

  private long task(TestData.Staff staff, String title, String date, String time, String status) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time, status,"
            + " completed_at, source_type) VALUES (?, ?, ?, CAST(? AS date), CAST(? AS time), ?,"
            + " CASE WHEN ? = 'DONE' THEN now() END, 'MANUAL') RETURNING id",
        Long.class,
        staff.office().getId(),
        title,
        staff.membership().getId(),
        date,
        time,
        status,
        status);
  }

  private long contract(TestData.Staff staff, long property, String contractStatus) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name, signed_date,"
            + " balance_due_date, lease_start_date, lease_end_date, deposit_amount) VALUES (?, ?,"
            + " 'JEONSE', ?, ?, 'a', 'b', '2027-01-03', '2027-01-20', '2027-01-20', '2029-01-19',"
            + " 1000) RETURNING id",
        Long.class,
        staff.office().getId(),
        property,
        staff.membership().getId(),
        contractStatus);
  }

  private long visit(TestData.Staff staff, long customer, long property, String startAt) {
    long office = staff.office().getId();
    long coordination =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) VALUES (?, ?, ?, 'CONFIRMED', '2027-01-01',"
                + " '2027-01-20') RETURNING id",
            Long.class,
            office,
            customer,
            staff.membership().getId());
    long candidate =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
                + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1) RETURNING id",
            Long.class,
            coordination,
            office,
            property,
            office);
    return jdbcTemplate.queryForObject(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) VALUES (?, ?, ?, CAST(? AS"
            + " timestamptz), CAST(? AS timestamptz) + interval '30 minutes', 1) RETURNING id",
        Long.class,
        coordination,
        office,
        candidate,
        startAt,
        startAt);
  }

  private JsonNode get(String path, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(authedGet(path, cookie)).andExpect(status().isOk()).andReturn());
  }

  private static List<String> kinds(JsonNode items) {
    List<String> kinds = new ArrayList<>();
    items.forEach(item -> kinds.add(item.get("kind").asString()));
    return kinds;
  }

  @Test
  void 업무_방문_계약_정산을_한_시간순으로_보여_주고_원본_상태를_바로_따른다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "달력 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "달력 고객");
    long allDay = task(owner, "종일 업무", "2027-01-20", null, "TODO");
    task(owner, "오후 업무", "2027-01-20", "15:30", "TODO");
    task(owner, "끝난 업무", "2027-01-20", null, "DONE");
    long visit = visit(owner, customer, property, "2027-01-19T23:30:00Z");
    long contract = contract(owner, property, "SIGNED");
    contract(owner, property, "CANCELLED");
    jdbcTemplate.update(
        "INSERT INTO contract_payment_schedule (contract_id, installment_type, scheduled_date,"
            + " scheduled_amount) VALUES (?, 'DEPOSIT', '2027-01-05', 100), (?, 'BALANCE',"
            + " '2027-01-20', 900)",
        contract,
        contract);

    JsonNode items = get("/api/calendar/items?" + RANGE, cookie).get("items");

    assertThat(kinds(items))
        .containsExactly(
            "CONTRACT_SIGNED",
            "PAYMENT_DUE",
            "TASK",
            "BALANCE_DUE",
            "LEASE_START",
            "VISIT",
            "TASK");
    assertThat(items.get(2).get("id").longValue()).isEqualTo(allDay);
    assertThat(items.get(3).get("parentId").longValue()).isEqualTo(contract);
    assertThat(items.get(3).get("title").asString()).isEqualTo("달력 매물");
    assertThat(items.get(5).get("id").longValue()).isEqualTo(visit);
    assertThat(items.get(5).get("date").asString()).isEqualTo("2027-01-20");
    assertThat(items.get(5).get("time").asString()).isEqualTo("08:30");
    assertThat(items.get(6).get("time").asString()).isEqualTo("15:30");

    mockMvc
        .perform(authedGet("/api/calendar/days?" + RANGE, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.days.length()").value(3))
        .andExpect(jsonPath("$.days[2].date").value("2027-01-20"))
        .andExpect(jsonPath("$.days[2].tasks").value(2))
        .andExpect(jsonPath("$.days[2].visits").value(1))
        .andExpect(jsonPath("$.days[2].contracts").value(2))
        .andExpect(jsonPath("$.days[2].settlements").value(0));

    jdbcTemplate.update(
        "INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date,"
            + " confirmed_by_membership_id) SELECT id, scheduled_amount, '2027-01-05', ? FROM"
            + " contract_payment_schedule WHERE contract_id = ?",
        owner.membership().getId(),
        contract);
    jdbcTemplate.update("UPDATE visit_schedule_item SET result = 'NO_SHOW' WHERE id = ?", visit);
    JsonNode after = get("/api/calendar/items?includeDone=true&" + RANGE, cookie).get("items");
    assertThat(after).hasSize(8);
    assertThat(after.get(1).get("done").booleanValue()).isTrue();
    after.forEach(
        item -> {
          if (List.of("VISIT", "BALANCE_DUE").contains(item.get("kind").asString())) {
            assertThat(item.get("done").booleanValue()).isTrue();
          }
        });
  }

  @Test
  void 쪽을_넘겨도_빠지거나_겹치는_항목이_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    for (int i = 0; i < 60; i++) {
      LocalDate date = LocalDate.of(2027, 1, 1).plusDays(i / 7);
      task(owner, "업무 " + i, date.toString(), i % 3 == 0 ? null : "10:0" + i % 5, "TODO");
    }
    List<Long> seen = new ArrayList<>();
    String cursor = "";
    for (int page = 0; page < 3; page++) {
      JsonNode result = get("/api/calendar/items?" + RANGE + "&size=25" + cursor, cookie);
      result.get("items").forEach(item -> seen.add(item.get("id").longValue()));
      assertThat(result.get("hasNext").booleanValue()).isEqualTo(page < 2);
      if (page < 2) {
        cursor = "&cursor=" + result.get("nextCursor").asString();
      }
    }
    assertThat(seen).hasSize(60).doesNotHaveDuplicates();
  }

  @Test
  void 중개보조원은_본인_방문과_업무만_보고_다른_사무소와_직원_조건을_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "권한 매물", categoryIdOf("APARTMENT"));
    contract(owner, property, "SIGNED");
    task(owner, "대표 업무", "2027-01-10", null, "TODO");
    long own = task(deputy, "보조원 업무", "2027-01-11", null, "TODO");
    long ownerId = owner.membership().getId();

    JsonNode mine =
        get("/api/calendar/items?" + RANGE + "&memberId=" + ownerId, cookieOf(deputy)).get("items");
    assertThat(mine).hasSize(1);
    assertThat(mine.get(0).get("id").longValue()).isEqualTo(own);
    assertThat(get("/api/calendar/items?types=CONTRACT&" + RANGE, cookieOf(deputy)).get("items"))
        .isEmpty();
    assertThat(
            kinds(
                get("/api/calendar/items?types=TASK&" + RANGE + "&memberId=" + ownerId, cookie)
                    .get("items")))
        .containsExactly("TASK");
    assertThat(get("/api/calendar/days?" + RANGE, cookieOf(other)).get("days")).isEmpty();
  }

  @Test
  void 범위와_종류와_위치가_잘못되면_항목별로_알린다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    assertFieldError(
        mockMvc.perform(authedGet("/api/calendar/items?from=2027-01-01&to=2027-02-12", cookie)),
        "to",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(authedGet("/api/calendar/days?from=2027-01-02&to=2027-01-01", cookie)),
        "to",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(authedGet("/api/calendar/days?types=OTHER&" + RANGE, cookie)),
        "types",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(authedGet("/api/calendar/items?cursor=1.2&" + RANGE, cookie)),
        "cursor",
        "INVALID_FORMAT");
  }
}
