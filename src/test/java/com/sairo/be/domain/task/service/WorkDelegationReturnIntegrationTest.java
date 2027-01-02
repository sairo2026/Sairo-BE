package com.sairo.be.domain.task.service;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkAssignmentEvents;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(
    properties = {"sairo.work.handoff-enabled=true", "sairo.work.assigned-edit-only=true"})
class WorkDelegationReturnIntegrationTest extends CustomerIntegrationTestBase {

  private static final String DELEGATIONS = "/api/work/handover/delegations";

  @Autowired private WorkDelegationReturnJob job;
  @Autowired private WorkDelegationReturns returns;

  private TestData.Staff owner;
  private TestData.Staff from;
  private TestData.Staff to;
  private Cookie cookie;
  private long office;

  @BeforeEach
  void members() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    cookie = cookieOf(owner);
    office = owner.office().getId();
  }

  private static long id(TestData.Staff staff) {
    return staff.membership().getId();
  }

  private static LocalDate today() {
    return TimeRules.displayDate(Instant.now());
  }

  private long number(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private long task(TestData.Staff assignee) {
    return number(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?, '전화', ?,"
            + " current_date + 2) RETURNING id",
        office,
        id(assignee));
  }

  private long contract(TestData.Staff manager) throws Exception {
    return number(
        "INSERT INTO contract (office_id, property_id, deal_type, managing_membership_id,"
            + " contract_status, seller_landlord_name, buyer_tenant_name) VALUES (?, ?, 'SALE', ?,"
            + " 'DRAFT', 'a', 'b') RETURNING id",
        office,
        createProperty(cookie, "매물", categoryIdOf("APARTMENT")),
        id(manager));
  }

  private long visit(long customer, TestData.Staff manager) {
    return number(
        "INSERT INTO visit_coordination (office_id, customer_id, manager_membership_id, status,"
            + " period_start_date, period_end_date) VALUES (?, ?, ?, 'CONFIRMED', '2027-01-01',"
            + " '2027-01-20') RETURNING id",
        office,
        customer,
        id(manager));
  }

  private String item(String type, long id) {
    String table = WorkAssignmentEvents.targetTable(type);
    return "{\"targetType\":\""
        + type
        + "\",\"targetId\":"
        + id
        + ",\"version\":"
        + number("SELECT version FROM " + table + " WHERE id = ?", id)
        + "}";
  }

  private long delegate(String... items) throws Exception {
    return delegate(null, items);
  }

  private long delegate(Long continued, String... items) throws Exception {
    String body =
        "{\"fromMembershipId\":"
            + id(from)
            + ",\"toMembershipId\":"
            + id(to)
            + ",\"mode\":\"LEAVE\","
            + (continued == null
                ? "\"returnOn\":\"" + today().plusDays(3) + "\""
                : "\"delegationId\":" + continued)
            + ",\"items\":["
            + String.join(",", items)
            + "]}";
    var response =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/work/handover/transfer", body, cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(response.get("failed").intValue()).isZero();
    return response.get("delegationId").longValue();
  }

  private void arrive(long delegation) {
    jdbcTemplate.update(
        "UPDATE work_delegation SET return_on = ?, stop_reason = NULL, next_return_at = now() -"
            + " interval '1 minute' WHERE id = ?",
        java.sql.Date.valueOf(today()),
        delegation);
  }

  private long customerManager(long customer) {
    return number("SELECT managing_membership_id FROM customer WHERE id = ?", customer);
  }

  private String column(String name, long delegation) {
    return jdbcTemplate.queryForObject(
        "SELECT " + name + "::text FROM work_delegation WHERE id = ?", String.class, delegation);
  }

  private List<String> notices(TestData.Staff staff) {
    return jdbcTemplate.queryForList(
        "SELECT message FROM notification WHERE recipient_user_id = ? ORDER BY id",
        String.class,
        staff.user().getId());
  }

  private ResultActions reassign(TestData.Staff actor, long customer, TestData.Staff next)
      throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            "/api/work/reassign",
            "{\"toMembershipId\":" + id(next) + ",\"items\":[" + item("CUSTOMER", customer) + "]}",
            cookieOf(actor)));
  }

  @Test
  void 돌려줄_날이_되면_저절로_돌아오고_방문은_남겨_대표에게_알린다() throws Exception {
    long customer = insertCustomer(office, id(from), "고객");
    long property = createProperty(cookie, "위임 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?", id(from), property);
    long task = task(from);
    long contract = contract(from);
    long visit = visit(customer, from);
    long delegation =
        delegate(
            item("CUSTOMER", customer),
            item("PROPERTY", property),
            item("TASK", task),
            item("CONTRACT", contract),
            item("VISIT", visit));
    long ownCustomer = insertCustomer(office, id(to), "기간 중에 새로 등록한 고객");
    long ownTask = task(to);

    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(to));

    arrive(delegation);
    int noticesBefore = notices(owner).size();
    job.run();
    job.run();

    assertThat(customerManager(customer)).isEqualTo(id(from));
    assertThat(number("SELECT managing_membership_id FROM property WHERE id = ?", property))
        .isEqualTo(id(from));
    assertThat(number("SELECT assignee_membership_id FROM task WHERE id = ?", task))
        .isEqualTo(id(from));
    assertThat(number("SELECT managing_membership_id FROM contract WHERE id = ?", contract))
        .isEqualTo(id(from));
    assertThat(number("SELECT manager_membership_id FROM visit_coordination WHERE id = ?", visit))
        .isEqualTo(id(to));
    assertThat(customerManager(ownCustomer)).isEqualTo(id(to));
    assertThat(number("SELECT assignee_membership_id FROM task WHERE id = ?", ownTask))
        .isEqualTo(id(to));
    assertThat(notices(from)).filteredOn(message -> message.contains("돌아왔습니다")).hasSize(1);
    assertThat(notices(to)).filteredOn(message -> message.contains("돌려줬습니다")).hasSize(1);
    assertThat(notices(owner)).hasSize(noticesBefore + 1);
    assertThat(notices(owner).getLast()).contains("방문 1건");
    mockMvc
        .perform(authedGet(DELEGATIONS, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].due").value(true))
        .andExpect(jsonPath("$.items[0].returned").value(4))
        .andExpect(jsonPath("$.items[0].remaining").value(1))
        .andExpect(jsonPath("$.items[0].stopReason").value("VISITS_LEFT"));

    mockMvc
        .perform(jsonPostAs(DELEGATIONS + "/" + delegation + "/return", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.moved").value(1))
        .andExpect(jsonPath("$.status").value("RETURNED"));
    assertThat(number("SELECT manager_membership_id FROM visit_coordination WHERE id = ?", visit))
        .isEqualTo(id(from));
  }

  @Test
  void 그_사이_다른_사람이_맡게_된_것은_그대로_두고_끝낸다() throws Exception {
    long kept = insertCustomer(office, id(from), "그대로 맡은 고객");
    long moved = insertCustomer(office, id(from), "대표가 가져간 고객");
    long again = insertCustomer(office, id(from), "다시 맡긴 고객");
    long movedVisit = visit(kept, from);
    long delegation =
        delegate(
            item("CUSTOMER", kept),
            item("CUSTOMER", moved),
            item("CUSTOMER", again),
            item("VISIT", movedVisit));
    reassign(owner, moved, owner).andExpect(status().isOk());
    reassign(owner, again, owner).andExpect(status().isOk());
    reassign(owner, again, to).andExpect(status().isOk());
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        id(owner),
        movedVisit);
    int noticesBefore = notices(owner).size();

    arrive(delegation);
    job.run();

    assertThat(customerManager(kept)).isEqualTo(id(from));
    assertThat(customerManager(moved)).isEqualTo(id(owner));
    assertThat(customerManager(again)).isEqualTo(id(to));
    assertThat(column("status", delegation)).isEqualTo("RETURNED");
    assertThat(column("returned_count", delegation)).isEqualTo("1");
    assertThat(notices(owner)).hasSize(noticesBefore);
  }

  @Test
  void 돌려받을_사람이_멈췄거나_권한이_줄었으면_돌리지_않고_대표에게_한_번_알린다() throws Exception {
    long customer = insertCustomer(office, id(from), "고객");
    long task = task(from);
    long delegation = delegate(item("CUSTOMER", customer), item("TASK", task));
    for (String change : List.of("status = 'SUSPENDED'", "role = 'DEPUTY'")) {
      jdbcTemplate.update("UPDATE office_membership SET " + change + " WHERE id = ?", id(from));
      arrive(delegation);
      int noticesBefore = notices(owner).size();

      job.run();
      job.run();

      assertThat(customerManager(customer)).as(change).isEqualTo(id(to));
      assertThat(number("SELECT assignee_membership_id FROM task WHERE id = ?", task))
          .as(change)
          .isEqualTo(id(to));
      assertThat(column("stop_reason", delegation)).isEqualTo("MEMBER_UNAVAILABLE");
      assertThat(notices(owner)).as(change).hasSize(noticesBefore + 1);
      assertThat(notices(owner).getLast()).contains("2건");
      jdbcTemplate.update(
          "UPDATE office_membership SET status = 'APPROVED', role = 'AGENT' WHERE id = ?",
          id(from));
    }

    changeDate(delegation, today()).andExpect(status().isOk());
    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(from));
    assertThat(column("status", delegation)).isEqualTo("RETURNED");
  }

  private ResultActions changeDate(long delegation, LocalDate date) throws Exception {
    return mockMvc.perform(
        jsonPatchAs(
            DELEGATIONS + "/" + delegation, "{\"returnOn\":\"" + date + "\"}", cookie, null));
  }

  @Test
  void 대표는_날짜를_앞당기고_늦추고_취소한다() throws Exception {
    long customer = insertCustomer(office, id(from), "고객");
    long delegation = delegate(item("CUSTOMER", customer));
    changeDate(delegation, today().plusDays(10))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.returnOn").value(today().plusDays(10).toString()))
        .andExpect(jsonPath("$.due").value(false));
    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(to));
    assertFieldError(changeDate(delegation, today().minusDays(1)), "returnOn", "OUT_OF_RANGE");
    mockMvc
        .perform(
            jsonPatchAs(
                DELEGATIONS + "/" + delegation,
                "{\"returnOn\":\"" + today() + "\"}",
                cookieOf(from),
                null))
        .andExpect(status().isForbidden());
    assertError(
        mockMvc.perform(
            jsonPostAs(
                DELEGATIONS + "/" + delegation + "/cancel",
                "",
                cookieOf(newStaff(OfficeMembershipRole.OWNER)))),
        ErrorCode.RESOURCE_NOT_FOUND);

    changeDate(delegation, today()).andExpect(status().isOk());
    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(from));
    assertError(changeDate(delegation, today()), ErrorCode.INVALID_TRANSITION);

    long second = delegate(item("CUSTOMER", customer));
    mockMvc
        .perform(jsonPostAs(DELEGATIONS + "/" + second + "/cancel", "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.remaining").value(0));
    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(to));
    assertError(
        mockMvc.perform(jsonPostAs(DELEGATIONS + "/" + second + "/return", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
  }

  private String[] customers(int count) {
    String[] items = new String[count];
    for (int i = 0; i < count; i++) {
      items[i] = item("CUSTOMER", insertCustomer(office, id(from), "고객 " + i));
    }
    return items;
  }

  private long returnEvents() {
    return number(
        "SELECT count(*) FROM work_assignment_event WHERE office_id = ? AND to_membership_id = ?",
        office,
        id(from));
  }

  @Test
  void 돌리다_멈추면_남은_것만_이어서_돌린다() throws Exception {
    long delegation = delegate(customers(100));
    delegate(delegation, customers(20));
    arrive(delegation);

    assertThat(returns.returnNext(office, delegation)).isTrue();
    assertThat(returnEvents()).isEqualTo(WorkDelegationReturns.BATCH);
    assertThat(column("remaining_count", delegation)).isEqualTo("70");
    assertThat(notices(from)).noneMatch(message -> message.contains("돌아왔습니다"));

    job.run();
    assertThat(returnEvents()).isEqualTo(120);
    assertThat(column("status", delegation)).isEqualTo("RETURNED");
    assertThat(column("returned_count", delegation)).isEqualTo("120");
    assertThat(notices(from)).filteredOn(message -> message.contains("돌아왔습니다")).hasSize(1);
  }

  @Test
  void 두_서버가_동시에_돌려도_한_번만_돌아온다() throws Exception {
    long delegation = delegate(customers(100));
    arrive(delegation);
    CountDownLatch start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<?>> servers = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        servers.add(
            pool.submit(
                () -> {
                  start.await();
                  job.run();
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> server : servers) {
        server.get();
      }
    }
    assertThat(returnEvents()).isEqualTo(100);
    assertThat(column("returned_count", delegation)).isEqualTo("100");
    assertThat(column("status", delegation)).isEqualTo("RETURNED");
    assertThat(notices(from)).filteredOn(message -> message.contains("돌아왔습니다")).hasSize(1);
  }

  @Test
  void 쓰기를_막은_사무소는_미루고_거듭_실패하면_멈춰_대표에게_알린다() throws Exception {
    long customer = insertCustomer(office, id(from), "고객");
    long delegation = delegate(item("CUSTOMER", customer));
    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", office);
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        office);
    arrive(delegation);
    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(to));
    assertThat(
            number(
                "SELECT count(*) FROM work_delegation WHERE id = ? AND next_return_at > now() AND"
                    + " stop_reason IS NULL",
                delegation))
        .isOne();

    jdbcTemplate.update("DELETE FROM subscription WHERE office_id = ?", office);
    int noticesBefore = notices(owner).size();
    for (int i = 0; i < WorkDelegationReturns.MAX_ATTEMPTS; i++) {
      assertThat(column("stop_reason", delegation)).isNull();
      arrive(delegation);
      returns.recordFailure(office, delegation);
    }
    assertThat(column("stop_reason", delegation)).isEqualTo("FAILED");
    assertThat(notices(owner)).hasSize(noticesBefore + 1);
    job.run();
    assertThat(customerManager(customer)).isEqualTo(id(to));
  }

  private int edit(TestData.Staff staff, long customer) throws Exception {
    return mockMvc
        .perform(
            jsonPatchAs(
                "/api/customers/" + customer,
                "{\"memo\":\"확인\"}",
                cookieOf(staff),
                (int) customerVersion(customer)))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  private int readTask(TestData.Staff staff, long task) throws Exception {
    return mockMvc
        .perform(authedGet("/api/tasks/" + task, cookieOf(staff)))
        .andReturn()
        .getResponse()
        .getStatus();
  }

  @Test
  void 위임받은_사람은_맡은_동안만_담당자만큼_보고_고치며_돌려주면_끝난다() throws Exception {
    long delegated = insertCustomer(office, id(from), "위임한 고객");
    long untouched = insertCustomer(office, id(from), "위임하지 않은 고객");
    long task = task(from);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'TASK', ?, ?, ?, now())",
        office,
        task,
        id(owner),
        id(from));
    assertThat(edit(to, delegated)).isEqualTo(403);
    assertThat(readTask(to, task)).isEqualTo(404);

    long delegation = delegate(item("CUSTOMER", delegated), item("TASK", task));
    assertThat(edit(to, delegated)).isEqualTo(200);
    assertThat(edit(to, untouched)).isEqualTo(403);
    assertThat(edit(from, delegated)).isEqualTo(403);
    assertThat(readTask(to, task)).isEqualTo(200);
    mockMvc.perform(authedGet(DELEGATIONS, cookieOf(to))).andExpect(status().isForbidden());

    arrive(delegation);
    job.run();
    assertThat(edit(to, delegated)).isEqualTo(403);
    assertThat(edit(from, delegated)).isEqualTo(200);
    assertThat(readTask(to, task)).isEqualTo(404);
    assertThat(readTask(from, task)).isEqualTo(200);
  }

  @Test
  void 중개보조원에게는_위임할_수_없다() throws Exception {
    to = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long customer = insertCustomer(office, id(from), "고객");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/work/handover/transfer",
                "{\"fromMembershipId\":"
                    + id(from)
                    + ",\"toMembershipId\":"
                    + id(to)
                    + ",\"mode\":\"LEAVE\",\"returnOn\":\""
                    + today().plusDays(3)
                    + "\",\"items\":["
                    + item("CUSTOMER", customer)
                    + "]}",
                cookie)),
        "toMembershipId",
        "NOT_ALLOWED");
    assertThat(customerManager(customer)).isEqualTo(id(from));
  }
}
