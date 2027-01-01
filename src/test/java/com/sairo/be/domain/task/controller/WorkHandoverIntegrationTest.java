package com.sairo.be.domain.task.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ErrorResponseAssertions;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import com.sairo.be.support.fixture.BillingFixtures;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class WorkHandoverIntegrationTest extends PropertyIntegrationTestBase {

  private static final String HANDOVER = "/api/offices/current/memberships/%d/work-handover";

  private long insertTask(long officeId, long assignee, String status, String source) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, status,"
            + " source_type, source_id, completed_at) VALUES (?, '전화', ?, current_date + 2, ?,"
            + " ?, CASE WHEN ? = 'MANUAL' THEN NULL ELSE 987654 END, CASE WHEN ? = 'DONE' THEN"
            + " now() ELSE NULL END) RETURNING id",
        Long.class,
        officeId,
        assignee,
        status,
        source,
        source,
        status);
  }

  private long managerOf(String table, String column, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT " + column + " FROM " + table + " WHERE id = ?", Long.class, id);
  }

  private void recordCustomerMerge(long primary, long merged, long membershipId) {
    jdbcTemplate.update(
        "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
            + " executed_by_membership_id) VALUES (?, ?, ?)",
        primary,
        merged,
        membershipId);
  }

  private long version(String table, long id) {
    return jdbcTemplate.queryForObject(
        "SELECT version FROM " + table + " WHERE id = ?", Long.class, id);
  }

  private ResultActions post(String url, String body, Cookie cookie, String key) throws Exception {
    var builder = jsonPostAs(url, body, cookie);
    if (key != null) {
      builder.header("Idempotency-Key", key);
    }
    return mockMvc.perform(builder);
  }

  private String reassignBody(long to, String type, long id, long version) {
    return "{\"toMembershipId\":"
        + to
        + ",\"items\":[{\"targetType\":\""
        + type
        + "\",\"targetId\":"
        + id
        + ",\"version\":"
        + version
        + "}]}";
  }

  private JsonNode lookup(Cookie cookie, String type, long... ids) throws Exception {
    StringBuilder joined = new StringBuilder();
    for (long id : ids) {
      joined.append(joined.length() == 0 ? "" : ",").append(id);
    }
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet("/api/work/lookup?targetType=" + type + "&ids=" + joined, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  @Test
  void 구성원_상세와_나가기_자동_인계는_병합된_고객을_제외한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long fromId = from.membership().getId();
    long primary = insertCustomer(officeId, fromId, "대표 고객");
    long merged = insertCustomer(officeId, fromId, "병합된 고객");
    recordCustomerMerge(primary, merged, owner.membership().getId());
    long mergedVersion = version("customer", merged);

    mockMvc
        .perform(authedGet("/api/memberships/" + fromId, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.assignedCounts.customers").value(1));
    post("/api/memberships/me/leave", "", cookieOf(from), null).andExpect(status().isNoContent());

    assertThat(managerOf("customer", "managing_membership_id", primary))
        .isEqualTo(owner.membership().getId());
    assertThat(managerOf("customer", "managing_membership_id", merged)).isEqualTo(fromId);
    assertThat(version("customer", merged)).isEqualTo(mergedVersion);
  }

  @Test
  void 대표가_지정한_구성원에게_진행중_고객_매물_업무를_넘기고_원래_소유자가_보인다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long customer = insertCustomer(officeId, from.membership().getId(), "김고객");
    long merged = insertCustomer(officeId, from.membership().getId(), "병합된 고객");
    recordCustomerMerge(customer, merged, owner.membership().getId());
    long mergedVersion = version("customer", merged);
    long property = createProperty(cookieOf(from), "역삼동 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?",
        from.membership().getId(),
        property);
    long task = insertTask(officeId, from.membership().getId(), "TODO", "MANUAL");
    long doneTask = insertTask(officeId, from.membership().getId(), "DONE", "MANUAL");
    long autoTask = insertTask(officeId, from.membership().getId(), "TODO", "VISIT");

    ResultActions result =
        post(
            HANDOVER.formatted(from.membership().getId()),
            "{\"toMembershipId\":" + to.membership().getId() + "}",
            cookieOf(owner),
            "handover-1");

    result
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.handedOver.CUSTOMER").value(1))
        .andExpect(jsonPath("$.handedOver.PROPERTY").value(1))
        .andExpect(jsonPath("$.handedOver.TASK").value(1));
    assertThat(managerOf("customer", "managing_membership_id", customer))
        .isEqualTo(to.membership().getId());
    assertThat(managerOf("property", "managing_membership_id", property))
        .isEqualTo(to.membership().getId());
    assertThat(managerOf("customer", "managing_membership_id", merged))
        .isEqualTo(from.membership().getId());
    assertThat(version("customer", merged)).isEqualTo(mergedVersion);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_assignment_event WHERE office_id = ?"
                    + " AND target_type = 'CUSTOMER' AND target_id = ?",
                Long.class,
                officeId,
                merged))
        .isZero();
    assertThat(managerOf("task", "assignee_membership_id", task))
        .isEqualTo(to.membership().getId());
    assertThat(managerOf("task", "assignee_membership_id", doneTask))
        .isEqualTo(from.membership().getId());
    assertThat(managerOf("task", "assignee_membership_id", autoTask))
        .isEqualTo(from.membership().getId());

    JsonNode item = lookup(cookieOf(owner), "CUSTOMER", customer).get("items").get(0);
    assertThat(item.get("assigneeMembershipId").longValue()).isEqualTo(to.membership().getId());
    assertThat(item.get("originMembershipId").longValue()).isEqualTo(from.membership().getId());
    assertThat(item.get("assignedByMembershipId").longValue())
        .isEqualTo(owner.membership().getId());
    assertThat(item.get("action").asString()).isEqualTo("HANDOVER");
  }

  @Test
  void 같은_Idempotency_Key로_다시_보내면_다시_넘기지_않고_첫_응답을_돌려준다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    insertCustomer(officeId, from.membership().getId(), "김고객");
    String url = HANDOVER.formatted(from.membership().getId());
    String body = "{\"toMembershipId\":" + to.membership().getId() + "}";

    post(url, body, cookieOf(owner), "handover-replay").andExpect(status().isOk());
    long eventsAfterFirst =
        jdbcTemplate.queryForObject("SELECT count(*) FROM work_assignment_event", Long.class);
    long late = insertCustomer(officeId, from.membership().getId(), "나중고객");
    post(url, body, cookieOf(owner), "handover-replay")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.handedOver.CUSTOMER").value(1));

    assertThat(managerOf("customer", "managing_membership_id", late))
        .isEqualTo(from.membership().getId());
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM work_assignment_event", Long.class))
        .isEqualTo(eventsAfterFirst);
  }

  @Test
  void 대표가_아니거나_중개보조원에게나_다른_사무소_구성원에게는_넘길_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    TestData.Staff stranger = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long customer = insertCustomer(officeId, from.membership().getId(), "김고객");
    String url = HANDOVER.formatted(from.membership().getId());
    String toBody = "{\"toMembershipId\":" + to.membership().getId() + "}";

    ErrorResponseAssertions.assertError(
        post(url, toBody, cookieOf(from), "agent-try"), ErrorCode.FORBIDDEN);
    ErrorResponseAssertions.assertFieldError(
        post(
            url,
            "{\"toMembershipId\":" + deputy.membership().getId() + "}",
            cookieOf(owner),
            "to-deputy"),
        "toMembershipId",
        "NOT_ALLOWED");
    ErrorResponseAssertions.assertError(
        post(
            url,
            "{\"toMembershipId\":" + stranger.membership().getId() + "}",
            cookieOf(owner),
            "to-stranger"),
        ErrorCode.RESOURCE_NOT_FOUND);
    ErrorResponseAssertions.assertError(
        post(HANDOVER.formatted(from.membership().getId()), toBody, cookieOf(stranger), "idor"),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(managerOf("customer", "managing_membership_id", customer))
        .isEqualTo(from.membership().getId());
  }

  @Test
  void 정지된_구성원에게는_넘길_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff to = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    jdbcTemplate.update(
        "UPDATE office_membership SET status = 'SUSPENDED' WHERE id = ?", to.membership().getId());

    ErrorResponseAssertions.assertFieldError(
        post(
            HANDOVER.formatted(from.membership().getId()),
            "{\"toMembershipId\":" + to.membership().getId() + "}",
            cookieOf(owner),
            "to-suspended"),
        "toMembershipId",
        "NOT_ALLOWED");
  }

  @Test
  void 대표는_구성원별_진행중_업무_현황을_본다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long agentId = agent.membership().getId();
    long primary = insertCustomer(officeId, agentId, "고객1");
    insertCustomer(officeId, agentId, "고객2");
    long merged = insertCustomer(officeId, agentId, "병합된 고객");
    recordCustomerMerge(primary, merged, owner.membership().getId());
    long archived = insertCustomer(officeId, agentId, "보관고객");
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    insertTask(officeId, agentId, "TODO", "MANUAL");
    insertTask(officeId, agentId, "DONE", "MANUAL");
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, status) VALUES (?,"
            + " '지난일', ?, current_date - 3, 'TODO')",
        officeId,
        agentId);

    JsonNode body =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/offices/current/work-status", cookieOf(owner)))
                .andExpect(status().isOk())
                .andReturn());

    JsonNode row = null;
    for (JsonNode member : body.get("members")) {
      if (member.get("membershipId").longValue() == agentId) {
        row = member;
      }
    }
    assertThat(row).isNotNull();
    assertThat(row.get("customers").intValue()).isEqualTo(2);
    assertThat(row.get("tasksTodo").intValue()).isEqualTo(2);
    assertThat(row.get("tasksOverdue").intValue()).isEqualTo(1);
    ErrorResponseAssertions.assertError(
        mockMvc.perform(authedGet("/api/offices/current/work-status", cookieOf(agent))),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 일괄_재배정은_버전이_맞아야_하고_회수하면_이전_담당자에게_돌아간다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff a = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff b = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long customer = insertCustomer(officeId, a.membership().getId(), "김고객");
    long task = insertTask(officeId, a.membership().getId(), "TODO", "MANUAL");
    long customerVersion = version("customer", customer);

    ErrorResponseAssertions.assertError(
        post(
            "/api/work/reassign",
            reassignBody(b.membership().getId(), "CUSTOMER", customer, customerVersion + 5),
            cookieOf(owner),
            "stale"),
        ErrorCode.VERSION_CONFLICT);
    assertThat(managerOf("customer", "managing_membership_id", customer))
        .isEqualTo(a.membership().getId());

    String both =
        "{\"toMembershipId\":"
            + b.membership().getId()
            + ",\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
            + customer
            + ",\"version\":"
            + customerVersion
            + "},{\"targetType\":\"TASK\",\"targetId\":"
            + task
            + ",\"version\":"
            + version("task", task)
            + "}]}";
    post("/api/work/reassign", both, cookieOf(owner), "reassign-1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(2));
    assertThat(managerOf("customer", "managing_membership_id", customer))
        .isEqualTo(b.membership().getId());
    post("/api/work/reassign", both, cookieOf(owner), "reassign-1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.changed").value(2));
    assertThat(version("customer", customer)).isEqualTo(customerVersion + 1);

    JsonNode item = lookup(cookieOf(owner), "CUSTOMER", customer).get("items").get(0);
    assertThat(item.get("assignedByMembershipId").longValue())
        .isEqualTo(owner.membership().getId());
    String recall =
        "{\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
            + customer
            + ",\"version\":"
            + version("customer", customer)
            + "}]}";
    post("/api/work/recall", recall, cookieOf(b), "recall-by-recipient")
        .andExpect(status().isForbidden());
    post("/api/work/recall", recall, cookieOf(owner), "recall-1")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].assigneeMembershipId").value(a.membership().getId()));
    assertThat(managerOf("customer", "managing_membership_id", customer))
        .isEqualTo(a.membership().getId());
  }

  @Test
  void 중개보조원에게는_고객을_배정할_수_없고_다른_사무소_대상은_찾을_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    TestData.Staff stranger = newStaff(OfficeMembershipRole.OWNER);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "김고객");

    ErrorResponseAssertions.assertFieldError(
        post(
            "/api/work/reassign",
            reassignBody(
                deputy.membership().getId(), "CUSTOMER", customer, version("customer", customer)),
            cookieOf(owner),
            "to-deputy"),
        "toMembershipId",
        "NOT_ALLOWED");
    ErrorResponseAssertions.assertError(
        post(
            "/api/work/reassign",
            reassignBody(
                stranger.membership().getId(), "CUSTOMER", customer, version("customer", customer)),
            cookieOf(stranger),
            "idor"),
        ErrorCode.RESOURCE_NOT_FOUND);
    ErrorResponseAssertions.assertError(
        post(
            "/api/work/reassign",
            reassignBody(owner.membership().getId(), "CUSTOMER", customer, 0),
            cookieOf(deputy),
            "deputy-caller"),
        ErrorCode.FORBIDDEN);
  }

  @Test
  void 구성원_상세의_직접_만든_업무_건수는_인계_미리보기와_같고_상한에서_끊긴다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff from = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long fromId = from.membership().getId();
    insertTask(officeId, fromId, "TODO", "MANUAL");
    insertTask(officeId, fromId, "TODO", "MANUAL");
    insertTask(officeId, fromId, "DONE", "MANUAL");
    insertTask(officeId, fromId, "TODO", "VISIT");
    insertTask(officeId, owner.membership().getId(), "TODO", "MANUAL");

    mockMvc
        .perform(authedGet("/api/memberships/" + fromId, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.assignedCounts.tasks").value(3))
        .andExpect(jsonPath("$.assignedCounts.manualTasks").value(2))
        .andExpect(jsonPath("$.assignedCounts.manualTasksCapped").value(false));
    mockMvc
        .perform(
            authedGet("/api/work/handover/preview?fromMembershipId=" + fromId, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.kinds[2].targetType").value("TASK"))
        .andExpect(jsonPath("$.kinds[2].count").value(2));

    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) SELECT ?, '전화',"
            + " ?, current_date FROM generate_series(1, 999)",
        officeId,
        fromId);
    mockMvc
        .perform(authedGet("/api/memberships/" + fromId, cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.assignedCounts.manualTasks").value(1000))
        .andExpect(jsonPath("$.assignedCounts.manualTasksCapped").value(true));
  }

  @Test
  void 재배정이_409면_막힌_항목의_종류와_번호를_모두_알리고_아무것도_바꾸지_않는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff b = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long ownerId = owner.membership().getId();
    long task = insertTask(officeId, ownerId, "TODO", "MANUAL");
    long stale = insertCustomer(officeId, ownerId, "비공개 이름");
    long archived = insertCustomer(officeId, ownerId, "보관 이름");
    long archivedVersion = version("customer", archived);
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);
    String items =
        "{\"toMembershipId\":%d,\"items\":[{\"targetType\":\"TASK\",\"targetId\":%d,\"version\":%d},"
            + "{\"targetType\":\"CUSTOMER\",\"targetId\":%d,\"version\":%d},"
            + "{\"targetType\":\"CUSTOMER\",\"targetId\":%d,\"version\":%d}]}";

    JsonNode refused =
        AuthFlowSupport.json(
            post(
                    "/api/work/reassign",
                    items.formatted(
                        b.membership().getId(),
                        task,
                        version("task", task),
                        stale,
                        version("customer", stale) + 5,
                        archived,
                        archivedVersion),
                    cookieOf(owner),
                    "conflicts")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"))
                .andExpect(jsonPath("$.currentVersion").value(version("customer", stale)))
                .andExpect(jsonPath("$.conflicts.length()").value(2))
                .andExpect(jsonPath("$.conflicts[0].targetType").value("CUSTOMER"))
                .andExpect(jsonPath("$.conflicts[0].targetId").value(stale))
                .andExpect(jsonPath("$.conflicts[0].code").value("VERSION_CONFLICT"))
                .andExpect(jsonPath("$.conflicts[1].targetId").value(archived))
                .andExpect(jsonPath("$.conflicts[1].code").value("CUSTOMER_ARCHIVED"))
                .andExpect(jsonPath("$.hiddenConflictCount").value(0))
                .andReturn());

    assertThat(refused.toString()).doesNotContain("이름", "전화");
    assertThat(managerOf("task", "assignee_membership_id", task)).isEqualTo(ownerId);
  }

  @Test
  void 재배정할_권한이_없는_항목의_충돌은_번호_없이_건수로만_알린다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff caller = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long own = insertCustomer(officeId, caller.membership().getId(), "내 고객");
    long hidden = insertCustomer(officeId, owner.membership().getId(), "남의 고객");

    post(
            "/api/work/reassign",
            "{\"toMembershipId\":%d,\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":%d,\"version\":%d},{\"targetType\":\"CUSTOMER\",\"targetId\":%d,\"version\":%d}]}"
                .formatted(
                    owner.membership().getId(),
                    own,
                    version("customer", own) + 5,
                    hidden,
                    version("customer", hidden) + 5),
            cookieOf(caller),
            null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.conflicts.length()").value(1))
        .andExpect(jsonPath("$.conflicts[0].targetId").value(own))
        .andExpect(jsonPath("$.hiddenConflictCount").value(1));
  }

  @Test
  void 공유한_업무의_담당_이력은_참여하지_않은_직원에게_없는_업무로_답한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long task = insertTask(owner.office().getId(), owner.membership().getId(), "TODO", "MANUAL");
    String history = "/api/work/history?targetType=TASK&targetId=" + task;
    mockMvc.perform(authedGet(history, cookieOf(outsider))).andExpect(status().isOk());
    putShares(
            "/api/work/shares/TASK/" + task,
            cookieOf(owner),
            List.of(),
            List.of(participant.membership().getId()))
        .andExpect(status().isOk());

    mockMvc.perform(authedGet(history, cookieOf(outsider))).andExpect(status().isNotFound());
    mockMvc.perform(authedGet(history, cookieOf(participant))).andExpect(status().isOk());
    mockMvc.perform(authedGet(history, cookieOf(owner))).andExpect(status().isOk());
  }

  @Test
  void 자동_생성_업무와_보관_고객은_재배정할_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff b = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long auto = insertTask(officeId, owner.membership().getId(), "TODO", "VISIT");
    long archived = insertCustomer(officeId, owner.membership().getId(), "보관");
    jdbcTemplate.update("UPDATE customer SET deleted_at = now() WHERE id = ?", archived);

    ErrorResponseAssertions.assertError(
        post(
            "/api/work/reassign",
            reassignBody(b.membership().getId(), "TASK", auto, version("task", auto)),
            cookieOf(owner),
            "auto"),
        ErrorCode.AUTO_TASK_IMMUTABLE);
    ErrorResponseAssertions.assertError(
        post(
            "/api/work/reassign",
            reassignBody(
                b.membership().getId(), "CUSTOMER", archived, version("customer", archived)),
            cookieOf(owner),
            "archived"),
        ErrorCode.CUSTOMER_ARCHIVED);
  }

  @Test
  void 공유_업무는_참여자가_맡고_이미_맡았으면_다시_맡을_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff a = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    String body =
        "{\"title\":\"계약서 준비\",\"dueDate\":\""
            + java.time.LocalDate.now().plusDays(3)
            + "\",\"participantMembershipIds\":["
            + a.membership().getId()
            + "]}";

    JsonNode created =
        AuthFlowSupport.json(
            post("/api/tasks/shared", body, cookieOf(owner), "shared-1")
                .andExpect(status().isCreated())
                .andReturn());
    long taskId = created.get("task").get("taskId").longValue();
    assertThat(created.get("participantMembershipIds")).hasSize(2);
    long createdTasks = jdbcTemplate.queryForObject("SELECT count(*) FROM task", Long.class);
    post("/api/tasks/shared", body, cookieOf(owner), "shared-1").andExpect(status().isCreated());
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM task", Long.class))
        .isEqualTo(createdTasks);

    long version = version("task", taskId);
    ErrorResponseAssertions.assertError(
        mockMvc.perform(claim(taskId, version, cookieOf(outsider), "claim-out")),
        ErrorCode.FORBIDDEN);
    mockMvc
        .perform(claim(taskId, version, cookieOf(a), "claim-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].assigneeMembershipId").value(a.membership().getId()));
    ErrorResponseAssertions.assertError(
        mockMvc.perform(claim(taskId, version + 1, cookieOf(owner), "claim-again")),
        ErrorCode.INVALID_TRANSITION);
    ErrorResponseAssertions.assertError(
        mockMvc.perform(claim(taskId, version, cookieOf(owner), "claim-stale")),
        ErrorCode.VERSION_CONFLICT);

    JsonNode list =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/tasks?view=SHARED", cookieOf(owner)))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(list.get("items")).hasSize(1);
    assertThat(list.get("items").get(0).get("scope").asString()).isEqualTo("SHARED");
    assertThat(list.get("items").get(0).get("claimed").booleanValue()).isTrue();

    String recall = "{\"items\":[{\"targetType\":\"TASK\",\"targetId\":%d,\"version\":%d}]}";
    post("/api/work/recall", recall.formatted(taskId, version + 1), cookieOf(a), "release-a")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].assigneeMembershipId").value(owner.membership().getId()));
    mockMvc
        .perform(claim(taskId, version + 2, cookieOf(owner), "claim-creator"))
        .andExpect(status().isOk());
    post(
            "/api/work/recall",
            recall.formatted(taskId, version + 3),
            cookieOf(owner),
            "release-creator")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].assigneeMembershipId").value(owner.membership().getId()));
    mockMvc
        .perform(claim(taskId, version + 4, cookieOf(a), "reclaim-a"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].assigneeMembershipId").value(a.membership().getId()));
  }

  private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder claim(
      long taskId, long version, Cookie cookie, String key) {
    return withSession(
        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                "/api/tasks/" + taskId + "/claim")
            .header("If-Match", String.valueOf(version))
            .header("Idempotency-Key", key),
        cookie);
  }

  private ResultActions putShares(
      String url, Cookie cookie, List<Long> expected, List<Long> desired) throws Exception {
    String body = "{\"expectedMembershipIds\":" + expected + ",\"membershipIds\":" + desired + "}";
    return mockMvc.perform(jsonPutAs(url, body, cookie, null));
  }

  @Test
  void 고객과_매물은_미지정_직원이_직접_공유받거나_재배정할_수_없고_공유_해제_직후_수정이_막힌다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff manager = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff shared = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie editor = cookieOf(shared);
    Cookie managerCookie = cookieOf(manager);
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long sharedId = shared.membership().getId();
    long managerId = manager.membership().getId();
    long customer = insertCustomer(owner.office().getId(), managerId, "합성 고객");
    long property = createProperty(managerCookie, "합성 매물", categoryIdOf("APARTMENT"));
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ? WHERE id = ?", managerId, property);

    for (String type : List.of("CUSTOMER", "PROPERTY")) {
      boolean isCustomer = "CUSTOMER".equals(type);
      long id = isCustomer ? customer : property;
      long current = version(isCustomer ? "customer" : "property", id);
      String url = (isCustomer ? "/api/customers/" : "/api/properties/") + id;
      String shares = "/api/work/shares/" + type + "/" + id;
      String edits = "/api/work/edits/" + type + "/" + id;
      String body = "{\"memo\":\"수정 내용 원문\"}";

      putShares(shares, editor, List.of(), List.of(sharedId)).andExpect(status().isForbidden());
      post("/api/work/reassign", reassignBody(sharedId, type, id, current), editor, null)
          .andExpect(status().isForbidden());
      mockMvc.perform(jsonPatchAs(url, body, editor, current)).andExpect(status().isForbidden());
      putShares(shares, managerCookie, List.of(), List.of(sharedId)).andExpect(status().isOk());
      mockMvc
          .perform(jsonPatchAs(url, "{\"managingMembershipId\":" + sharedId + "}", editor, current))
          .andExpect(status().isForbidden());
      mockMvc.perform(deleteAs(url, editor)).andExpect(status().isForbidden());
      mockMvc.perform(jsonPatchAs(url, body, editor, current)).andExpect(status().isOk());
      ErrorResponseAssertions.assertError(
          mockMvc.perform(jsonPatchAs(url, body, managerCookie, current)),
          ErrorCode.VERSION_CONFLICT);
      mockMvc
          .perform(jsonPatchAs(url, body, managerCookie, current + 1))
          .andExpect(status().isOk());
      String result =
          mockMvc
              .perform(authedGet(edits, boss))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.totalElements").value(1))
              .andExpect(jsonPath("$.items[0].version").value(current + 1))
              .andExpect(jsonPath("$.items[0].actorMembershipId").value(sharedId))
              .andExpect(jsonPath("$.items[0].editedAt").isNotEmpty())
              .andExpect(jsonPath("$.items[0].changedFields[0]").value("memo"))
              .andReturn()
              .getResponse()
              .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
      assertThat(result).doesNotContain("수정 내용 원문");
      mockMvc.perform(authedGet(edits, editor)).andExpect(status().isForbidden());
      mockMvc.perform(authedGet(edits, other)).andExpect(status().isNotFound());
      putShares(shares, boss, List.of(sharedId), List.of()).andExpect(status().isOk());
      mockMvc
          .perform(jsonPatchAs(url, body, editor, current + 1))
          .andExpect(status().isForbidden());
      mockMvc
          .perform(jsonPatchAs(url, "{\"memo\":null}", boss, current + 1))
          .andExpect(status().isOk());
      mockMvc
          .perform(authedGet(edits, boss))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.totalElements").value(2))
          .andExpect(jsonPath("$.items[0].actorMembershipId").value(owner.membership().getId()));
    }
  }

  @Test
  void 소속_정지는_공동담당을_이력과_함께_거두고_정지_해제는_권한을_되살리지_않는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    long agentId = agent.membership().getId();
    long ownerId = owner.membership().getId();
    long office = owner.office().getId();
    long customer = insertCustomer(office, ownerId, "합성 고객");
    long task = insertTask(office, ownerId, "TODO", "MANUAL");
    long property = createProperty(boss, "합성 매물", categoryIdOf("APARTMENT"));
    for (String target : List.of("CUSTOMER/" + customer, "TASK/" + task, "PROPERTY/" + property)) {
      putShares("/api/work/shares/" + target, boss, List.of(), List.of(agentId, ownerId))
          .andExpect(status().isOk());
    }
    long version = version("office_membership", agentId);
    String membership = "/api/memberships/" + agentId;
    String reason = "{\"reason\":\"시험\"}";
    ErrorResponseAssertions.assertError(
        mockMvc.perform(
            jsonPostAs(membership + "/suspend", reason, boss).header("If-Match", version + 1)),
        ErrorCode.VERSION_CONFLICT);
    mockMvc
        .perform(jsonPostAs(membership + "/suspend", reason, boss).header("If-Match", version))
        .andExpect(status().isOk());
    post(membership + "/reinstate", "", boss, null).andExpect(status().isOk());
    List<Long> remaining =
        jdbcTemplate.queryForList(
            "SELECT membership_id FROM work_share WHERE office_id = ?", Long.class, office);
    assertThat(remaining).containsExactly(ownerId, ownerId, ownerId);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT target_type FROM work_assignment_event WHERE office_id = ? AND action ="
                    + " 'UNSHARE' AND actor_membership_id = ? AND to_membership_id = ?",
                String.class,
                office,
                ownerId,
                agentId))
        .containsExactlyInAnyOrder("CUSTOMER", "PROPERTY", "TASK");
  }

  @Test
  void 구성원_업무현황은_타사와_내부_시험_사무소를_포함하지_않는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    insertCustomer(other.office().getId(), other.membership().getId(), "다른 사무소");
    Cookie boss = cookieOf(owner);
    String url = "/api/offices/current/work-status";
    mockMvc
        .perform(authedGet(url, boss))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.members.length()").value(1))
        .andExpect(jsonPath("$.members[0].membershipId").value(owner.membership().getId()))
        .andExpect(jsonPath("$.members[0].customers").value(0));
    jdbcTemplate.update(
        "INSERT INTO billing_internal_test_office_event (office_id, action, operator_id, reason)"
            + " VALUES (?, 'CLASSIFY', ?, '시험')",
        owner.office().getId(),
        new BillingFixtures(jdbcTemplate).creatorOperator());
    mockMvc
        .perform(authedGet(url, boss))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.members").isEmpty());
  }

  @Test
  void 공동_담당_교체는_조회한_목록이_바뀌면_다른_화면의_변경을_보존한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long a = owner.membership().getId();
    long b = agent.membership().getId();
    long c = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    long customer = insertCustomer(owner.office().getId(), a, "공동고객");
    String url = "/api/work/shares/CUSTOMER/" + customer;
    Cookie first = cookieOf(owner);
    Cookie second = cookieOf(agent);
    ErrorResponseAssertions.assertFieldError(
        mockMvc.perform(jsonPutAs(url, "{\"membershipIds\":[]}", first, null)),
        "expectedMembershipIds",
        "REQUIRED");
    putShares(url, first, List.of(), List.of(a)).andExpect(status().isOk());
    for (Cookie reader : List.of(first, second)) {
      JsonNode snapshot =
          lookup(reader, "CUSTOMER", customer).get("items").get(0).get("sharedMembers");
      assertThat(snapshot).hasSize(1);
      assertThat(snapshot.get(0).get("membershipId").longValue()).isEqualTo(a);
    }

    putShares(url, first, List.of(a), List.of(a, b)).andExpect(status().isOk());
    ErrorResponseAssertions.assertError(
        putShares(url, second, List.of(a), List.of(a, c)), ErrorCode.VERSION_CONFLICT);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM work_assignment_event WHERE target_type = 'CUSTOMER'"
                    + " AND target_id = ? AND action IN ('SHARE', 'UNSHARE')",
                Long.class,
                customer))
        .isEqualTo(2L);
    putShares(url, second, List.of(a, b), List.of(b)).andExpect(status().isForbidden());
    putShares(url, second, List.of(b, a), List.of(a, b, c))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.addedMembershipIds[0]").value(c))
        .andExpect(jsonPath("$.removedMembershipIds").isEmpty());
  }

  @Test
  void 공동_담당은_승인된_대표와_중개사만_지정하고_고객_목록을_거른다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff a = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long officeId = owner.office().getId();
    long customer = insertCustomer(officeId, owner.membership().getId(), "공동고객");
    insertCustomer(officeId, owner.membership().getId(), "혼자고객");
    String url = "/api/work/shares/CUSTOMER/" + customer;

    ErrorResponseAssertions.assertFieldError(
        putShares(url, cookieOf(owner), List.of(), List.of(deputy.membership().getId())),
        "membershipIds",
        "NOT_ALLOWED");
    putShares(url, cookieOf(owner), List.of(), List.of(a.membership().getId()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.addedMembershipIds[0]").value(a.membership().getId()));

    JsonNode shared =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet(
                        "/api/work/customers?sharedWithMembershipId=" + a.membership().getId(),
                        cookieOf(owner)))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(shared.get("items")).hasSize(1);
    assertThat(shared.get("items").get(0).get("name").asString()).isEqualTo("공동고객");
    JsonNode managed =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    authedGet(
                        "/api/work/customers?managingMembershipId=" + owner.membership().getId(),
                        cookieOf(a)))
                .andReturn());
    assertThat(managed.get("items")).hasSize(2);
    assertThat(
            lookup(cookieOf(owner), "CUSTOMER", customer)
                .get("items")
                .get(0)
                .get("shared")
                .booleanValue())
        .isTrue();

    putShares(url, cookieOf(owner), List.of(a.membership().getId()), List.of())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.removedMembershipIds[0]").value(a.membership().getId()));
    TestData.Staff stranger = newStaff(OfficeMembershipRole.OWNER);
    ErrorResponseAssertions.assertError(
        putShares(url, cookieOf(stranger), List.of(), List.of()), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 업무_목록은_개인_배정_공유로_구분되고_기존_응답_필드는_그대로다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff a = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    long mine = insertTask(officeId, a.membership().getId(), "TODO", "MANUAL");
    long given = insertTask(officeId, owner.membership().getId(), "TODO", "MANUAL");
    post(
            "/api/work/reassign",
            reassignBody(a.membership().getId(), "TASK", given, version("task", given)),
            cookieOf(owner),
            "assign-task")
        .andExpect(status().isOk());

    List<Long> assigned = idsOf("/api/tasks?view=ASSIGNED", cookieOf(a));
    List<Long> personal = idsOf("/api/tasks?view=PERSONAL", cookieOf(a));

    assertThat(assigned).containsExactly(given);
    assertThat(personal).containsExactly(mine);
    mockMvc
        .perform(authedGet("/api/tasks?view=BAD", cookieOf(a)))
        .andExpect(status().isBadRequest());
    JsonNode all =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/tasks", cookieOf(a)))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(all.get("items").get(0).has("taskId")).isTrue();
  }

  private List<Long> idsOf(String url, Cookie cookie) throws Exception {
    JsonNode body =
        AuthFlowSupport.json(
            mockMvc.perform(authedGet(url, cookie)).andExpect(status().isOk()).andReturn());
    List<Long> ids = new java.util.ArrayList<>();
    body.get("items").forEach(item -> ids.add(item.get("taskId").longValue()));
    return ids;
  }

  @Test
  void 고객_목록_이름_검색은_부분_일치이고_와일드카드는_글자이며_다른_조건과_함께_걸린다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff other = newStaff(OfficeMembershipRole.OWNER);
    long officeId = owner.office().getId();
    long ownerId = owner.membership().getId();
    insertCustomer(officeId, ownerId, "Kim Minsu");
    insertCustomer(officeId, ownerId, "100%할인");
    insertCustomer(officeId, ownerId, "a_b");
    insertCustomer(officeId, ownerId, "axb");
    long phoneOnly = insertCustomer(officeId, ownerId, "박영희");
    jdbcTemplate.update("UPDATE customer SET phone = '010-9999-8888' WHERE id = ?", phoneOnly);
    insertCustomer(other.office().getId(), other.membership().getId(), "Kim Other");
    Cookie cookie = cookieOf(owner);

    assertThat(customerNames("q=kIM", cookie)).containsExactly("Kim Minsu");
    assertThat(customerNames("q=%", cookie)).containsExactly("100%할인");
    assertThat(customerNames("q=a_b", cookie)).containsExactly("a_b");
    assertThat(customerNames("q=9999", cookie)).isEmpty();
    assertThat(customerNames("q=  ", cookie)).hasSize(5);
    assertThat(customerNames("q=kim&managingMembershipId=" + ownerId, cookie))
        .containsExactly("Kim Minsu");
    assertThat(customerNames("q=kim&managingMembershipId=999999999", cookie)).isEmpty();
    JsonNode page =
        AuthFlowSupport.json(
            mockMvc.perform(authedGet("/api/work/customers?q=kim", cookie)).andReturn());
    assertThat(page.get("totalElements").longValue()).isEqualTo(1);
    mockMvc
        .perform(authedGet("/api/work/customers?q=" + "가".repeat(101), cookie))
        .andExpect(status().isBadRequest());
    assertThat(customerNames("q=" + "가".repeat(100), cookie)).isEmpty();
  }

  private List<String> customerNames(String query, Cookie cookie) throws Exception {
    JsonNode body =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/work/customers?" + query, cookie))
                .andExpect(status().isOk())
                .andReturn());
    List<String> names = new java.util.ArrayList<>();
    body.get("items").forEach(item -> names.add(item.get("name").asString()));
    return names;
  }

  @Test
  void 중개보조원은_조회_API를_쓸_수_없고_자기_업무_목록에서도_배정자와_원소유자를_볼_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long officeId = owner.office().getId();
    long task = insertTask(officeId, owner.membership().getId(), "TODO", "MANUAL");
    post(
            "/api/work/reassign",
            reassignBody(deputy.membership().getId(), "TASK", task, version("task", task)),
            cookieOf(owner),
            "to-deputy-task")
        .andExpect(status().isOk());

    ErrorResponseAssertions.assertError(
        mockMvc.perform(
            authedGet("/api/work/lookup?targetType=TASK&ids=" + task, cookieOf(deputy))),
        ErrorCode.FORBIDDEN);
    ErrorResponseAssertions.assertError(
        mockMvc.perform(authedGet("/api/work/customers", cookieOf(deputy))), ErrorCode.FORBIDDEN);
    JsonNode item =
        AuthFlowSupport.json(
                mockMvc
                    .perform(authedGet("/api/tasks", cookieOf(deputy)))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("items")
            .get(0);
    assertThat(item.get("assignedByMembershipId").isNull()).isTrue();
    assertThat(item.get("assignedByName").isNull()).isTrue();
    assertThat(item.get("originMembershipId").isNull()).isTrue();
    assertThat(item.get("scope").asString()).isEqualTo("ASSIGNED");
  }

  @Test
  void 일괄_재배정과_업무_수정_지정_인계가_동시에_와도_교착없이_끝난다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff a = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long officeId = owner.office().getId();
    Cookie cookie = cookieOf(owner);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(3);
    try {
      for (int round = 0; round < 8; round++) {
        long customer = insertCustomer(officeId, owner.membership().getId(), "동시고객" + round);
        long task = insertTask(officeId, owner.membership().getId(), "TODO", "MANUAL");
        long customerVersion = version("customer", customer);
        long taskVersion = version("task", task);
        String bulk =
            "{\"toMembershipId\":"
                + a.membership().getId()
                + ",\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
                + customer
                + ",\"version\":"
                + customerVersion
                + "},{\"targetType\":\"TASK\",\"targetId\":"
                + task
                + ",\"version\":"
                + taskVersion
                + "}]}";
        String patch = "{\"relatedCustomerId\":" + customer + "}";
        int r = round;
        var f1 =
            pool.submit(
                () ->
                    mockMvc
                        .perform(
                            jsonPostAs("/api/work/reassign", bulk, cookie)
                                .header("Idempotency-Key", "cc-bulk-" + r))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        var f2 =
            pool.submit(
                () ->
                    mockMvc
                        .perform(jsonPatchAs("/api/tasks/" + task, patch, cookie, taskVersion))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        var f3 =
            pool.submit(
                () ->
                    mockMvc
                        .perform(
                            jsonPostAs(
                                    HANDOVER.formatted(owner.membership().getId()),
                                    "{\"toMembershipId\":" + a.membership().getId() + "}",
                                    cookie)
                                .header("Idempotency-Key", "cc-hand-" + r))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        for (var future : List.of(f1, f2, f3)) {
          int code = future.get(30, java.util.concurrent.TimeUnit.SECONDS);
          assertThat(code).isLessThan(500);
        }
        assertThat(managerOf("task", "assignee_membership_id", task)).isNotNull();
      }
    } finally {
      pool.shutdownNow();
    }
  }
}
