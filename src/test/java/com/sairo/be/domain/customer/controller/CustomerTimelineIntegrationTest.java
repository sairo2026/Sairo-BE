package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.customer.repository.CustomerReadRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerTimelineIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private PlatformTransactionManager transactions;
  @Autowired private CustomerReadRepository customers;

  private JsonNode timeline(long customer, String query, Cookie cookie) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet("/api/customers/" + customer + "/timeline" + query, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private static List<String> kinds(JsonNode timeline) {
    List<String> kinds = new ArrayList<>();
    timeline.get("items").forEach(item -> kinds.add(item.get("kind").asString()));
    return kinds;
  }

  private void consultation(TestData.Staff staff, long customer, String content, String at) {
    jdbcTemplate.update(
        "INSERT INTO customer_consultation (customer_id, occurred_at, author_membership_id,"
            + " content, consultation_type) VALUES (?, CAST(? AS timestamptz), ?, ?, 'FOLLOWUP')",
        customer,
        at,
        staff.membership().getId(),
        content);
  }

  @Test
  void 병합된_고객까지_여러_기록을_한_시간순으로_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long primary = insertCustomer(office, member, "남는 고객");
    long merged = insertCustomer(office, member, "합친 고객");
    jdbcTemplate.update("UPDATE customer SET created_at = '2026-01-01T00:00:00Z'");
    consultation(owner, merged, "가".repeat(300), "2026-02-01T00:00:00Z");
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " status, created_at, completed_at) VALUES (?, '확인 전화', ?, '2026-03-05', ?, 'DONE',"
            + " '2026-03-01T00:00:00Z', '2026-03-04T00:00:00Z')",
        office,
        member,
        primary);
    jdbcTemplate.update(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " from_membership_id, to_membership_id, actor_membership_id, created_at) VALUES (?,"
            + " 'CUSTOMER', ?, 'ASSIGN', ?, ?, ?, '2026-03-02T00:00:00Z')",
        office,
        primary,
        member,
        agent.membership().getId(),
        member);
    long coordination =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) VALUES (?, ?, ?, 'COORDINATABLE',"
                + " '2026-04-01', '2026-04-05') RETURNING id",
            Long.class,
            office,
            merged,
            member);
    jdbcTemplate.update(
        "INSERT INTO visit_coordination_status_history (coordination_id, from_status, to_status,"
            + " source, effective_at) VALUES (?, 'TIME_COLLECTING', 'COORDINATABLE', 'STAFF',"
            + " '2026-03-20T00:00:00Z')",
        coordination);
    long property = createProperty(cookie, "타임라인 매물", categoryIdOf("APARTMENT"));
    long contract =
        jdbcTemplate.queryForObject(
            "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id)"
                + " VALUES (?, ?, 'SALE', ?) RETURNING id",
            Long.class,
            office,
            property,
            member);
    jdbcTemplate.update(
        "INSERT INTO contract_party (contract_id, side, sequence_no, name, customer_id) VALUES (?,"
            + " 'BUYER_TENANT', 1, '당사자', ?)",
        contract,
        primary);
    jdbcTemplate.update(
        "INSERT INTO contract_status_history (contract_id, track, to_status, effective_at) VALUES"
            + " (?, 'CONTRACT', 'DRAFT', '2026-04-10T00:00:00Z')",
        contract);
    mergeRow(primary, merged, member);

    JsonNode all = timeline(merged, "", cookie);

    assertThat(all.get("customerId").longValue()).isEqualTo(primary);
    assertThat(kinds(all))
        .containsExactly(
            "CUSTOMER_MERGED",
            "CONTRACT_STATUS",
            "VISIT_STATUS",
            "TASK_DONE",
            "ASSIGNMENT",
            "TASK_CREATED",
            "CONSULTATION",
            "CUSTOMER_CREATED",
            "CUSTOMER_CREATED");
    JsonNode items = all.get("items");
    assertThat(items.get(1).get("title").asString()).isEqualTo("타임라인 매물");
    assertThat(items.get(2).get("toStatus").asString()).isEqualTo("COORDINATABLE");
    assertThat(items.get(4).get("subjectName").asString()).isNotBlank();
    assertThat(items.get(6).get("detail").asString()).hasSize(200);
    assertThat(kinds(timeline(primary, "?types=TASK&types=VISIT", cookie)))
        .containsExactly("VISIT_STATUS", "TASK_DONE", "TASK_CREATED");
  }

  @Test
  void 여러_번_합친_고객은_모두_모으고_다른_사무소가_섞인_병합은_보이지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long primary = insertCustomer(office, member, "남는 고객");
    long middle = insertCustomer(office, member, "한 번 합친 고객");
    long first = insertCustomer(office, member, "두 번 합친 고객");
    long foreign = insertCustomer(other.office().getId(), other.membership().getId(), "다른 사무소 고객");
    consultation(owner, first, "같은 사무소 상담", "2026-02-01T00:00:00Z");
    consultation(other, foreign, "다른 사무소 상담", "2026-02-02T00:00:00Z");
    mergeRow(middle, first, member);
    mergeRow(primary, middle, member);
    mergeRow(primary, foreign, member);

    JsonNode result = timeline(primary, "", cookie);

    assertThat(kinds(result))
        .containsExactlyInAnyOrder(
            "CUSTOMER_MERGED",
            "CUSTOMER_MERGED",
            "CUSTOMER_CREATED",
            "CUSTOMER_CREATED",
            "CUSTOMER_CREATED",
            "CONSULTATION");
    List<Long> merged = new ArrayList<>();
    result
        .get("items")
        .forEach(
            item -> {
              if ("CUSTOMER_MERGED".equals(item.get("kind").asString())) {
                merged.add(item.get("sourceId").longValue());
              }
            });
    assertThat(merged).containsExactlyInAnyOrder(middle, first);
    assertThat(result.toString()).contains("같은 사무소 상담").doesNotContain("다른 사무소");

    JsonNode reverse = timeline(foreign, "", cookieOf(other));
    assertThat(reverse.get("customerId").longValue()).isEqualTo(foreign);
    assertThat(kinds(reverse)).containsExactlyInAnyOrder("CONSULTATION", "CUSTOMER_CREATED");
    assertThat(reverse.toString()).contains("다른 사무소 상담").doesNotContain("같은 사무소", "남는 고객", "합친 고객");
    JsonNode detail =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/customers/" + foreign, cookieOf(other)))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(detail.get("mergedIntoCustomerId").isNull()).isTrue();
  }

  @Test
  void 같은_시각의_기록도_쪽을_넘겨_모두_한_번씩_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "쪽 고객");
    for (int i = 0; i < 60; i++) {
      consultation(owner, customer, "문의 " + i, "2026-05-0" + (1 + i / 20) + "T00:00:00Z");
    }
    List<Long> seen = new ArrayList<>();
    String cursor = "";
    for (int page = 0; page < 3; page++) {
      JsonNode result = timeline(customer, "?types=CONSULTATION&size=25" + cursor, cookie);
      result.get("items").forEach(item -> seen.add(item.get("sourceId").longValue()));
      if (page < 2) {
        cursor = "&cursor=" + result.get("nextCursor").asString();
      } else {
        assertThat(result.get("hasNext").booleanValue()).isFalse();
      }
    }
    assertThat(seen).hasSize(60).doesNotHaveDuplicates();
  }

  @Test
  void 다른_사무소와_중개보조원은_보지_못하고_잘못된_조건을_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "권한 고객");
    String url = "/api/customers/" + customer + "/timeline";
    assertError(mockMvc.perform(authedGet(url, cookieOf(other))), ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc.perform(authedGet(url, cookieOf(deputy))).andExpect(status().isForbidden());
    assertFieldError(
        mockMvc.perform(authedGet(url + "?types=SECRET", cookieOf(owner))),
        "types",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(authedGet(url + "?cursor=9.9", cookieOf(owner))),
        "cursor",
        "INVALID_FORMAT");
  }

  @Test
  void 상담_내용이_잘렸는지_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
    consultation(owner, customer, "가".repeat(200), "2026-02-01T00:00:00Z");
    consultation(owner, customer, "나".repeat(201), "2026-02-02T00:00:00Z");
    JsonNode items = timeline(customer, "?types=CONSULTATION", cookieOf(owner)).get("items");
    assertThat(items.get(0).get("detailTruncated").booleanValue()).isTrue();
    assertThat(items.get(1).get("detailTruncated").booleanValue()).isFalse();
  }

  @Test
  void 재연락_업무와_문자_상담을_이력에서_구분한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long customer = insertCustomer(owner.office().getId(), member, "고객");
    String task =
        "{\"title\":\"%s\",\"assigneeMembershipId\":"
            + member
            + ",\"dueDate\":\"2027-01-10\",\"relatedCustomerId\":"
            + customer
            + "%s}";
    long recontact =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/tasks",
                            task.formatted("다시 전화", ",\"taskKind\":\"RECONTACT\""),
                            cookie))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.taskKind").value("RECONTACT"))
                    .andReturn())
            .get("taskId")
            .longValue();
    mockMvc
        .perform(jsonPostAs("/api/tasks", task.formatted("보통 업무", ""), cookie))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.taskKind").doesNotExist());
    String consultation =
        "{\"occurredAt\":\"2026-02-01T10:00:00+09:00\",\"content\":\"문의\","
            + "\"consultationType\":\"FOLLOWUP\"%s}";
    String url = "/api/customers/" + customer + "/consultations";
    long sms =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            url, consultation.formatted(",\"contactMethod\":\"SMS\""), cookie))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.contactMethod").value("SMS"))
                    .andReturn())
            .get("consultationId")
            .longValue();

    JsonNode items = timeline(customer, "?types=TASK,CONSULTATION", cookie).get("items");
    assertThat(items).hasSize(3);
    for (JsonNode item : items) {
      boolean marked = item.get("sourceId").longValue() == recontact;
      if ("TASK_CREATED".equals(item.get("kind").asString())) {
        assertThat(item.get("taskKind").isNull()).isEqualTo(!marked);
        assertThat(item.get("contactMethod").isNull()).isTrue();
      } else {
        assertThat(item.get("contactMethod").asString()).isEqualTo("SMS");
        assertThat(item.get("taskKind").isNull()).isTrue();
      }
    }

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/customer-consultations/" + sms,
                "{\"contactMethod\":\"PHONE\",\"correctionReason\":\"전화였음\"}",
                cookie,
                1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contactMethod").value("PHONE"))
        .andExpect(jsonPath("$.content").value("문의"));
    mockMvc
        .perform(authedGet("/api/customer-consultations/" + sms + "/revisions", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].previousContactMethod").value("SMS"));
    mockMvc
        .perform(jsonPatchAs("/api/tasks/" + recontact, "{\"taskKind\":null}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.taskKind").doesNotExist());
  }

  private long appointment(TestData.Staff staff, long customer, long property, String at) {
    long office = staff.office().getId();
    long coordination =
        jdbcTemplate.queryForObject(
            "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date) VALUES (?, ?, ?, 'CONFIRMED',"
                + " CAST(? AS date), CAST(? AS date) + 7) RETURNING id",
            Long.class,
            office,
            customer,
            staff.membership().getId(),
            at,
            at);
    return item(office, coordination, candidate(office, coordination, property), at);
  }

  private long candidate(long office, long coordination, long property) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO visit_candidate_property (coordination_id, office_id, property_id,"
            + " property_office_id, sort_order) VALUES (?, ?, ?, ?, 1) RETURNING id",
        Long.class,
        coordination,
        office,
        property,
        office);
  }

  private long item(long office, long coordination, long candidate, String at) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO visit_schedule_item (coordination_id, office_id, candidate_property_id,"
            + " scheduled_start_at, scheduled_end_at, sort_order) VALUES (?, ?, ?, CAST(? AS"
            + " timestamptz), CAST(? AS timestamptz) + interval '30 minutes', 1) RETURNING id",
        Long.class,
        coordination,
        office,
        candidate,
        at,
        at);
  }

  @Test
  void 이_고객의_약속만_약속_시각과_매물과_지금_상태로_보이고_바뀐_약속은_한_번만_나온다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long customer = insertCustomer(office, owner.membership().getId(), "고객");
    long other = insertCustomer(office, owner.membership().getId(), "다른 고객");
    long property = createProperty(cookie, "약속 매물", categoryIdOf("APARTMENT"));
    long past = appointment(owner, customer, property, "2026-02-01T01:00:00Z");
    jdbcTemplate.update("UPDATE visit_schedule_item SET result = 'NO_SHOW' WHERE id = ?", past);
    long replaced = appointment(owner, customer, property, "2029-03-01T01:00:00Z");
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET result = 'CANCELLED' WHERE id = ?", replaced);
    long coordination =
        jdbcTemplate.queryForObject(
            "SELECT coordination_id FROM visit_schedule_item WHERE id = ?", Long.class, replaced);
    long candidate =
        jdbcTemplate.queryForObject(
            "SELECT candidate_property_id FROM visit_schedule_item WHERE id = ?",
            Long.class,
            replaced);
    item(office, coordination, candidate, "2029-03-02T01:00:00Z");
    long cancelled = appointment(owner, customer, property, "2029-04-01T01:00:00Z");
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET result = 'CANCELLED' WHERE id = ?", cancelled);
    long undecided = appointment(owner, customer, property, "2029-05-01T01:00:00Z");
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = NULL, scheduled_end_at = NULL WHERE"
            + " id = ?",
        undecided);
    appointment(owner, other, property, "2029-06-01T01:00:00Z");

    JsonNode items = timeline(customer, "?types=VISIT", cookie).get("items");

    assertThat(items).hasSize(3);
    assertThat(kinds(timeline(customer, "?types=VISIT", cookie))).containsOnly("VISIT_APPOINTMENT");
    assertThat(items.get(0).get("toStatus").asString()).isEqualTo("CANCELLED");
    assertThat(items.get(1).get("toStatus").asString()).isEqualTo("SCHEDULED");
    assertThat(items.get(1).get("sourceId").longValue()).isEqualTo(coordination);
    assertThat(items.get(1).get("at").asString()).startsWith("2029-03-02T10:00");
    assertThat(items.get(2).get("toStatus").asString()).isEqualTo("NO_SHOW");
    items.forEach(row -> assertThat(row.get("title").asString()).isEqualTo("약속 매물"));
  }

  @Test
  void 미래_약속과_지난_기록이_섞여도_다음_쪽에서_빠지거나_겹치지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "고객");
    long property = createProperty(cookie, "약속 매물", categoryIdOf("APARTMENT"));
    for (int i = 0; i < 20; i++) {
      appointment(owner, customer, property, "2029-01-01T0" + i % 3 + ":00:00Z");
      consultation(owner, customer, "상담 " + i, "2026-02-01T00:00:00Z");
    }
    List<String> seen = new ArrayList<>();
    String cursor = "";
    boolean more = true;
    while (more) {
      JsonNode page = timeline(customer, "?size=25" + cursor, cookie);
      page.get("items")
          .forEach(
              row -> seen.add(row.get("kind").asString() + ":" + row.get("sourceId").longValue()));
      more = page.get("hasNext").booleanValue();
      cursor = "&cursor=" + page.get("nextCursor").asString("");
    }
    assertThat(seen).hasSize(41).doesNotHaveDuplicates();
    assertThat(seen.subList(0, 20)).allMatch(key -> key.startsWith("VISIT_APPOINTMENT"));
    assertThat(seen.getLast()).startsWith("CONSULTATION");
  }

  private void task(TestData.Staff staff, long customer, String kind, String due, String status) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " task_kind, status, completed_at) VALUES (?, '전화', ?, CAST(? AS date), ?, ?, ?,"
            + " CASE WHEN ? = 'DONE' THEN now() END)",
        staff.office().getId(),
        staff.membership().getId(),
        due,
        customer,
        kind,
        status,
        status);
  }

  @Test
  void 최근_연락일과_다음_연락일은_병합된_고객까지_모으고_없으면_비운다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long primary = insertCustomer(office, member, "연락 고객");
    long merged = insertCustomer(office, member, "합친 고객");
    long quiet = insertCustomer(office, member, "조용한 고객");
    consultation(owner, primary, "먼저", "2026-02-01T00:00:00Z");
    consultation(owner, merged, "나중", "2026-02-03T00:00:00Z");
    task(owner, primary, "RECONTACT", "2026-05-02", "TODO");
    task(owner, merged, "RECONTACT", "2026-05-01", "TODO");
    task(owner, primary, "RECONTACT", "2026-04-01", "DONE");
    task(owner, primary, null, "2026-04-02", "TODO");
    mergeRow(primary, merged, member);

    for (JsonNode items :
        List.of(
            read(authedGet("/api/customers", cookie)).get("items"),
            read(jsonPostAs("/api/customers/search", "{\"criteria\":{}}", cookie)).get("items"),
            read(jsonPostAs("/api/customers/slice", "{\"criteria\":{}}", cookie)).get("items"),
            read(jsonPostAs("/api/customers/filter", "{\"criteria\":{}}", cookie)).get("items"))) {
      assertContact(itemOf(items, primary), "2026-02-03T09:00:00+09:00", "2026-05-01");
      assertContact(itemOf(items, quiet), null, null);
    }
    assertContact(
        read(authedGet("/api/customers/" + primary, cookie)),
        "2026-02-03T09:00:00+09:00",
        "2026-05-01");
    assertContact(read(authedGet("/api/customers/" + merged, cookie)), null, null);
  }

  private JsonNode read(MockHttpServletRequestBuilder request) throws Exception {
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private static JsonNode itemOf(JsonNode items, long customer) {
    for (JsonNode item : items) {
      if (item.get("customerId").longValue() == customer) {
        return item;
      }
    }
    throw new AssertionError(customer);
  }

  @Test
  void 볼_수_없는_공유_업무의_예정일은_다음_연락일에_넣지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long customer = insertCustomer(office, outsider.membership().getId(), "연락 고객");
    consultation(owner, customer, "상담", "2026-02-03T00:00:00Z");
    task(owner, customer, "RECONTACT", "2026-05-01", "TODO");
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now() FROM"
            + " task WHERE related_customer_id = ?",
        participant.membership().getId(),
        owner.membership().getId(),
        customer);
    task(owner, customer, "RECONTACT", "2026-05-02", "TODO");

    for (var viewer : List.of(owner, participant, outsider)) {
      Cookie cookie = cookieOf(viewer);
      String next = viewer == outsider ? "2026-05-02" : "2026-05-01";
      for (JsonNode item :
          List.of(
              itemOf(read(authedGet("/api/customers", cookie)).get("items"), customer),
              itemOf(
                  read(jsonPostAs("/api/customers/filter", "{\"criteria\":{}}", cookie))
                      .get("items"),
                  customer),
              read(authedGet("/api/customers/" + customer, cookie)))) {
        assertContact(item, "2026-02-03T09:00:00+09:00", next);
      }
    }
  }

  @Test
  void 한_고객에_재연락이_몰려도_다음_연락일은_한_건만_읽는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long busy = insertCustomer(office, member, "재연락이 많은 고객");
    long quiet = insertCustomer(office, member, "조용한 고객");
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " task_kind) SELECT ?, '전화', ?, DATE '2027-01-01' + n, ?, 'RECONTACT' FROM"
            + " generate_series(1, 3000) n",
        office,
        member,
        busy);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              jdbcTemplate.execute("ANALYZE customer");
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () -> {
                        var dates = customers.findContactDates(office, List.of(busy, quiet), null);
                        assertThat(dates.get(busy).nextContactOn()).isEqualTo("2027-01-02");
                        assertThat(dates.get(quiet).nextContactOn()).isNull();
                      });
              assertThat(reads.scans().get("task")).as("%s", reads).isZero();
              assertThat(reads.rows().get("task")).as("%s", reads).isLessThanOrEqualTo(5);
            });
  }

  @Test
  void 볼_수_없는_공유_재연락이_오백_건이면_그_고객의_재연락만_읽고_볼_수_있는_날을_찾는다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long busy = insertCustomer(office, member, "숨은 재연락이 많은 고객");
    long crowded = insertCustomer(office, member, "다른 고객");
    String tasks =
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " task_kind) SELECT ?, '전화', ?, DATE '2027-01-01' + n, ?, 'RECONTACT' FROM"
            + " generate_series(1, ?) n";
    jdbcTemplate.update(tasks, office, member, busy, 500);
    jdbcTemplate.update(tasks, office, member, crowded, 5000);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now() FROM"
            + " task WHERE related_customer_id = ?",
        participant.membership().getId(),
        member,
        busy);
    task(owner, busy, "RECONTACT", "2029-01-01", "TODO");
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute("ANALYZE task");
              jdbcTemplate.execute("ANALYZE work_share");
              var reads =
                  TableReads.of(
                      jdbcTemplate,
                      () ->
                          assertThat(
                                  customers
                                      .findContactDates(
                                          office, List.of(busy), outsider.membership().getId())
                                      .get(busy)
                                      .nextContactOn())
                              .isEqualTo("2029-01-01"));
              assertThat(reads.scans().get("task")).as("%s", reads).isZero();
              assertThat(reads.rows().get("task")).as("%s", reads).isLessThanOrEqualTo(510);
            });
  }

  @Test
  void 상담_방법을_모르는_서버가_정정해도_정정_전_상담_방법이_이력에_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long member = owner.membership().getId();
    long customer = insertCustomer(owner.office().getId(), member, "고객");
    for (String method : Arrays.asList("SMS", null)) {
      long consultation =
          jdbcTemplate.queryForObject(
              "INSERT INTO customer_consultation (customer_id, occurred_at, author_membership_id,"
                  + " content, consultation_type, contact_method) VALUES (?, now(), ?, '문의',"
                  + " 'FOLLOWUP', ?) RETURNING id",
              Long.class,
              customer,
              member,
              method);
      jdbcTemplate.update(
          "INSERT INTO customer_consultation_revision (consultation_id, previous_occurred_at,"
              + " previous_content, previous_consultation_type, correction_reason,"
              + " corrected_by_membership_id, corrected_at) SELECT id, occurred_at, content,"
              + " consultation_type, '오타', ?, now() FROM customer_consultation WHERE id = ?",
          member,
          consultation);
      jdbcTemplate.update(
          "UPDATE customer_consultation SET content = '정정' WHERE id = ?", consultation);

      JsonNode item =
          read(authedGet("/api/customer-consultations/" + consultation + "/revisions", cookie))
              .at("/items/0");

      assertThat(item.get("previousContent").asString()).isEqualTo("문의");
      JsonNode previous = item.get("previousContactMethod");
      assertThat(previous == null || previous.isNull() ? null : previous.asString())
          .isEqualTo(method);
    }
  }

  private static void assertContact(JsonNode item, String last, String next) {
    if (last == null) {
      assertThat(item.get("lastContactAt").isNull()).isTrue();
      assertThat(item.get("nextContactOn").isNull()).isTrue();
      return;
    }
    assertThat(OffsetDateTime.parse(item.get("lastContactAt").asString()))
        .isEqualTo(OffsetDateTime.parse(last));
    assertThat(item.get("nextContactOn").asString()).isEqualTo(next);
  }
}
