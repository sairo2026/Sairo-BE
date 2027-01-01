package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.home.repository.CalendarRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CalendarIntegrationTest extends CustomerIntegrationTestBase {

  private static final String RANGE = "from=2027-01-01&to=2027-01-31";

  @Autowired private PlatformTransactionManager transactions;
  @Autowired private CalendarRepository calendar;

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

  @ParameterizedTest
  @ValueSource(
      strings = {"CONTRACT_BALANCE", "CONTRACT_MATURITY", "CONTRACT_INTERIM", "CONTRACT_MOVE_IN"})
  void 계약에서_생긴_업무는_끝난_것까지_봐도_달력의_업무에_나오지_않는다(String source) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long own = task(deputy, "보조원 업무", "2027-01-11", null, "DONE");
    for (String state : List.of("TODO", "DONE")) {
      long contractTask = task(deputy, "계약 업무", "2027-01-12", null, state);
      jdbcTemplate.update(
          "UPDATE task SET source_type = ?, source_id = ? WHERE id = ?",
          source,
          contractTask,
          contractTask);
    }

    for (TestData.Staff viewer : List.of(deputy, owner)) {
      String query = "?" + RANGE + "&includeDone=true";
      JsonNode items = get("/api/calendar/items" + query, cookieOf(viewer)).get("items");
      assertThat(items).hasSize(1);
      assertThat(items.get(0).get("id").longValue()).isEqualTo(own);
      JsonNode days = get("/api/calendar/days" + query, cookieOf(viewer)).get("days");
      assertThat(days).hasSize(1);
      assertThat(days.get(0).get("date").asString()).isEqualTo("2027-01-11");
    }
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

  private void feeTransaction(long fee, String type, long amount, Long supersedes, long member) {
    jdbcTemplate.update(
        "INSERT INTO contract_fee_transaction (fee_id, transaction_type, amount, actual_date,"
            + " supersedes_transaction_id, correction_reason, recorded_by_membership_id) VALUES"
            + " (?, ?, ?, '2026-01-05', ?, ?, ?)",
        fee,
        type,
        amount,
        supersedes,
        supersedes == null ? null : "정정",
        member);
  }

  private void feeRevision(long fee, String type, String effective, long total, long member) {
    jdbcTemplate.update(
        "INSERT INTO contract_fee_revision (fee_id, revision_type, effective_date,"
            + " agreed_fee_amount, supply_amount, tax_amount, total_amount, reason,"
            + " recorded_by_membership_id) VALUES (?, ?, CAST(? AS date), ?, ?, 0, ?, '조정', ?)",
        fee,
        type,
        effective,
        total,
        total,
        total,
        member);
  }

  private boolean feeDone(Cookie cookie) throws Exception {
    JsonNode items =
        get("/api/calendar/items?types=SETTLEMENT&includeDone=true&" + RANGE, cookie).get("items");
    assertThat(kinds(items)).containsExactly("FEE_DUE");
    boolean done = items.get(0).get("done").booleanValue();
    assertThat(get("/api/calendar/items?types=SETTLEMENT&" + RANGE, cookie).get("items"))
        .hasSize(done ? 0 : 1);
    assertThat(get("/api/calendar/days?types=SETTLEMENT&" + RANGE, cookie).get("days"))
        .hasSize(done ? 0 : 1);
    return done;
  }

  @Test
  void 보수_일정은_잔금_상태가_아니라_지금_청구액과_순수납으로_완료를_정한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long contract =
        contract(owner, createProperty(cookie, "보수 매물", categoryIdOf("APARTMENT")), "SIGNED");
    jdbcTemplate.update(
        "UPDATE contract SET settlement_status = 'COMPLETE' WHERE id = ?", contract);
    long party =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract_party (contract_id, side, sequence_no, name) VALUES (?,"
                + " 'SELLER_LANDLORD', 1, '당사자') RETURNING id",
            Long.class,
            contract);
    long fee =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract_fee (contract_id, payer_type, payer_party_id,"
                + " agreed_fee_amount, vat_included, supply_amount, tax_amount, total_amount,"
                + " billed_at, due_at) VALUES (?, 'SELLER_LANDLORD', ?, 100, false, 100, 0, 100,"
                + " '2026-01-01', '2027-01-15') RETURNING id",
            Long.class,
            contract,
            party);
    feeRevision(fee, "INITIAL", "2026-01-01", 100, member);

    assertThat(feeDone(cookie)).isFalse();
    feeTransaction(fee, "RECEIPT", 100, null, member);
    assertThat(feeDone(cookie)).isTrue();
    feeTransaction(fee, "REFUND", 30, null, member);
    assertThat(feeDone(cookie)).isFalse();
    feeTransaction(fee, "ADJUSTMENT", 30, null, member);
    assertThat(feeDone(cookie)).isFalse();
    feeRevision(fee, "ADJUSTED", "2026-01-10", 70, member);
    assertThat(feeDone(cookie)).isTrue();
    long receipt =
        jdbcTemplate.queryForObject(
            "SELECT id FROM contract_fee_transaction WHERE transaction_type = 'RECEIPT'",
            Long.class);
    feeTransaction(fee, "RECEIPT", 90, receipt, member);
    assertThat(feeDone(cookie)).isFalse();
    feeRevision(fee, "ADJUSTED", LocalDate.now().plusYears(1).toString(), 10, member);
    assertThat(feeDone(cookie)).isFalse();
  }

  @Test
  void 달력의_납부_일정은_잔금까지_날짜_색인으로_찾는다() {
    List<String> plan =
        new TransactionTemplate(transactions)
            .execute(
                status -> {
                  jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
                  return jdbcTemplate.queryForList(
                      "EXPLAIN SELECT contract_id FROM contract_payment_schedule WHERE"
                          + " scheduled_date BETWEEN '2027-01-01' AND '2027-01-31'",
                      String.class);
                });

    assertThat(String.join("\n", plan)).contains("ix_contract_payment_schedule_date");
  }

  @Test
  void 계약의_잔금일이_없거나_다르면_잔금_납부_일정을_따로_보이고_같으면_한_번만_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "잔금 매물", categoryIdOf("APARTMENT"));
    long undecided = contract(owner, property, "SIGNED");
    jdbcTemplate.update(
        "UPDATE contract SET balance_due_date = NULL, balance_due_date_pending_reason = '협의 중'"
            + " WHERE id = ?",
        undecided);
    long different = contract(owner, property, "SIGNED");
    long same = contract(owner, property, "SIGNED");
    for (Object[] row :
        new Object[][] {
          {undecided, "2027-01-11"}, {different, "2027-01-12"}, {same, "2027-01-20"}
        }) {
      jdbcTemplate.update(
          "INSERT INTO contract_payment_schedule (contract_id, installment_type, scheduled_date,"
              + " scheduled_amount) VALUES (?, 'BALANCE', CAST(? AS date), 900)",
          row);
    }

    JsonNode items = get("/api/calendar/items?" + RANGE, cookie).get("items");

    List<String> balances = new ArrayList<>();
    items.forEach(
        item -> {
          if (List.of("PAYMENT_DUE", "BALANCE_DUE").contains(item.get("kind").asString())) {
            balances.add(
                item.get("kind").asString()
                    + " "
                    + item.get("date").asString()
                    + " "
                    + item.get("parentId").longValue());
          }
        });
    assertThat(balances)
        .containsExactlyInAnyOrder(
            "PAYMENT_DUE 2027-01-11 " + undecided,
            "PAYMENT_DUE 2027-01-12 " + different,
            "BALANCE_DUE 2027-01-20 " + different,
            "BALANCE_DUE 2027-01-20 " + same);
  }

  @Test
  void 납부_일정의_상태는_계약의_납부_목록과_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "달력 매물", categoryIdOf("APARTMENT"));
    long contract = contract(owner, property, "SIGNED");
    long[] paid = {0, 40, 100, 130};
    for (int i = 0; i < paid.length; i++) {
      long schedule =
          jdbcTemplate.queryForObject(
              "INSERT INTO contract_payment_schedule (contract_id, installment_type, sequence_no,"
                  + " scheduled_date, scheduled_amount) VALUES (?, 'INTERIM', ?, ?, 100) RETURNING"
                  + " id",
              Long.class,
              contract,
              i + 1,
              LocalDate.parse("2027-01-05").plusDays(i));
      if (paid[i] > 0) {
        jdbcTemplate.update(
            "INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date,"
                + " confirmed_by_membership_id) VALUES (?, ?, '2027-01-05', ?)",
            schedule,
            paid[i],
            owner.membership().getId());
      }
    }
    List<String> expected = new ArrayList<>();
    get("/api/contracts/" + contract + "/payment-schedules", cookie)
        .get("items")
        .forEach(
            item ->
                expected.add(
                    item.get("scheduleId").asString()
                        + " "
                        + item.get("paymentStatus").asString()));
    List<String> shown = new ArrayList<>();
    get("/api/calendar/items?includeDone=true&" + RANGE, cookie)
        .get("items")
        .forEach(
            item -> {
              if ("PAYMENT_DUE".equals(item.get("kind").asString())) {
                shown.add(item.get("id").asString() + " " + item.get("status").asString());
                assertThat(item.get("done").booleanValue())
                    .isEqualTo("PAID".equals(item.get("status").asString()));
              }
            });
    assertThat(expected)
        .extracting(value -> value.substring(value.indexOf(' ') + 1))
        .containsExactlyInAnyOrder("UNPAID", "PARTIAL", "PAID", "PAID");
    assertThat(shown).containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void 끝난_항목을_빼면_방문과_납부와_잔금도_목록과_건수에서_빠진다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "달력 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "달력 고객");
    long finished = visit(owner, customer, property, "2027-01-11T01:00:00Z");
    jdbcTemplate.update("UPDATE visit_schedule_item SET result = 'NO_SHOW' WHERE id = ?", finished);
    visit(owner, customer, property, "2027-01-12T01:00:00Z");
    long contract = contract(owner, property, "SIGNED");
    jdbcTemplate.update(
        "INSERT INTO contract_payment_schedule (contract_id, installment_type, scheduled_date,"
            + " scheduled_amount) VALUES (?, 'DEPOSIT', '2027-01-05', 100), (?, 'INTERIM',"
            + " '2027-01-06', 100), (?, 'BALANCE', '2027-01-20', 800)",
        contract,
        contract,
        contract);
    jdbcTemplate.update(
        "INSERT INTO contract_payment_transaction (schedule_id, actual_amount, actual_date,"
            + " confirmed_by_membership_id) SELECT id, scheduled_amount, '2027-01-05', ? FROM"
            + " contract_payment_schedule WHERE contract_id = ? AND installment_type <> 'INTERIM'",
        owner.membership().getId(),
        contract);

    assertThat(kinds(get("/api/calendar/items?" + RANGE, cookie).get("items")))
        .containsExactly("CONTRACT_SIGNED", "PAYMENT_DUE", "VISIT", "LEASE_START");
    List<String> dates = new ArrayList<>();
    get("/api/calendar/days?" + RANGE, cookie)
        .get("days")
        .forEach(day -> dates.add(day.get("date").asString()));
    assertThat(dates).containsExactly("2027-01-03", "2027-01-06", "2027-01-12", "2027-01-20");
    assertThat(get("/api/calendar/items?includeDone=true&" + RANGE, cookie).get("items"))
        .hasSize(7);
  }

  @Test
  void 월말_자정의_방문은_서울_날짜로_한_달에만_나온다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "월말 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "월말 고객");
    long last = visit(owner, customer, property, "2027-01-31T14:59:00Z");
    long next = visit(owner, customer, property, "2027-01-31T15:00:00Z");
    JsonNode january = get("/api/calendar/items?" + RANGE, cookie).get("items");
    JsonNode february =
        get("/api/calendar/items?from=2027-02-01&to=2027-02-28", cookie).get("items");
    assertThat(january).hasSize(1);
    assertThat(january.get(0).get("id").longValue()).isEqualTo(last);
    assertThat(january.get(0).get("time").asString()).isEqualTo("23:59");
    assertThat(february).hasSize(1);
    assertThat(february.get(0).get("id").longValue()).isEqualTo(next);
    assertThat(february.get(0).get("time").asString()).isEqualTo("00:00");
  }

  @Test
  void 방문은_초까지_시작_순서로_이어지고_같은_시각이면_업무_다음에_번호순으로_나온다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "순서 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "순서 고객");
    long late = visit(owner, customer, property, "2027-01-11T01:00:30.000002Z");
    long early = visit(owner, customer, property, "2027-01-11T01:00:30.000001Z");
    long first = visit(owner, customer, property, "2027-01-11T01:00:00Z");
    long second = visit(owner, customer, property, "2027-01-11T01:00:00Z");
    long midnight = visit(owner, customer, property, "2027-01-10T15:00:00Z");
    long allDay = task(owner, "종일 업무", "2027-01-11", null, "TODO");
    long timed = task(owner, "시각 업무", "2027-01-11", "10:00", "TODO");

    var filter =
        new CalendarRepository.Filter(
            owner.office().getId(),
            null,
            LocalDate.parse("2027-01-01"),
            LocalDate.parse("2027-01-31"),
            EnumSet.allOf(CalendarRepository.Kind.class),
            false,
            LocalDate.parse("2027-01-01"),
            null);
    List<Long> seen = new ArrayList<>();
    CalendarRepository.Cursor after = null;
    for (var rows = calendar.items(filter, after, 1);
        !rows.isEmpty();
        rows = calendar.items(filter, after, 1)) {
      var row = rows.getFirst();
      seen.add(row.id());
      after =
          new CalendarRepository.Cursor(
              row.date(), row.timeMicros(), row.kind().ordinal(), row.id());
    }

    assertThat(seen).containsExactly(allDay, midnight, timed, first, second, early, late);
    JsonNode items = get("/api/calendar/items?" + RANGE, cookie).get("items");
    assertThat(items.get(5).get("time").asString()).isEqualTo("10:00");
  }

  @Test
  void 한_달_방문이_많아도_한_쪽만큼만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long property = createProperty(cookie, "많은 방문 매물", categoryIdOf("APARTMENT"));
    visit(owner, insertCustomer(office, member, "많은 방문 고객"), property, "2027-01-01T00:00:00Z");
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result) SELECT"
            + " si.coordination_id, si.office_id, si.candidate_property_id, si.scheduled_start_at +"
            + " n * interval '5 minutes', si.scheduled_end_at + n * interval '5 minutes', 1,"
            + " 'NO_SHOW' FROM visit_schedule_item si, generate_series(1, 5000) n WHERE"
            + " si.office_id = ?",
        office);
    var filter =
        new CalendarRepository.Filter(
            office,
            null,
            LocalDate.parse("2027-01-01"),
            LocalDate.parse("2027-01-31"),
            Set.of(CalendarRepository.Kind.VISIT),
            true,
            LocalDate.parse("2027-01-01"),
            null);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE visit_schedule_item");
              jdbcTemplate.execute("ANALYZE visit_coordination");
              jdbcTemplate.execute("ANALYZE visit_candidate_property");
              for (var after :
                  Arrays.asList(
                      null,
                      new CalendarRepository.Cursor(
                          LocalDate.parse("2027-01-10"), 36_000_000_000L, 1, 1L))) {
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () -> assertThat(calendar.items(filter, after, 26)).hasSize(26));
                assertThat(reads.scans().get("visit_schedule_item")).as("%s", reads).isZero();
                assertThat(reads.rows().get("visit_schedule_item"))
                    .as("%s", reads)
                    .isLessThanOrEqualTo(100);
              }
            });
  }

  @Test
  void 끝난_방문이_앞에_많아도_예정_방문만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long property = createProperty(cookie, "끝난 방문 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(office, member, "끝난 방문 고객");
    long finished = visit(owner, customer, property, "2027-01-01T00:00:00Z");
    jdbcTemplate.update("UPDATE visit_schedule_item SET result = 'NO_SHOW' WHERE id = ?", finished);
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result) SELECT"
            + " si.coordination_id, si.office_id, si.candidate_property_id, si.scheduled_start_at +"
            + " n * interval '5 minutes', si.scheduled_end_at + n * interval '5 minutes', 1,"
            + " 'NO_SHOW' FROM visit_schedule_item si, generate_series(1, 5000) n WHERE si.id = ?",
        finished);
    for (int i = 10; i < 40; i++) {
      visit(owner, customer, property, "2027-01-25T01:" + i + ":00Z");
    }
    List<Long> scheduled =
        jdbcTemplate.queryForList(
            "SELECT id FROM visit_schedule_item WHERE result = 'SCHEDULED' ORDER BY"
                + " scheduled_start_at, id",
            Long.class);
    assertThat(scheduled).hasSize(30);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE visit_schedule_item");
              jdbcTemplate.execute("ANALYZE visit_coordination");
              jdbcTemplate.execute("ANALYZE visit_candidate_property");
              for (Long assignee : Arrays.asList(null, member)) {
                var filter =
                    new CalendarRepository.Filter(
                        office,
                        assignee,
                        LocalDate.parse("2027-01-01"),
                        LocalDate.parse("2027-01-31"),
                        Set.of(CalendarRepository.Kind.VISIT),
                        false,
                        LocalDate.parse("2027-01-01"),
                        null);
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () -> assertThat(visitIds(filter)).isEqualTo(scheduled.subList(0, 26)));
                assertThat(reads.scans().get("visit_schedule_item")).as("%s", reads).isZero();
                assertThat(reads.rows().get("visit_schedule_item"))
                    .as("%s", reads)
                    .isLessThanOrEqualTo(50);
              }
              jdbcTemplate.execute("DROP INDEX ix_visit_schedule_item_office_start_scheduled");
              var filter =
                  new CalendarRepository.Filter(
                      office,
                      null,
                      LocalDate.parse("2027-01-01"),
                      LocalDate.parse("2027-01-31"),
                      Set.of(CalendarRepository.Kind.VISIT),
                      false,
                      LocalDate.parse("2027-01-01"),
                      null);
              assertThat(visitIds(filter)).isEqualTo(scheduled.subList(0, 26));
            });
  }

  @Test
  void 취소한_방문이_앞에_많아도_남은_방문만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long property = createProperty(cookie, "취소 방문 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(office, member, "취소 방문 고객");
    long cancelled = visit(owner, customer, property, "2027-01-01T00:00:00Z");
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET result = 'CANCELLED' WHERE id = ?", cancelled);
    crowd(cancelled, 5000, "CANCELLED");
    var other = newStaff(OfficeMembershipRole.OWNER);
    crowd(
        visit(
            other,
            insertCustomer(other.office().getId(), other.membership().getId(), "다른 고객"),
            createProperty(cookieOf(other), "다른 매물", categoryIdOf("APARTMENT")),
            "2027-01-01T00:00:00Z"),
        40_000,
        "NO_SHOW");
    List<Long> left = new ArrayList<>();
    for (int i = 10; i < 40; i++) {
      left.add(visit(owner, customer, property, "2027-01-25T01:" + i + ":00Z"));
    }
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET result = 'NO_SHOW' WHERE id = ?", left.get(3));
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute(
                  "CREATE INDEX IF NOT EXISTS ix_visit_schedule_item_office_start_active ON"
                      + " visit_schedule_item (office_id, scheduled_start_at) WHERE result <>"
                      + " 'CANCELLED'");
              analyzeVisits();
              var filter = january(office, null, true);
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () -> assertThat(visitIds(filter)).isEqualTo(left.subList(0, 26)));
              assertThat(reads.scans().get("visit_schedule_item")).as("%s", reads).isZero();
              assertThat(reads.rows().get("visit_schedule_item"))
                  .as("%s", reads)
                  .isLessThanOrEqualTo(50);
              assertThat(visitIds(january(office, member, true))).isEqualTo(left.subList(0, 26));
              jdbcTemplate.execute("DROP INDEX ix_visit_schedule_item_office_start_active");
              assertThat(visitIds(january(office, null, true))).isEqualTo(left.subList(0, 26));
            });
  }

  @Test
  void 완료_포함_방문은_시각이_같고_취소가_섞여도_시각과_번호_순서로_쪽을_넘긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long property = createProperty(cookie, "순서 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(office, member, "순서 고객");
    for (int i = 0; i < 90; i++) {
      long item = visit(owner, customer, property, "2027-01-0" + (9 - i / 30) + "T01:00:00Z");
      String result = List.of("SCHEDULED", "COMPLETED", "NO_SHOW", "CANCELLED").get(i % 4);
      jdbcTemplate.update(
          "UPDATE visit_schedule_item SET result = ?, actual_visited_at = CASE WHEN ? ="
              + " 'COMPLETED' THEN scheduled_start_at END WHERE id = ?",
          result,
          result,
          item);
    }
    List<Long> expected =
        jdbcTemplate.queryForList(
            "SELECT id FROM visit_schedule_item WHERE office_id = ? AND result <> 'CANCELLED'"
                + " ORDER BY scheduled_start_at, id",
            Long.class,
            office);
    assertThat(expected).hasSize(68);
    String url = "/api/calendar/items?" + RANGE + "&includeDone=true&size=25";
    for (String scope : List.of(url, url + "&memberId=" + member)) {
      assertThat(pages(scope, cookie)).isEqualTo(expected);
    }
    jdbcTemplate.execute(
        "CREATE INDEX temporary_visit_active ON visit_schedule_item (office_id, scheduled_start_at)"
            + " WHERE result <> 'CANCELLED'");
    try {
      assertThat(pages(url, cookie)).isEqualTo(expected);
    } finally {
      jdbcTemplate.execute("DROP INDEX temporary_visit_active");
    }
  }

  private List<Long> pages(String url, Cookie cookie) throws Exception {
    List<Long> seen = new ArrayList<>();
    String cursor = "";
    for (int page = 0; page < 10; page++) {
      JsonNode body = get(url + cursor, cookie);
      body.get("items").forEach(item -> seen.add(item.get("id").longValue()));
      if (!body.get("hasNext").booleanValue()) {
        return seen;
      }
      cursor = "&cursor=" + body.get("nextCursor").asString();
    }
    throw new IllegalStateException("쪽이 끝나지 않는다");
  }

  @Test
  void 다른_직원의_방문이_앞에_많아도_담당한_방문만_빠짐없이_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var idle = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long property = createProperty(cookie, "섞인 방문 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(office, owner.membership().getId(), "섞인 방문 고객");
    crowd(visit(owner, customer, property, "2027-01-01T00:00:00Z"), 5000, "NO_SHOW");
    List<Long> own = new ArrayList<>();
    for (int i = 10; i < 40; i++) {
      own.add(visit(deputy, customer, property, "2027-01-25T01:" + i + ":00Z"));
      visit(owner, customer, property, "2027-01-25T01:" + i + ":00Z");
    }
    long viewer = deputy.membership().getId();
    for (boolean includeDone : List.of(true, false)) {
      assertThat(visitIds(january(office, viewer, includeDone))).isEqualTo(own.subList(0, 26));
      assertThat(visitIds(january(office, idle.membership().getId(), includeDone))).isEmpty();
      assertThat(calendar.counts(january(office, viewer, includeDone)))
          .containsExactly(
              new CalendarRepository.CountRow(
                  CalendarRepository.Kind.VISIT, LocalDate.parse("2027-01-25"), 30));
      assertThat(calendar.counts(january(office, idle.membership().getId(), includeDone)))
          .isEmpty();
    }
    JsonNode first =
        get("/api/calendar/items?" + RANGE + "&includeDone=true&size=25", cookieOf(deputy));
    JsonNode second =
        get(
            "/api/calendar/items?"
                + RANGE
                + "&includeDone=true&size=25&cursor="
                + first.get("nextCursor").asString(),
            cookieOf(deputy));
    List<Long> seen = new ArrayList<>();
    first.get("items").forEach(item -> seen.add(item.get("id").longValue()));
    second.get("items").forEach(item -> seen.add(item.get("id").longValue()));
    assertThat(seen).isEqualTo(own);
    assertThat(second.get("hasNext").booleanValue()).isFalse();
  }

  private void crowd(long item, int count, String result) {
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order, result) SELECT"
            + " si.coordination_id, si.office_id, si.candidate_property_id, si.scheduled_start_at +"
            + " n * interval '5 minutes', si.scheduled_end_at + n * interval '5 minutes', 1, ?"
            + " FROM visit_schedule_item si, generate_series(1, ?) n WHERE si.id = ?",
        result,
        count,
        item);
  }

  private void analyzeVisits() {
    jdbcTemplate.execute("ANALYZE visit_schedule_item");
    jdbcTemplate.execute("ANALYZE visit_coordination");
    jdbcTemplate.execute("ANALYZE visit_candidate_property");
  }

  private static CalendarRepository.Filter january(
      long office, Long assignee, boolean includeDone) {
    return new CalendarRepository.Filter(
        office,
        assignee,
        LocalDate.parse("2027-01-01"),
        LocalDate.parse("2027-01-31"),
        Set.of(CalendarRepository.Kind.VISIT),
        includeDone,
        LocalDate.parse("2027-01-01"),
        null);
  }

  private List<Long> visitIds(CalendarRepository.Filter filter) {
    return calendar.items(filter, null, 26).stream().map(CalendarRepository.ItemRow::id).toList();
  }

  @Test
  void 중개보조원은_본인이_맡은_방문만_본다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "방문 매물", categoryIdOf("APARTMENT"));
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "방문 고객");
    long own = visit(deputy, customer, property, "2027-01-11T01:00:00Z");
    visit(owner, customer, property, "2027-01-12T01:00:00Z");
    JsonNode items = get("/api/calendar/items?" + RANGE, cookieOf(deputy)).get("items");
    assertThat(items).hasSize(1);
    assertThat(items.get(0).get("id").longValue()).isEqualTo(own);
    assertThat(get("/api/calendar/days?" + RANGE, cookieOf(deputy)).get("days")).hasSize(1);
  }

  @Test
  void 달력의_업무에_재연락과_임장을_구분해_담고_다른_일정은_비운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long property = createProperty(cookie, "임장 매물", categoryIdOf("APARTMENT"));
    String task =
        "{\"title\":\"%s\",\"assigneeMembershipId\":"
            + owner.membership().getId()
            + ",\"dueDate\":\"2027-01-05\",\"relatedPropertyId\":"
            + property
            + "%s}";
    for (String[] row :
        new String[][] {
          {"재연락", ",\"taskKind\":\"RECONTACT\""},
          {"임장", ",\"taskKind\":\"SITE_VISIT\""},
          {"일반", ""}
        }) {
      mockMvc
          .perform(jsonPostAs("/api/tasks", task.formatted(row[0], row[1]), cookie))
          .andExpect(status().isCreated());
    }
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "달력 고객");
    visit(owner, customer, property, "2027-01-05T01:00:00Z");

    JsonNode items =
        AuthFlowSupport.json(
                mockMvc
                    .perform(authedGet("/api/calendar/items?" + RANGE, cookie))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("items");

    assertThat(items).hasSize(4);
    for (JsonNode item : items) {
      String expected =
          switch (item.get("title").asString()) {
            case "재연락" -> "RECONTACT";
            case "임장" -> "SITE_VISIT";
            default -> null;
          };
      assertThat(item.get("taskKind").isNull()).isEqualTo(expected == null);
      if (expected != null) {
        assertThat(item.get("taskKind").asString()).isEqualTo(expected);
      }
    }
  }
}
