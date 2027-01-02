package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.contract.service.ContractImportService;
import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.home.repository.HomeOverviewRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class HomeOverviewIntegrationTest extends CustomerIntegrationTestBase {

  private final LocalDate today = TimeRules.displayDate(Instant.now());

  @Autowired private ContractImportService contractImports;
  @Autowired private CustomerImportService customerImports;
  @Autowired private PropertyImportService propertyImports;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private HomeOverviewRepository overviews;

  private void task(TestData.Staff staff, String title, LocalDate due) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?, ?, ?, ?)",
        staff.office().getId(),
        title,
        staff.membership().getId(),
        due);
  }

  private long coordination(TestData.Staff staff, long customer, String status) {
    boolean reschedule = "RESCHEDULE_REQUIRED".equals(status);
    return jdbcTemplate.queryForObject(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date, reschedule_trigger_type, reschedule_raised_at)"
            + " VALUES (?, ?, ?, ?, '2026-12-01', '2026-12-05', ?, CAST(? AS timestamptz))"
            + " RETURNING id",
        Long.class,
        staff.office().getId(),
        customer,
        staff.membership().getId(),
        status,
        reschedule ? "SCHEDULE_CHANGED" : null,
        reschedule ? "2026-12-01T00:00:00Z" : null);
  }

  private JsonNode overview(Cookie cookie, String query) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet("/api/home/overview" + query, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static List<String> values(JsonNode items, String field) {
    List<String> values = new ArrayList<>();
    items.forEach(item -> values.add(item.get(field).asString()));
    return values;
  }

  private void open(Cookie cookie, String type, long id) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/home/recent",
                "{\"targetType\":\"" + type + "\",\"targetId\":" + id + "}",
                cookie))
        .andExpect(status().isNoContent());
  }

  @Test
  void 다시_잡을_방문과_기한이_지난_업무를_먼저_보여_주고_정해진_개수만_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "홈 고객");
    long problem = coordination(owner, customer, "RESCHEDULE_REQUIRED");
    coordination(owner, customer, "TIME_COLLECTING");
    coordination(owner, customer, "FINAL_CONFIRMATION_REQUIRED");
    task(owner, "오늘 업무", today);
    task(owner, "내일 업무", today.plusDays(1));
    for (int i = 0; i < 21; i++) {
      task(owner, "지난 업무 " + i, today.minusDays(30 - i));
    }

    JsonNode body = overview(cookieOf(owner), "");

    assertThat(body.get("date").asString()).isEqualTo(today.toString());
    assertThat(body.get("priority")).hasSize(10);
    assertThat(body.get("priority").get(0).get("id").longValue()).isEqualTo(problem);
    assertThat(body.get("priority").get(0).get("reason").asString()).isEqualTo("VISIT_PROBLEM");
    assertThat(body.get("priority").get(1).get("title").asString()).isEqualTo("지난 업무 0");
    assertThat(body.get("overdue").get("items")).hasSize(20);
    assertThat(body.get("overdue").get("hasMore").booleanValue()).isTrue();
    assertThat(values(body.get("today").get("items"), "title")).containsExactly("오늘 업무");
    assertThat(body.get("today").get("hasMore").booleanValue()).isFalse();
    assertThat(values(body.get("waiting").get("items"), "reason"))
        .containsExactlyInAnyOrder("CUSTOMER_TIME", "VISIT_CONFIRM");
    assertThat(body.get("recent").get("items")).isEmpty();
  }

  @Test
  void 시간_수집_중인_조율은_고객_링크를_만들_차례인지_답을_기다리는지_나눠_보여_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "홈 고객");
    long none = coordination(owner, customer, "TIME_COLLECTING");
    long open = coordination(owner, customer, "TIME_COLLECTING");
    long expired = coordination(owner, customer, "TIME_COLLECTING");
    long closed = coordination(owner, customer, "TIME_COLLECTING");
    long reissued = coordination(owner, customer, "TIME_COLLECTING");
    long confirming = coordination(owner, customer, "FINAL_CONFIRMATION_REQUIRED");
    link(open, 1, false);
    link(expired, -1, false);
    link(closed, 1, true);
    link(reissued, 1, true);
    link(reissued, 1, false);
    link(confirming, 1, false);
    task(owner, "오늘 업무", today);

    JsonNode body = overview(cookieOf(owner), "");

    Map<Long, String> states = new HashMap<>();
    body.get("waiting")
        .get("items")
        .forEach(
            item ->
                states.put(
                    item.get("id").longValue(),
                    item.get("customerLinkState").isNull()
                        ? null
                        : item.get("customerLinkState").asString()));
    Map<Long, String> expected = new HashMap<>();
    expected.put(none, "NOT_ISSUED");
    expected.put(open, "OPEN");
    expected.put(expired, "EXPIRED");
    expected.put(closed, "NOT_ISSUED");
    expected.put(reissued, "OPEN");
    expected.put(confirming, null);
    assertThat(states).isEqualTo(expected);
    assertThat(values(body.get("waiting").get("items"), "reason"))
        .containsOnly("CUSTOMER_TIME", "VISIT_CONFIRM");
    assertThat(body.get("today").get("items").get(0).get("customerLinkState").isNull()).isTrue();
  }

  private void link(long coordination, int daysLeft, boolean revoked) {
    jdbcTemplate.update(
        "INSERT INTO visit_customer_link (coordination_id, token_hash, issued_at, expires_at,"
            + " revoked_at, retention_until) VALUES (?, ?, now() - interval '2 days', now() +"
            + " make_interval(days => ?), CASE WHEN ? THEN now() END, current_date + 30)",
        coordination,
        UUID.randomUUID().toString().replace("-", "").repeat(2),
        daysLeft,
        revoked);
  }

  @Test
  void 내_담당만_보기와_중개보조원_범위와_사무소_격리를_지킨다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    task(owner, "대표 업무", today);
    task(deputy, "보조원 업무", today);

    assertThat(overview(cookieOf(owner), "").get("today").get("items")).hasSize(2);
    assertThat(values(overview(cookieOf(owner), "?mine=true").get("today").get("items"), "title"))
        .containsExactly("대표 업무");
    assertThat(values(overview(cookieOf(deputy), "").get("today").get("items"), "title"))
        .containsExactly("보조원 업무");
    assertThat(overview(cookieOf(other), "").get("today").get("items")).isEmpty();
  }

  @Test
  void 중개보조원의_홈에는_계약에서_생긴_업무가_나오지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    List<String> sources =
        List.of("CONTRACT_BALANCE", "CONTRACT_MATURITY", "CONTRACT_INTERIM", "CONTRACT_MOVE_IN");
    for (LocalDate due : List.of(today.minusDays(1), today)) {
      task(deputy, "보조원 업무", due);
      for (String source : sources) {
        jdbcTemplate.update(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date, source_type,"
                + " source_id) VALUES (?, ?, ?, ?, ?, ?)",
            owner.office().getId(),
            source,
            deputy.membership().getId(),
            due,
            source,
            due.toEpochDay());
      }
    }

    JsonNode mine = overview(cookieOf(deputy), "");
    for (String section : List.of("overdue", "today")) {
      assertThat(values(mine.get(section).get("items"), "title")).containsExactly("보조원 업무");
      assertThat(values(overview(cookieOf(owner), "").get(section).get("items"), "title"))
          .containsAll(sources);
    }
    assertThat(values(mine.get("priority"), "title")).containsOnly("보조원 업무");
  }

  @Test
  void 최근_연_항목은_새_순서로_남고_남의_것과_없는_것은_기록하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long customer = insertCustomer(office, member, "최근 고객");
    long property = createProperty(cookie, "최근 매물", categoryIdOf("APARTMENT"));
    long visit = coordination(owner, customer, "TIME_COLLECTING");
    open(cookie, "CUSTOMER", customer);
    open(cookie, "PROPERTY", property);
    open(cookie, "VISIT", visit);
    open(cookie, "CUSTOMER", customer);

    JsonNode recent = overview(cookie, "").get("recent").get("items");
    assertThat(values(recent, "kind")).containsExactly("CUSTOMER", "COORDINATION", "PROPERTY");
    assertThat(values(recent, "title")).containsExactly("최근 고객", "최근 고객", "최근 매물");
    assertThat(overview(cookieOf(other), "").get("recent").get("items")).isEmpty();

    String body = "{\"targetType\":\"CUSTOMER\",\"targetId\":" + customer + "}";
    assertError(
        mockMvc.perform(jsonPostAs("/api/home/recent", body, cookieOf(other))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs("/api/home/recent", body, cookieOf(deputy))),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/home/recent",
                "{\"targetType\":\"VISIT\",\"targetId\":" + visit + "}",
                cookieOf(deputy))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertFieldError(
        mockMvc.perform(
            jsonPostAs("/api/home/recent", "{\"targetType\":\"FILE\",\"targetId\":1}", cookie)),
        "targetType",
        "INVALID_FORMAT");
  }

  @Test
  void 최근_연_항목은_한_사람당_쉰_개만_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " SELECT ?, ?, 'CUSTOMER', 1000000 + n, now() - n * interval '1 minute' FROM"
            + " generate_series(1, 60) n",
        member,
        office);
    open(cookie, "CUSTOMER", insertCustomer(office, member, "새 고객"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM recent_record WHERE membership_id = ?", Long.class, member))
        .isEqualTo(50);
  }

  @Test
  void 열어_본_시각이_모두_같아도_쉰_개를_넘지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long member = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " SELECT ?, ?, 'CUSTOMER', 1000000 + n, '2026-01-01T00:00:00Z' FROM"
            + " generate_series(1, 60) n",
        member,
        owner.office().getId());
    open(cookieOf(owner), "CUSTOMER", insertCustomer(owner.office().getId(), member, "새 고객"));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM recent_record WHERE membership_id = ?", Long.class, member))
        .isEqualTo(50);
  }

  private void visitAt(TestData.Staff staff, long customer, long property, Instant start) {
    long office = staff.office().getId();
    long coordination = coordination(staff, customer, "CONFIRMED");
    long candidate =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
                + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1) RETURNING id",
            Long.class,
            coordination,
            office,
            property,
            office);
    jdbcTemplate.update(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) VALUES (?, ?, ?, ?, ?, 1)",
        coordination,
        office,
        candidate,
        Timestamp.from(start),
        Timestamp.from(start.plusSeconds(60)));
  }

  @Test
  void 오늘_지난_방문이_많이_남아_있어도_앞으로의_방문이_우선순위에_나온다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
    long past = createProperty(cookie, "지난 매물", categoryIdOf("APARTMENT"));
    long next = createProperty(cookie, "다음 매물", categoryIdOf("APARTMENT"));
    for (int i = 0; i < 22; i++) {
      visitAt(owner, customer, past, TimeRules.startOfDisplayDay(today).plusMillis(i));
    }
    visitAt(owner, customer, next, TimeRules.endOfDisplayDayExclusive(today).minusSeconds(1));

    JsonNode body = overview(cookie, "");

    assertThat(values(body.get("priority"), "title")).containsExactly("다음 매물");
    assertThat(body.get("priorityHasMore").booleanValue()).isFalse();
    assertThat(body.get("today").get("items")).hasSize(20);
    assertThat(values(body.get("today").get("items"), "title")).containsOnly("지난 매물");
    assertThat(body.get("today").get("hasMore").booleanValue()).isTrue();
  }

  @Test
  void 우선순위가_열_건을_넘으면_더_있다고_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    for (int i = 0; i < 10; i++) {
      task(owner, "밀린 업무 " + i, today.minusDays(1));
    }
    JsonNode ten = overview(cookieOf(owner), "");
    assertThat(ten.get("priority")).hasSize(10);
    assertThat(ten.get("priorityHasMore").booleanValue()).isFalse();
    task(owner, "오늘 업무", today);
    JsonNode eleven = overview(cookieOf(owner), "");
    assertThat(eleven.get("priority")).hasSize(10);
    assertThat(eleven.get("priorityHasMore").booleanValue()).isTrue();
  }

  @Test
  void 시각이_있는_업무가_많아도_종일_업무가_먼저_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    for (LocalDate due : List.of(today, today.minusDays(1))) {
      for (int i = 0; i < 21; i++) {
        jdbcTemplate.update(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time)"
                + " VALUES (?, '시각 업무', ?, ?, '09:00')",
            owner.office().getId(),
            owner.membership().getId(),
            due);
      }
      task(owner, "종일 업무", due);
    }

    JsonNode body = overview(cookieOf(owner), "");

    for (String section : List.of("today", "overdue")) {
      JsonNode items = body.get(section).get("items");
      assertThat(items).hasSize(20);
      assertThat(items.get(0).get("title").asString()).as(section).isEqualTo("종일 업무");
      assertThat(body.get(section).get("hasMore").booleanValue()).isTrue();
    }
  }

  @Test
  void 합쳐진_고객은_최근_목록에서_빠지고_남은_고객만_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long kept = insertCustomer(office, member, "남은 고객");
    long merged = insertCustomer(office, member, "합쳐진 고객");
    open(cookie, "CUSTOMER", kept);
    open(cookie, "CUSTOMER", merged);
    mergeRow(kept, merged, member);

    JsonNode recent = overview(cookie, "").get("recent").get("items");

    assertThat(values(recent, "title")).containsExactly("남은 고객");
  }

  @Test
  void 고객을_정하지_않은_방문도_기다리는_일과_최근_목록에_나온다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    for (var staff : List.of(owner, deputy)) {
      Cookie cookie = cookieOf(staff);
      long visit =
          jdbcTemplate.queryForObject(
              "INSERT INTO visit_coordination (office_id, manager_membership_id, status,"
                  + " period_start_date, period_end_date) VALUES (?, ?, 'TIME_COLLECTING',"
                  + " '2026-12-01', '2026-12-05') RETURNING id",
              Long.class,
              staff.office().getId(),
              staff.membership().getId());
      open(cookie, "VISIT", visit);

      JsonNode body = overview(cookie, "?mine=true");

      JsonNode waiting = body.get("waiting").get("items");
      assertThat(numbers(waiting, "id")).containsExactly(visit);
      assertThat(values(waiting, "title")).containsExactly("고객 미지정");
      JsonNode recent = body.get("recent").get("items");
      assertThat(numbers(recent, "id")).containsExactly(visit);
      assertThat(values(recent, "title")).containsExactly("고객 미지정");
    }
  }

  private String mergeBody(long primary, long merged) {
    return "{\"primaryCustomerId\":"
        + primary
        + ",\"mergedCustomerId\":"
        + merged
        + ",\"mergedCustomerVersion\":1,\"conflictResolutionNote\":\"같은 사람\"}";
  }

  private void refuseOpen(Cookie cookie, long customer) throws Exception {
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/home/recent",
                "{\"targetType\":\"CUSTOMER\",\"targetId\":" + customer + "}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 고객을_합치면_합쳐진_고객의_최근_기록은_모두_지우고_다시_남기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long kept = insertCustomer(office, member, "남은 고객");
    long merged = insertCustomer(office, member, "합쳐진 고객");
    for (Cookie staff : List.of(cookieOf(owner), cookieOf(agent))) {
      open(staff, "CUSTOMER", kept);
      open(staff, "CUSTOMER", merged);
    }

    mockMvc
        .perform(
            jsonPostAs("/api/customers/merge", mergeBody(kept, merged), cookieOf(owner))
                .header("If-Match", "1"))
        .andExpect(status().isOk());

    assertThat(recentOf("CUSTOMER", merged)).isZero();
    assertThat(recentOf("CUSTOMER", kept)).isEqualTo(2);
    refuseOpen(cookieOf(agent), merged);
    assertThat(recentOf("CUSTOMER", merged)).isZero();
  }

  @Test
  void 합치는_중에_연_고객은_합치기가_끝난_뒤에_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long kept = insertCustomer(office, member, "남은 고객");
    long merged = insertCustomer(office, member, "합쳐지는 고객");
    Cookie cookie = cookieOf(owner);
    try (var executor = Executors.newSingleThreadExecutor()) {
      Future<?> opened =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    jdbcTemplate.queryForList(
                        "SELECT id FROM customer WHERE id IN (?, ?) ORDER BY id FOR NO KEY UPDATE",
                        kept,
                        merged);
                    jdbcTemplate.update(
                        "UPDATE customer SET updated_at = now() WHERE id = ?", merged);
                    Future<?> waiting =
                        executor.submit(
                            () -> {
                              refuseOpen(cookie, merged);
                              return null;
                            });
                    await()
                        .atMost(Duration.ofSeconds(20))
                        .until(
                            () ->
                                Boolean.TRUE.equals(
                                    jdbcTemplate.queryForObject(
                                        "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted)",
                                        Boolean.class)));
                    mergeRow(kept, merged, member);
                    return waiting;
                  });
      opened.get(20, TimeUnit.SECONDS);
    }
    assertThat(recentOf("CUSTOMER", merged)).isZero();
  }

  @Test
  void 고객을_여는_중에_시작한_합치기는_기다렸다가_그_최근_기록까지_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long kept = insertCustomer(office, member, "남은 고객");
    long merged = insertCustomer(office, member, "합쳐지는 고객");
    Cookie cookie = cookieOf(owner);
    try (var executor = Executors.newSingleThreadExecutor()) {
      Future<?> merging =
          new TransactionTemplate(transactions)
              .execute(
                  status -> {
                    assertThat(overviews.lockTarget(office, "CUSTOMER", merged, null)).isTrue();
                    Future<?> waiting =
                        executor.submit(
                            () ->
                                mockMvc
                                    .perform(
                                        jsonPostAs(
                                                "/api/customers/merge",
                                                mergeBody(kept, merged),
                                                cookie)
                                            .header("If-Match", "1"))
                                    .andExpect(status().isOk()));
                    await()
                        .atMost(Duration.ofSeconds(20))
                        .until(
                            () ->
                                Boolean.TRUE.equals(
                                    jdbcTemplate.queryForObject(
                                        "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted)",
                                        Boolean.class)));
                    overviews.opened(office, member, "CUSTOMER", merged, Instant.now(), 50);
                    return waiting;
                  });
      merging.get(20, TimeUnit.SECONDS);
    }
    assertThat(recentOf("CUSTOMER", merged)).isZero();
  }

  @Test
  void 대기_중인_방문_신청이_많아도_오래된_몇_건만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long visit = coordination(owner, insertCustomer(office, member, "신청 고객"), "CONFIRMED");
    Instant start = TimeRules.startOfDisplayDay(today);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
              jdbcTemplate.update(
                  "INSERT INTO visit_request (condition_id, approval_id, property_id,"
                      + " applicant_office_id, applicant_membership_id, coordination_id,"
                      + " candidate_property_id, requested_start_at, requested_end_at,"
                      + " expected_duration_minutes, submitted_at, property_office_id) SELECT 1, 1,"
                      + " 1, ?, ?, ?, n, now(), now() + interval '30 minutes', 30, now() - n *"
                      + " interval '1 minute', ? FROM generate_series(1, 5000) n",
                  office,
                  member,
                  visit,
                  office);
              jdbcTemplate.execute("SET LOCAL session_replication_role = origin");
              jdbcTemplate.execute("ANALYZE visit_request");
              jdbcTemplate.execute("ANALYZE visit_coordination");
              List<Long> oldest =
                  jdbcTemplate.queryForList(
                      "SELECT id FROM visit_request ORDER BY candidate_property_id DESC LIMIT 11",
                      Long.class);
              for (Long assignee : Arrays.asList(null, member)) {
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () ->
                            assertThat(waiting(office, member, assignee, start)).isEqualTo(oldest));
                assertThat(reads.scans().get("visit_request")).as("%s", reads).isZero();
                assertThat(reads.rows().get("visit_request"))
                    .as("%s", reads)
                    .isLessThanOrEqualTo(50);
              }
              jdbcTemplate.execute("DROP INDEX ix_visit_request_office_pending");
              assertThat(waiting(office, member, null, start)).isEqualTo(oldest);
            });
  }

  @Test
  void 다른_직원의_방문과_요청이_앞에_많아도_담당한_것은_빠지지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var idle = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "섞인 고객");
    long property = createProperty(cookieOf(owner), "섞인 매물", categoryIdOf("APARTMENT"));
    Instant start = TimeRules.startOfDisplayDay(today);
    for (int i = 0; i < 40; i++) {
      visitAt(owner, customer, property, start.plusSeconds(i));
      coordination(owner, customer, "TIME_COLLECTING");
    }
    for (int i = 0; i < 3; i++) {
      visitAt(deputy, customer, property, start.plus(Duration.ofHours(23)).plusSeconds(i));
      coordination(deputy, customer, "TIME_COLLECTING");
    }
    assertThat(assigned(deputy, start, HomeOverviewRepository.Section.TODAY)).hasSize(3);
    assertThat(assigned(deputy, start, HomeOverviewRepository.Section.WAITING)).hasSize(3);
    assertThat(assigned(idle, start, HomeOverviewRepository.Section.TODAY)).isEmpty();
    assertThat(assigned(idle, start, HomeOverviewRepository.Section.WAITING)).isEmpty();
  }

  @Test
  void 다른_직원의_대기_중인_조율이_쌓여도_담당자의_조율만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var idle = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Instant start = TimeRules.startOfDisplayDay(today);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              String insert =
                  "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id,"
                      + " status, period_start_date, period_end_date, created_at,"
                      + " reschedule_trigger_type, reschedule_raised_at) SELECT ?, ?, ?, s,"
                      + " CURRENT_DATE, CURRENT_DATE, now() - n * interval '1 minute', CASE WHEN"
                      + " s = 'RESCHEDULE_REQUIRED' THEN 'SCHEDULE_CHANGED' END, CASE WHEN s ="
                      + " 'RESCHEDULE_REQUIRED' THEN now() END FROM generate_series(?, ?) n,"
                      + " unnest(ARRAY['TIME_COLLECTING', 'FINAL_CONFIRMATION_REQUIRED',"
                      + " 'RESCHEDULE_REQUIRED']) s";
              long office = owner.office().getId();
              long member = owner.membership().getId();
              long customer = insertCustomer(office, member, "대기 고객");
              jdbcTemplate.update(insert, office, customer, member, 1_000, 6_000);
              jdbcTemplate.update(insert, office, customer, deputy.membership().getId(), 1, 3);
              jdbcTemplate.execute("ANALYZE visit_coordination");
              for (var staff : List.of(deputy, idle)) {
                int each = staff == deputy ? 3 : 0;
                var reads =
                    TableReads.of(
                        jdbcTemplate,
                        () ->
                            assertThat(
                                    assigned(staff, start, HomeOverviewRepository.Section.WAITING))
                                .hasSize(2 * each));
                assertThat(reads.scans().get("visit_coordination")).as("%s", reads).isZero();
                assertThat(reads.rows().get("visit_coordination"))
                    .as("%s", reads)
                    .isLessThanOrEqualTo(30);
              }
            });
  }

  private List<Long> assigned(
      TestData.Staff staff, Instant start, HomeOverviewRepository.Section section) {
    long member = staff.membership().getId();
    return overviews
        .rows(
            staff.office().getId(),
            member,
            member,
            true,
            null,
            today,
            start,
            TimeRules.endOfDisplayDayExclusive(today),
            start,
            new HomeOverviewRepository.Limits(21, 11, 11, 11))
        .stream()
        .filter(row -> row.section() == section)
        .peek(row -> assertThat(row.memberId()).isEqualTo(member))
        .map(HomeOverviewRepository.Row::id)
        .toList();
  }

  private List<Long> waiting(long office, long member, Long assignee, Instant start) {
    return overviews
        .rows(
            office,
            member,
            assignee,
            false,
            null,
            today,
            start,
            TimeRules.endOfDisplayDayExclusive(today),
            Instant.now(),
            new HomeOverviewRepository.Limits(21, 11, 11, 11))
        .stream()
        .filter(row -> "VISIT_REQUEST".equals(row.kind()))
        .map(HomeOverviewRepository.Row::id)
        .toList();
  }

  private long recentOf(String type, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM recent_record WHERE target_type = ? AND target_id = ?",
        Long.class,
        type,
        id);
  }

  @Test
  void 고객과_매물과_계약을_지우면_모든_직원의_최근_기록도_함께_지운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long deleted = insertCustomer(office, member, "지울 고객");
    long imported = insertCustomer(office, member, "가져온 고객");
    long left = insertCustomer(office, member, "남는 고객");
    long draft = createProperty(cookie, "지울 매물", categoryIdOf("APARTMENT"));
    long importedDraft = createProperty(cookie, "가져온 매물", categoryIdOf("APARTMENT"));
    long property = createProperty(cookie, "남는 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET registration_stage = 'DRAFT' WHERE id IN (?, ?)",
        draft,
        importedDraft);
    long contract =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, managing_membership_id, deal_type,"
                + " contract_status) VALUES (?, ?, ?, 'SALE', 'DRAFT') RETURNING id",
            Long.class,
            office,
            property,
            member);
    long importedContract =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, managing_membership_id, deal_type,"
                + " contract_status) VALUES (?, ?, ?, 'SALE', 'DRAFT') RETURNING id",
            Long.class,
            office,
            property,
            member);
    for (Cookie staff : List.of(cookie, cookieOf(agent))) {
      for (long id : List.of(deleted, imported, left)) {
        open(staff, "CUSTOMER", id);
      }
      for (long id : List.of(draft, importedDraft, property)) {
        open(staff, "PROPERTY", id);
      }
      open(staff, "CONTRACT", contract);
      open(staff, "CONTRACT", importedContract);
    }

    for (String path :
        List.of(
            "/api/customers/" + deleted,
            "/api/properties/" + draft,
            "/api/contracts/" + contract + "/draft")) {
      mockMvc.perform(deleteAs(path, cookie)).andExpect(status().isNoContent());
    }
    customerImports.remove(imported);
    propertyImports.remove(importedDraft);
    contractImports.remove(office, importedContract);

    assertThat(recentOf("CUSTOMER", deleted)).isZero();
    assertThat(recentOf("CUSTOMER", imported)).isZero();
    assertThat(recentOf("PROPERTY", draft)).isZero();
    assertThat(recentOf("PROPERTY", importedDraft)).isZero();
    assertThat(recentOf("CONTRACT", contract)).isZero();
    assertThat(recentOf("CONTRACT", importedContract)).isZero();
    assertThat(recentOf("CUSTOMER", left)).isEqualTo(2);
    assertThat(recentOf("PROPERTY", property)).isEqualTo(2);
  }

  @Test
  void 업무가_생긴_곳을_주고_중개보조원에게는_본인_방문의_번호만_준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
    long property = createProperty(cookieOf(owner), "매물", categoryIdOf("APARTMENT"));
    long theirVisit = coordination(owner, customer, "CONFIRMED");
    long ownVisit = coordination(deputy, customer, "CONFIRMED");
    long theirs = visitTask(deputy, theirVisit, property);
    long own = visitTask(deputy, ownVisit, property);
    task(deputy, "손으로 만든 업무", today);

    JsonNode items = overview(cookieOf(deputy), "").get("today").get("items");
    assertThat(values(items, "sourceType")).containsExactlyInAnyOrder("VISIT", "VISIT", "MANUAL");
    assertThat(numbers(items, "sourceId")).containsExactly(own);
    assertThat(numbers(items, "parentId")).containsExactly(ownVisit);

    JsonNode all = overview(cookieOf(owner), "").get("today").get("items");
    assertThat(numbers(all, "sourceId")).containsExactlyInAnyOrder(theirs, own);
    assertThat(numbers(all, "parentId")).containsExactlyInAnyOrder(theirVisit, ownVisit);
  }

  private static List<Long> numbers(JsonNode items, String field) {
    List<Long> numbers = new ArrayList<>();
    items.forEach(
        item -> {
          if (!item.get(field).isNull()) {
            numbers.add(item.get(field).longValue());
          }
        });
    return numbers;
  }

  private long visitTask(TestData.Staff assignee, long coordination, long property) {
    long office = assignee.office().getId();
    Long candidate =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
                + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1) RETURNING id",
            Long.class,
            coordination,
            office,
            property,
            office);
    Long item =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
                + " scheduled_start_at, scheduled_end_at, sort_order) VALUES (?, ?, ?,"
                + " '2030-01-01T01:00:00Z', '2030-01-01T02:00:00Z', 1) RETURNING id",
            Long.class,
            coordination,
            office,
            candidate);
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, source_type,"
            + " source_id) VALUES (?, '방문 안내', ?, ?, 'VISIT', ?)",
        office,
        assignee.membership().getId(),
        today,
        item);
    return item;
  }

  private void recontact(TestData.Staff staff, long customer, String title, LocalDate due) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " task_kind) VALUES (?, ?, ?, ?, ?, 'RECONTACT')",
        staff.office().getId(),
        title,
        staff.membership().getId(),
        due,
        customer);
  }

  @Test
  void 오늘까지_연락할_업무를_오래된_것부터_따로_모으고_보조원에게는_고객_이름을_가린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long office = owner.office().getId();
    long theirs = insertCustomer(office, owner.membership().getId(), "대표 고객");
    long own = insertCustomer(office, agent.membership().getId(), "담당 고객");
    recontact(owner, theirs, "오늘 전화", today);
    recontact(owner, theirs, "내일 전화", today.plusDays(1));
    recontact(agent, own, "지난 전화", today.minusDays(2));
    recontact(agent, theirs, "다른 고객 전화", today);
    recontact(deputy, theirs, "보조원 전화", today);
    task(owner, "일반 업무", today);

    JsonNode all = overview(cookieOf(owner), "").get("recontact");
    assertThat(values(all.get("items"), "title"))
        .startsWith("지난 전화")
        .containsExactlyInAnyOrder("지난 전화", "오늘 전화", "다른 고객 전화", "보조원 전화");
    assertThat(all.get("items").get(0).get("subtitle").asString()).isEqualTo("담당 고객");
    assertThat(all.get("items").get(0).get("reason").asString()).isEqualTo("OVERDUE");
    assertThat(all.get("items").get(1).get("reason").asString()).isEqualTo("DUE_TODAY");
    assertThat(all.get("hasMore").booleanValue()).isFalse();
    assertThat(values(overview(cookieOf(owner), "?mine=true").at("/recontact/items"), "title"))
        .containsExactly("오늘 전화");
    JsonNode assisted = overview(cookieOf(deputy), "").at("/recontact/items");
    assertThat(values(assisted, "title")).containsExactly("보조원 전화");
    assertThat(assisted.get(0).get("subtitle").isNull()).isTrue();
  }

  @Test
  void 시각이_있는_업무가_많아도_연락과_중요_업무에서_종일_업무가_먼저_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "연락할 고객");
    for (int i = 0; i < 21; i++) {
      recontact(owner, customer, "시각 업무", today);
    }
    jdbcTemplate.update("UPDATE task SET due_time = '09:00', importance = 1");
    recontact(owner, customer, "종일 업무", today);
    jdbcTemplate.update("UPDATE task SET importance = 1");

    JsonNode body = overview(cookieOf(owner), "");

    assertThat(body.at("/recontact/items")).hasSize(20);
    assertThat(body.at("/recontact/items/0/title").asString()).isEqualTo("종일 업무");
    assertThat(body.at("/recontact/hasMore").booleanValue()).isTrue();
    assertThat(body.get("priority")).hasSize(10);
    assertThat(body.at("/priority/0/title").asString()).isEqualTo("종일 업무");
  }

  private static final List<String> MARKED =
      List.of(
          "ix_task_office_marked_todo",
          "ix_task_office_recontact_todo",
          "ix_task_assignee_marked_todo",
          "ix_task_office_high_todo");

  private Map<String, Long> reads() {
    return MARKED.stream()
        .collect(
            Collectors.toMap(
                index -> index,
                index ->
                    jdbcTemplate.queryForObject(
                        "SELECT pg_stat_get_xact_tuples_returned(CAST(? AS regclass))",
                        Long.class,
                        index)));
  }

  private Map<String, Long> readsSince(Map<String, Long> before) {
    Map<String, Long> after = reads();
    after.replaceAll((index, count) -> count - before.get(index));
    return after;
  }

  @Test
  void 남이_맡은_중요_업무와_재연락이_많아도_내_담당_보기는_내_것만_찾는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long customer = insertCustomer(office, owner.membership().getId(), "고객");
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " task_kind, importance) SELECT ?, '남의 업무', ?, CAST(? AS date) - n % 300, ?,"
            + " CASE WHEN n % 2 = 0 THEN 'RECONTACT' END, 1 + n % 2 FROM generate_series(1, 6000)"
            + " n",
        office, owner.membership().getId(), today, customer);
    recontact(agent, customer, "내 전화", today);
    task(agent, "내 중요 업무", today);
    jdbcTemplate.update("UPDATE task SET importance = 1 WHERE title = '내 중요 업무'");
    long me = agent.membership().getId();
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              Map<String, Long> before = reads();
              List<String> titles =
                  overviews
                      .rows(
                          office,
                          me,
                          me,
                          false,
                          me,
                          today,
                          TimeRules.startOfDisplayDay(today),
                          TimeRules.endOfDisplayDayExclusive(today),
                          Instant.now(),
                          new HomeOverviewRepository.Limits(21, 11, 11, 11))
                      .stream()
                      .filter(
                          row ->
                              row.section() == HomeOverviewRepository.Section.RECONTACT
                                  || row.section() == HomeOverviewRepository.Section.HIGH)
                      .map(HomeOverviewRepository.Row::title)
                      .toList();
              assertThat(titles).containsExactlyInAnyOrder("내 전화", "내 중요 업무");
              Map<String, Long> read = readsSince(before);
              assertThat(read.get("ix_task_office_marked_todo")).isZero();
              assertThat(read.get("ix_task_office_recontact_todo")).isZero();
              assertThat(read.get("ix_task_assignee_marked_todo")).isBetween(2L, 10L);
            });
  }

  @Test
  void 하루에_중요_업무가_몰려도_종일_업무부터_한_쪽만큼만_읽는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long me = owner.membership().getId();
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time,"
            + " importance) SELECT ?, '시각 중요 업무', ?, ?, TIME '09:00' + n % 60 * interval '1"
            + " minute', 1 FROM generate_series(1, 5000) n",
        office, me, today);
    task(owner, "종일 중요 업무", today);
    jdbcTemplate.update("UPDATE task SET importance = 1 WHERE title = '종일 중요 업무'");
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              Map<String, Long> before = reads();
              List<String> titles =
                  overviews
                      .rows(
                          office,
                          me,
                          null,
                          false,
                          null,
                          today,
                          TimeRules.startOfDisplayDay(today),
                          TimeRules.endOfDisplayDayExclusive(today),
                          Instant.now(),
                          new HomeOverviewRepository.Limits(21, 11, 11, 11))
                      .stream()
                      .filter(row -> row.section() == HomeOverviewRepository.Section.HIGH)
                      .map(HomeOverviewRepository.Row::title)
                      .toList();
              assertThat(titles).hasSize(11).startsWith("종일 중요 업무");
              Map<String, Long> read = readsSince(before);
              assertThat(read.get("ix_task_office_marked_todo")).isZero();
              assertThat(read.get("ix_task_office_high_todo")).isBetween(11L, 20L);
            });
  }

  @Test
  void 중요한_업무는_지난_업무보다_먼저_나오고_한_번만_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    task(owner, "오래된 업무", today.minusDays(9));
    task(owner, "중요한 지난 업무", today.minusDays(1));
    task(owner, "오늘 업무", today);
    task(owner, "중요한 오늘 업무", today);
    task(owner, "중요한 내일 업무", today.plusDays(1));
    jdbcTemplate.update("UPDATE task SET importance = 1 WHERE title LIKE '중요한%'");

    JsonNode body = overview(cookieOf(owner), "");

    assertThat(values(body.get("priority"), "title"))
        .containsExactly("중요한 지난 업무", "중요한 오늘 업무", "오래된 업무", "오늘 업무");
    assertThat(values(body.get("priority"), "importance"))
        .containsExactly("HIGH", "HIGH", "NORMAL", "NORMAL");
    assertThat(values(body.get("overdue").get("items"), "title"))
        .containsExactly("오래된 업무", "중요한 지난 업무");
  }
}
