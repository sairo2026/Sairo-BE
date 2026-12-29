package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.StubNotificationChannelSender;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitOutcomeTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@IntegrationTest
class HomeTaskNotificationIntegrationTest extends VisitOutcomeTestBase {

  @Autowired private StubNotificationChannelSender channelSender;

  @BeforeEach
  void clearDeliveries() {
    channelSender.clear();
  }

  private static String taskBody(long assignee, String title, LocalDate due) {
    return "{\"title\":\""
        + title
        + "\",\"assigneeMembershipId\":"
        + assignee
        + ",\"dueDate\":\""
        + due
        + "\"}";
  }

  private JsonNode createTask(Cookie cookie, long assignee, String title, LocalDate due)
      throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/tasks", taskBody(assignee, title, due), cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private long insertNotification(Long officeId, long userId, String type, String target, Long id) {
    Long notificationId =
        jdbcTemplate.queryForObject(
            "INSERT INTO notification (office_id, recipient_user_id, notification_type, message,"
                + " target_type, target_id) VALUES (?, ?, ?, '알림', ?, ?) RETURNING id",
            Long.class,
            officeId,
            userId,
            type,
            target,
            id);
    return notificationId == null ? -1 : notificationId;
  }

  private long visitTaskOf(long itemId) {
    return count("SELECT id FROM task WHERE source_type = 'VISIT' AND source_id = ?", itemId);
  }

  private String taskColumn(String column, long taskId) {
    return jdbcTemplate.queryForObject(
        "SELECT " + column + "::text FROM task WHERE id = ?", String.class, taskId);
  }

  private long taskVersion(long taskId) {
    return Long.parseLong(taskColumn("version", taskId));
  }

  private Map<String, Function<Cookie, MockHttpServletRequestBuilder>> endpoints(
      long taskId, long notificationId) {
    Map<String, Function<Cookie, MockHttpServletRequestBuilder>> map = new LinkedHashMap<>();
    map.put("GET /api/home", c -> authedGet("/api/home", c));
    map.put("GET /api/tasks", c -> authedGet("/api/tasks", c));
    map.put("GET /api/tasks/{id}", c -> authedGet("/api/tasks/" + taskId, c));
    map.put("POST /api/tasks", c -> jsonPostAs("/api/tasks", taskBody(1, "업무", today()), c));
    map.put(
        "PATCH /api/tasks/{id}",
        c -> jsonPatchAs("/api/tasks/" + taskId, "{\"memo\":\"메모\"}", c, 1));
    map.put("DELETE /api/tasks/{id}", c -> deleteAs("/api/tasks/" + taskId, c));
    map.put("GET /api/notifications", c -> authedGet("/api/notifications", c));
    map.put(
        "POST /api/notifications/{id}/read",
        c -> jsonPostAs("/api/notifications/" + notificationId + "/read", "", c));
    return map;
  }

  @Test
  void 로그인이_없으면_401이고_소속이_없으면_403이다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    long taskId =
        createTask(cookieOf(owner), owner.membership().getId(), "업무", today())
            .get("taskId")
            .longValue();
    long notificationId =
        insertNotification(owner.office().getId(), owner.user().getId(), "NOTICE", "NONE", null);
    Cookie plain = kakaoSessionFor(saveEmailUser("home-plain@example.com", "010-3434-5656"));
    for (var entry : endpoints(taskId, notificationId).entrySet()) {
      assertError(mockMvc.perform(entry.getValue().apply(null)), ErrorCode.UNAUTHENTICATED);
      assertError(mockMvc.perform(entry.getValue().apply(plain)), ErrorCode.FORBIDDEN);
    }
  }

  @Test
  void 다른_사무소의_업무와_다른_사람의_알림은_404다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    long taskId =
        createTask(cookieOf(owner), owner.membership().getId(), "업무", today())
            .get("taskId")
            .longValue();
    long notificationId =
        insertNotification(owner.office().getId(), owner.user().getId(), "NOTICE", "NONE", null);
    Cookie other = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    assertError(
        mockMvc.perform(jsonPatchAs("/api/tasks/" + taskId, "{\"memo\":\"메모\"}", other, 1)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(deleteAs("/api/tasks/" + taskId, other)), ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs("/api/notifications/" + notificationId + "/read", "", other)),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc
        .perform(authedGet("/api/tasks", other))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(authedGet("/api/notifications", other))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 수동_업무를_만들고_목록에서_보고_수정하고_지운다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "김고객");
    String body =
        "{\"title\":\"계약서 준비\",\"assigneeMembershipId\":"
            + agent.membership().getId()
            + ",\"dueDate\":\""
            + today()
            + "\",\"dueTime\":\"10:30\",\"relatedCustomerId\":"
            + customer
            + ",\"memo\":\"서류 확인\"}";

    JsonNode created =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/tasks", body, cookie))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.officeId").value(owner.office().getId()))
                .andExpect(jsonPath("$.status").value("TODO"))
                .andExpect(jsonPath("$.sourceType").value("MANUAL"))
                .andExpect(jsonPath("$.sourceId").isEmpty())
                .andExpect(jsonPath("$.dueTime").value("10:30"))
                .andExpect(jsonPath("$.relatedCustomerId").value(customer))
                .andExpect(jsonPath("$.relatedPropertyId").isEmpty())
                .andExpect(jsonPath("$.completedAt").isEmpty())
                .andExpect(jsonPath("$.version").value(1))
                .andReturn());
    long taskId = created.get("taskId").longValue();

    mockMvc
        .perform(authedGet("/api/tasks?status=TODO", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.size").value(25))
        .andExpect(jsonPath("$.items[0].taskId").value(taskId))
        .andExpect(jsonPath("$.items[0].assigneeName").value(agent.user().getName()))
        .andExpect(jsonPath("$.items[0].relatedCustomerName").value("김고객"))
        .andExpect(jsonPath("$.items[0].relatedPropertyName").isEmpty())
        .andExpect(jsonPath("$.items[0].memo").value("서류 확인"))
        .andExpect(jsonPath("$.items[0].version").value(1));
    mockMvc
        .perform(authedGet("/api/tasks?assigneeMembershipId=" + owner.membership().getId(), cookie))
        .andExpect(jsonPath("$.totalElements").value(0));

    mockMvc
        .perform(jsonPatchAs("/api/tasks/" + taskId, "{\"status\":\"DONE\"}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("DONE"))
        .andExpect(jsonPath("$.completedAt").isNotEmpty())
        .andExpect(jsonPath("$.version").value(2));
    assertError(
        mockMvc.perform(jsonPatchAs("/api/tasks/" + taskId, "{\"memo\":\"늦은 수정\"}", cookie, 1)),
        ErrorCode.VERSION_CONFLICT);
    assertFieldError(
        mockMvc.perform(jsonPatchAs("/api/tasks/" + taskId, "{\"memo\":\"헤더 없음\"}", cookie, null)),
        "If-Match",
        "REQUIRED");
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/tasks/" + taskId,
                "{\"status\":\"CANCELLED\",\"title\":\"계약서 준비 취소\",\"dueTime\":null}",
                cookie,
                2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("CANCELLED"))
        .andExpect(jsonPath("$.title").value("계약서 준비 취소"))
        .andExpect(jsonPath("$.dueTime").isEmpty())
        .andExpect(jsonPath("$.completedAt").isEmpty())
        .andExpect(jsonPath("$.version").value(3));

    mockMvc.perform(deleteAs("/api/tasks/" + taskId, cookie)).andExpect(status().isNoContent());
    assertError(
        mockMvc.perform(deleteAs("/api/tasks/" + taskId, cookie)), ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 업무_입력이_잘못되면_400이다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff stranger = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long mine = owner.membership().getId();

    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                "{\"assigneeMembershipId\":" + mine + ",\"dueDate\":\"" + today() + "\"}",
                cookie)),
        "title",
        "REQUIRED");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks", taskBody(stranger.membership().getId(), "업무", today()), cookie)),
        "assigneeMembershipId",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                "{\"title\":\"업무\",\"assigneeMembershipId\":"
                    + mine
                    + ",\"dueDate\":\""
                    + today()
                    + "\",\"dueTime\":\"25:00\"}",
                cookie)),
        "dueTime",
        "INVALID_FORMAT");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                "{\"title\":\"업무\",\"assigneeMembershipId\":"
                    + mine
                    + ",\"dueDate\":\""
                    + today()
                    + "\",\"sourceType\":\"VISIT\"}",
                cookie)),
        "sourceType",
        "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(authedGet("/api/tasks?status=OPEN", cookie)), "status", "NOT_ALLOWED");
    assertFieldError(
        mockMvc.perform(authedGet("/api/notifications?size=20", cookie)), "size", "NOT_ALLOWED");
  }

  @Test
  void 중개보조원은_본인_담당_업무만_만들고_보고_고친다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie ownerCookie = cookieOf(owner);
    Cookie deputyCookie = cookieOf(deputy);
    long ownerTask =
        createTask(ownerCookie, owner.membership().getId(), "대표 업무", today())
            .get("taskId")
            .longValue();
    long deputyTask =
        createTask(deputyCookie, deputy.membership().getId(), "보조 업무", today())
            .get("taskId")
            .longValue();

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks", taskBody(owner.membership().getId(), "남 업무", today()), deputyCookie)),
        ErrorCode.FORBIDDEN);
    mockMvc
        .perform(authedGet("/api/tasks", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].taskId").value(deputyTask));
    assertError(
        mockMvc.perform(
            authedGet(
                "/api/tasks?assigneeMembershipId=" + owner.membership().getId(), deputyCookie)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPatchAs("/api/tasks/" + ownerTask, "{\"memo\":\"수정\"}", deputyCookie, 1)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(
            jsonPatchAs(
                "/api/tasks/" + deputyTask,
                "{\"assigneeMembershipId\":" + owner.membership().getId() + "}",
                deputyCookie,
                1)),
        ErrorCode.FORBIDDEN);
    assertError(
        mockMvc.perform(deleteAs("/api/tasks/" + ownerTask, deputyCookie)), ErrorCode.FORBIDDEN);
    mockMvc
        .perform(jsonPatchAs("/api/tasks/" + deputyTask, "{\"status\":\"DONE\"}", deputyCookie, 1))
        .andExpect(status().isOk());
    mockMvc
        .perform(deleteAs("/api/tasks/" + deputyTask, deputyCookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(authedGet("/api/tasks", ownerCookie))
        .andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 업무_한_건은_목록의_항목과_같고_볼_수_없으면_똑같이_404다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie cookie = cookieOf(owner);
    long taskId =
        createTask(cookie, agent.membership().getId(), "한 건 업무", today())
            .get("taskId")
            .longValue();
    long deputyTask =
        createTask(cookie, deputy.membership().getId(), "보조 업무", today())
            .get("taskId")
            .longValue();

    for (Cookie viewer : List.of(cookie, cookieOf(agent))) {
      JsonNode listed =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      authedGet(
                          "/api/tasks?assigneeMembershipId=" + agent.membership().getId(), viewer))
                  .andExpect(status().isOk())
                  .andReturn());
      JsonNode single =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet("/api/tasks/" + taskId, viewer))
                  .andExpect(status().isOk())
                  .andReturn());
      assertThat(single).isEqualTo(listed.get("items").get(0));
    }
    mockMvc
        .perform(authedGet("/api/tasks/" + deputyTask, cookieOf(deputy)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.title").value("보조 업무"));

    var hidden = mockMvc.perform(authedGet("/api/tasks/" + taskId, cookieOf(deputy)));
    var foreign =
        mockMvc.perform(
            authedGet("/api/tasks/" + taskId, cookieOf(newStaff(OfficeMembershipRole.OWNER))));
    var missing = mockMvc.perform(authedGet("/api/tasks/999999999", cookie));
    List<String> messages = new ArrayList<>();
    for (var result : List.of(hidden, foreign, missing)) {
      assertError(result, ErrorCode.RESOURCE_NOT_FOUND);
      messages.add(AuthFlowSupport.json(result.andReturn()).get("message").asString());
    }
    assertThat(messages).hasSize(3).containsOnly(messages.getFirst());
  }

  @Test
  void 업무_목록을_출처와_연결_고객_연결_매물로_거른다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long membership = owner.membership().getId();
    long customerA = insertCustomer(owner.office().getId(), membership, "가고객");
    long customerB = insertCustomer(owner.office().getId(), membership, "나고객");
    long taskA = createTask(cookie, membership, "A", today(), customerA).get("taskId").longValue();
    createTask(cookie, membership, "B", today(), customerB);
    createTask(cookie, membership, "C", today(), null);

    mockMvc
        .perform(authedGet("/api/tasks?relatedCustomerId=" + customerA, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].taskId").value(taskA));
    mockMvc
        .perform(authedGet("/api/tasks?sourceType=MANUAL", cookie))
        .andExpect(jsonPath("$.totalElements").value(3));
    mockMvc
        .perform(authedGet("/api/tasks?sourceType=VISIT,CONTRACT_BALANCE", cookie))
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(authedGet("/api/tasks?sourceType=NOPE", cookie))
        .andExpect(status().isBadRequest());
  }

  private JsonNode createTask(
      Cookie cookie, long assignee, String title, LocalDate due, Long customer) throws Exception {
    String body =
        "{\"title\":\""
            + title
            + "\",\"assigneeMembershipId\":"
            + assignee
            + ",\"dueDate\":\""
            + due
            + "\""
            + (customer == null ? "" : ",\"relatedCustomerId\":" + customer)
            + "}";
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/tasks", body, cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private static String linkedTaskBody(long assignee, LocalDate due, Long customer, Long property) {
    return "{\"title\":\"연결 업무\",\"assigneeMembershipId\":"
        + assignee
        + ",\"dueDate\":\""
        + due
        + "\""
        + (customer == null ? "" : ",\"relatedCustomerId\":" + customer)
        + (property == null ? "" : ",\"relatedPropertyId\":" + property)
        + "}";
  }

  @Test
  void 중개보조원은_담당_조율_밖의_고객과_매물을_업무에_연결하거나_이름으로_볼_수_없다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    Cookie ownerCookie = cookieOf(owner);
    Cookie deputyCookie = cookieOf(deputy);
    long officeId = owner.office().getId();
    long ownerId = owner.membership().getId();
    long deputyId = deputy.membership().getId();
    long otherCustomer = insertCustomer(officeId, ownerId, "비담당고객");
    long otherProperty = newProperty(ownerCookie);
    long assignedCustomer = insertCustomer(officeId, ownerId, "담당고객");
    long assignedProperty = newProperty(ownerCookie);
    createCoordination(
        ownerCookie, assignedCustomer, deputyId, today(), today().plusDays(10), assignedProperty);

    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                linkedTaskBody(deputyId, today(), otherCustomer, null),
                deputyCookie)),
        "relatedCustomerId",
        "INVALID_VALUE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks",
                linkedTaskBody(deputyId, today(), null, otherProperty),
                deputyCookie)),
        "relatedPropertyId",
        "INVALID_VALUE");
    long ownTask =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/tasks",
                            linkedTaskBody(deputyId, today(), assignedCustomer, assignedProperty),
                            deputyCookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("taskId")
            .longValue();
    mockMvc
        .perform(
            jsonPostAs(
                "/api/tasks",
                linkedTaskBody(deputyId, today().plusDays(1), otherCustomer, otherProperty),
                ownerCookie))
        .andExpect(status().isCreated());
    assertFieldError(
        mockMvc.perform(
            jsonPatchAs(
                "/api/tasks/" + ownTask,
                "{\"relatedCustomerId\":" + otherCustomer + "}",
                deputyCookie,
                1)),
        "relatedCustomerId",
        "INVALID_VALUE");

    mockMvc
        .perform(authedGet("/api/tasks", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.items[0].taskId").value(ownTask))
        .andExpect(jsonPath("$.items[0].relatedCustomerName").value("담당고객"))
        .andExpect(jsonPath("$.items[0].relatedPropertyName").isNotEmpty())
        .andExpect(jsonPath("$.items[1].relatedCustomerId").value(otherCustomer))
        .andExpect(jsonPath("$.items[1].relatedCustomerName").isEmpty())
        .andExpect(jsonPath("$.items[1].relatedPropertyName").isEmpty());
    mockMvc
        .perform(authedGet("/api/tasks?assigneeMembershipId=" + deputyId, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[1].relatedCustomerName").value("비담당고객"))
        .andExpect(jsonPath("$.items[1].relatedPropertyName").isNotEmpty());
  }

  @Test
  void 방문이_확정되면_자동_업무가_생기고_완료_처리와_메모만_바꿀_수_있다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    long taskId = visitTaskOf(item);
    Cookie cookie = s.cookie();

    assertThat(taskColumn("assignee_membership_id", taskId))
        .isEqualTo(String.valueOf(s.base().owner().membership().getId()));
    assertThat(taskColumn("due_date", taskId)).isEqualTo(visitDay().toString());
    assertThat(taskColumn("related_customer_id", taskId))
        .isEqualTo(String.valueOf(s.base().customer()));
    assertThat(taskColumn("related_property_id", taskId))
        .isEqualTo(String.valueOf(s.base().propertyId()));
    assertThat(taskColumn("title", taskId)).startsWith("방문 안내 · ");

    mockMvc
        .perform(authedGet("/api/tasks", cookie))
        .andExpect(jsonPath("$.items[0].sourceType").value("VISIT"))
        .andExpect(jsonPath("$.items[0].sourceId").value(item))
        .andExpect(jsonPath("$.items[0].dueTime").value("10:00"));
    assertError(
        mockMvc.perform(deleteAs("/api/tasks/" + taskId, cookie)), ErrorCode.AUTO_TASK_IMMUTABLE);
    assertError(
        mockMvc.perform(jsonPatchAs("/api/tasks/" + taskId, "{\"title\":\"바꿈\"}", cookie, 1)),
        ErrorCode.AUTO_TASK_IMMUTABLE);
    assertError(
        mockMvc.perform(
            jsonPatchAs("/api/tasks/" + taskId, "{\"status\":\"CANCELLED\"}", cookie, 1)),
        ErrorCode.AUTO_TASK_IMMUTABLE);
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/tasks/" + taskId, "{\"status\":\"DONE\",\"memo\":\"안내 끝\"}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("DONE"))
        .andExpect(jsonPath("$.memo").value("안내 끝"));
    mockMvc
        .perform(jsonPatchAs("/api/tasks/" + taskId, "{\"status\":\"TODO\"}", cookie, 2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("TODO"))
        .andExpect(jsonPath("$.completedAt").isEmpty());
    assertThat(itemResult(item)).isEqualTo("SCHEDULED");

    cancel(cookie, s.coordinationId(), "{\"reason\":\"고객 사정\"}").andExpect(status().isOk());
    assertThat(taskColumn("status", taskId)).isEqualTo("CANCELLED");
  }

  @Test
  void 조율_담당자를_바꾸면_업무_담당자가_바뀌고_새_담당자에게_알림이_간다() throws Exception {
    SelectionFixture s = confirmed();
    TestData.Staff agent = staffIn(s.base().owner().office(), OfficeMembershipRole.AGENT);
    long item = scheduledItem(s.coordinationId());
    long taskId = visitTaskOf(item);

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/visit-coordinations/" + s.coordinationId() + "/manager",
                "{\"managerMembershipId\":" + agent.membership().getId() + "}",
                s.cookie(),
                coordinationVersion(s.coordinationId())))
        .andExpect(status().isOk());

    assertThat(taskColumn("assignee_membership_id", taskId))
        .isEqualTo(String.valueOf(agent.membership().getId()));
    Cookie agentCookie = cookieOf(agent);
    mockMvc
        .perform(authedGet("/api/notifications", agentCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].type").value("ASSIGNEE_CHANGED"))
        .andExpect(jsonPath("$.items[0].targetType").value("VISIT_COORDINATION"))
        .andExpect(jsonPath("$.items[0].targetId").value(s.coordinationId()))
        .andExpect(jsonPath("$.items[0].read").value(false));
    assertThat(channelSender.delivered()).hasSize(1);
    assertThat(channelSender.delivered().get(0).recipientUserId()).isEqualTo(agent.user().getId());
  }

  @Test
  void 고객_담당자를_바꾸면_새_담당자에게_알림이_간다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long customer = createCustomer(cookie, "박고객", "010-7878-9090", owner.membership().getId());

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/customers/" + customer,
                "{\"managingMembershipId\":" + agent.membership().getId() + "}",
                cookie,
                customerVersion(customer)))
        .andExpect(status().isOk());

    mockMvc
        .perform(authedGet("/api/notifications?unreadOnly=true", cookieOf(agent)))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].type").value("ASSIGNEE_CHANGED"))
        .andExpect(jsonPath("$.items[0].targetType").value("CUSTOMER"))
        .andExpect(jsonPath("$.items[0].targetId").value(customer));
    mockMvc
        .perform(authedGet("/api/notifications", cookie))
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 업무를_다른_구성원에게_배정하거나_담당자를_바꾸면_새_담당자에게만_알림이_간다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    TestData.Staff other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);

    createTask(ownerCookie, owner.membership().getId(), "내 업무", today());
    mockMvc
        .perform(authedGet("/api/notifications", ownerCookie))
        .andExpect(jsonPath("$.totalElements").value(0));

    long taskId =
        createTask(ownerCookie, agent.membership().getId(), "배정 업무", today())
            .get("taskId")
            .longValue();
    mockMvc
        .perform(authedGet("/api/notifications?unreadOnly=true", cookieOf(agent)))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].type").value("ASSIGNEE_CHANGED"))
        .andExpect(jsonPath("$.items[0].targetType").value("NONE"))
        .andExpect(jsonPath("$.items[0].targetId").isEmpty());

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/tasks/" + taskId, "{\"memo\":\"메모\"}", ownerCookie, taskVersion(taskId)))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/tasks/" + taskId,
                "{\"assigneeMembershipId\":" + agent.membership().getId() + "}",
                ownerCookie,
                taskVersion(taskId)))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet("/api/notifications", cookieOf(agent)))
        .andExpect(jsonPath("$.totalElements").value(1));

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/tasks/" + taskId,
                "{\"assigneeMembershipId\":" + other.membership().getId() + "}",
                ownerCookie,
                taskVersion(taskId)))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet("/api/notifications", cookieOf(other)))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].type").value("ASSIGNEE_CHANGED"));
    mockMvc
        .perform(authedGet("/api/notifications", cookieOf(agent)))
        .andExpect(jsonPath("$.totalElements").value(1));
  }

  @Test
  void 매물_담당자를_바꾸면_새_담당자에게_알림이_가고_본인_지정은_알리지_않는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    long property = createProperty(ownerCookie, "알림 매물", categoryIdOf("APARTMENT"));

    mockMvc
        .perform(
            jsonPatchAs(
                "/api/properties/" + property,
                "{\"managingMembershipId\":" + owner.membership().getId() + "}",
                ownerCookie,
                propertyVersion(property)))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            jsonPatchAs(
                "/api/properties/" + property,
                "{\"managingMembershipId\":" + agent.membership().getId() + "}",
                ownerCookie,
                propertyVersion(property)))
        .andExpect(status().isOk());

    mockMvc
        .perform(authedGet("/api/notifications?unreadOnly=true", cookieOf(agent)))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].type").value("ASSIGNEE_CHANGED"))
        .andExpect(jsonPath("$.items[0].targetType").value("PROPERTY"))
        .andExpect(jsonPath("$.items[0].targetId").value(property));
    mockMvc
        .perform(authedGet("/api/notifications", ownerCookie))
        .andExpect(jsonPath("$.totalElements").value(0));
  }

  @Test
  void 알림함은_본인_알림만_최근순으로_보이고_읽음_처리한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long userId = owner.user().getId();
    long first = insertNotification(officeId, userId, "PAYMENT", "SUBSCRIPTION", null);
    long second = insertNotification(null, userId, "SECURITY_ALERT", "NONE", null);
    long otherOffice =
        insertNotification(
            newStaff(OfficeMembershipRole.OWNER).office().getId(), userId, "NOTICE", "NONE", null);
    long agents = insertNotification(officeId, agent.user().getId(), "NOTICE", "NONE", null);

    mockMvc
        .perform(get("/api/notifications").cookie(cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.totalElements").value(2))
        .andExpect(jsonPath("$.size").value(25))
        .andExpect(jsonPath("$.items[0].notificationId").value(second))
        .andExpect(jsonPath("$.items[0].targetId").isEmpty())
        .andExpect(jsonPath("$.items[1].notificationId").value(first))
        .andExpect(jsonPath("$.items[1].targetType").value("SUBSCRIPTION"));

    mockMvc
        .perform(jsonPostAs("/api/notifications/" + first + "/read", "", cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(jsonPostAs("/api/notifications/" + first + "/read", "", cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(authedGet("/api/notifications?unreadOnly=true", cookie))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].notificationId").value(second));
    mockMvc
        .perform(authedGet("/api/home", cookie))
        .andExpect(jsonPath("$.unreadNotificationCount").value(1))
        .andExpect(jsonPath("$.unreadVisitRequestNoticeCount").value(0))
        .andExpect(jsonPath("$.visitRequestSummary.pendingCount").value(0))
        .andExpect(jsonPath("$.visitRequestSummary.revalidationFailedCount").value(0))
        .andExpect(jsonPath("$.visitRequestSummary.timeClosedCount").value(0));
    assertError(
        mockMvc.perform(jsonPostAs("/api/notifications/" + agents + "/read", "", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertError(
        mockMvc.perform(jsonPostAs("/api/notifications/" + otherOffice + "/read", "", cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void 알림_모두_읽음_처리는_본인_알림만_바꾸고_반복해도_같다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    long officeId = owner.office().getId();
    long userId = owner.user().getId();
    insertNotification(officeId, userId, "PAYMENT", "SUBSCRIPTION", null);
    insertNotification(null, userId, "SECURITY_ALERT", "NONE", null);
    long agents = insertNotification(officeId, agent.user().getId(), "NOTICE", "NONE", null);

    assertError(
        mockMvc.perform(jsonPostAs("/api/notifications/read-all", "", null)),
        ErrorCode.UNAUTHENTICATED);
    mockMvc
        .perform(jsonPostAs("/api/notifications/read-all", "", cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(jsonPostAs("/api/notifications/read-all", "", cookie))
        .andExpect(status().isNoContent());
    mockMvc
        .perform(authedGet("/api/notifications?unreadOnly=true", cookie))
        .andExpect(jsonPath("$.totalElements").value(0));
    mockMvc
        .perform(authedGet("/api/notifications?unreadOnly=true", cookieOf(agent)))
        .andExpect(jsonPath("$.totalElements").value(1))
        .andExpect(jsonPath("$.items[0].notificationId").value(agents));
  }

  @Test
  void 홈은_오늘_방문과_조율_상태별_건수와_미완료_업무와_캘린더를_돌려준다() throws Exception {
    SelectionFixture s = confirmed();
    long item = scheduledItem(s.coordinationId());
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        java.sql.Timestamp.from(at(today(), "12:00")),
        java.sql.Timestamp.from(at(today(), "12:30")),
        item);
    long ownerMembership = s.base().owner().membership().getId();
    long overdue =
        createTask(s.cookie(), ownerMembership, "지난 업무", today().minusDays(1))
            .get("taskId")
            .longValue();
    createTask(s.cookie(), ownerMembership, "오늘 업무", today());

    mockMvc
        .perform(authedGet("/api/home", s.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisits.length()").value(1))
        .andExpect(jsonPath("$.todayScheduledVisits[0].scheduleItemId").value(item))
        .andExpect(jsonPath("$.todayScheduledVisits[0].coordinationId").value(s.coordinationId()))
        .andExpect(jsonPath("$.todayScheduledVisits[0].customerName").value("이수요"))
        .andExpect(jsonPath("$.todayScheduledVisits[0].propertyAddress").isNotEmpty())
        .andExpect(jsonPath("$.activeCoordinationCount").value(1))
        .andExpect(jsonPath("$.coordinationStatusCounts.length()").value(9))
        .andExpect(jsonPath("$.coordinationStatusCounts[4].status").value("CONFIRMED"))
        .andExpect(jsonPath("$.coordinationStatusCounts[4].count").value(1))
        .andExpect(jsonPath("$.coordinationStatusCounts[0].count").value(0))
        .andExpect(jsonPath("$.openTasks.length()").value(2))
        .andExpect(jsonPath("$.openTasks[0].taskId").value(overdue))
        .andExpect(jsonPath("$.openTasks[0].overdue").value(true))
        .andExpect(jsonPath("$.openTasks[0].sourceType").value("MANUAL"))
        .andExpect(jsonPath("$.openTasks[0].sourceId").isEmpty())
        .andExpect(jsonPath("$.openTasks[0].assigneeMembershipId").value(ownerMembership))
        .andExpect(jsonPath("$.openFollowupTasks.length()").value(0))
        .andExpect(jsonPath("$.leaseExpiringWithin90DaysCount").value(0))
        .andExpect(jsonPath("$.calendarDays[?(@.date == '" + today() + "')].visitCount").value(1))
        .andExpect(jsonPath("$.calendarDays[?(@.date == '" + today() + "')].taskCount").value(1));

    var deputyStaff = staffIn(s.base().owner().office(), OfficeMembershipRole.DEPUTY);
    Cookie deputy = cookieOf(deputyStaff);
    long deputyId = deputyStaff.user().getId();
    insertNotification(s.base().owner().office().getId(), deputyId, "NOTICE", "NONE", null);
    insertNotification(null, deputyId, "SECURITY_ALERT", "NONE", null);
    insertNotification(
        newStaff(OfficeMembershipRole.OWNER).office().getId(), deputyId, "NOTICE", "NONE", null);
    mockMvc
        .perform(authedGet("/api/home", deputy))
        .andExpect(jsonPath("$.unreadNotificationCount").value(2))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisits.length()").value(0))
        .andExpect(jsonPath("$.activeCoordinationCount").value(0))
        .andExpect(jsonPath("$.coordinationStatusCounts[4].count").value(0))
        .andExpect(jsonPath("$.openTasks.length()").value(0))
        .andExpect(jsonPath("$.calendarDays.length()").value(0))
        .andExpect(jsonPath("$.leaseExpiringWithin90DaysCount").value(0));

    jdbcTemplate.update(
        "UPDATE visit_coordination SET status = 'VISIT_COMPLETED' WHERE id = ?",
        s.coordinationId());
    mockMvc
        .perform(authedGet("/api/home", s.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.activeCoordinationCount").value(0))
        .andExpect(jsonPath("$.coordinationStatusCounts[4].count").value(0))
        .andExpect(jsonPath("$.coordinationStatusCounts[6].status").value("VISIT_COMPLETED"))
        .andExpect(jsonPath("$.coordinationStatusCounts[6].count").value(1));
  }

  @Test
  void calendarShowsSelectedDateWithOfficeAndDeputyScope() throws Exception {
    SelectionFixture fixture = confirmed();
    long item = scheduledItem(fixture.coordinationId());
    var day = today().plusDays(1);
    long membershipId = fixture.base().owner().membership().getId();
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        java.sql.Timestamp.from(at(day, "00:10")),
        java.sql.Timestamp.from(at(day, "00:30")),
        item);
    long task =
        createTask(fixture.cookie(), membershipId, "QA calendar task", day)
            .get("taskId")
            .longValue();
    String path = "/api/home/calendar?date=" + day;

    mockMvc
        .perform(authedGet(path, fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.date").value(day.toString()))
        .andExpect(jsonPath("$.visits.length()").value(1))
        .andExpect(jsonPath("$.visits[0].scheduleItemId").value(item))
        .andExpect(jsonPath("$.visits[0].coordinationId").value(fixture.coordinationId()))
        .andExpect(jsonPath("$.visits[0].propertyName").isNotEmpty())
        .andExpect(jsonPath("$.visits[0].customerName").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.visits[0].propertyAddress").doesNotHaveJsonPath())
        .andExpect(jsonPath("$.tasks.length()").value(1))
        .andExpect(jsonPath("$.tasks[0].taskId").value(task))
        .andExpect(jsonPath("$.tasks[0].dueTime").isEmpty())
        .andExpect(jsonPath("$.monthDays[?(@.date == '" + day + "')].visitCount").value(1))
        .andExpect(jsonPath("$.monthDays[?(@.date == '" + day + "')].taskCount").value(1));

    Cookie deputy = cookieOf(staffIn(fixture.base().owner().office(), OfficeMembershipRole.DEPUTY));
    Cookie outsider = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (Cookie restricted : java.util.List.of(deputy, outsider)) {
      mockMvc
          .perform(authedGet(path, restricted))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.visits.length()").value(0))
          .andExpect(jsonPath("$.tasks.length()").value(0))
          .andExpect(jsonPath("$.monthDays.length()").value(0));
    }
    mockMvc.perform(authedGet(path, null)).andExpect(status().isUnauthorized());
  }

  @Test
  void 홈_오늘_방문_상한은_앞쪽만_돌려주고_전체_건수는_상한_없는_목록과_같다() throws Exception {
    SelectionFixture fixture = confirmed();
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = fixture.base().owner().office().getId();
    long first = scheduledItem(fixture.coordinationId());
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        java.sql.Timestamp.from(at(today(), "12:00")),
        java.sql.Timestamp.from(at(today(), "12:30")),
        first);
    List<Long> items = new ArrayList<>(List.of(first));
    for (String time : List.of("09:00", "15:00", "10:00", "10:00", "10:00")) {
      long candidate =
          jdbcTemplate.queryForObject(
              """
              INSERT INTO visit_candidate_property
                (coordination_id,office_id,property_id,property_office_id,sort_order)
              VALUES (?,?,?,?,?) RETURNING id
              """,
              Long.class,
              fixture.coordinationId(),
              office,
              newProperty(cookieOf(other)),
              other.office().getId(),
              60 + items.size());
      items.add(
          jdbcTemplate.queryForObject(
              """
              INSERT INTO visit_schedule_item
                (coordination_id,office_id,candidate_property_id,scheduled_start_at,scheduled_end_at,sort_order)
              VALUES (?,?,?,?,?,?) RETURNING id
              """,
              Long.class,
              fixture.coordinationId(),
              office,
              candidate,
              java.sql.Timestamp.from(at(today(), time)),
              java.sql.Timestamp.from(at(today(), time).plusSeconds(1800)),
              60 + items.size()));
    }
    long completed = items.get(2);
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET result = 'NO_SHOW' WHERE id = ?", completed);

    JsonNode full =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/home", fixture.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.todayScheduledVisits.length()").value(5))
                .andExpect(jsonPath("$.todayScheduledVisitCount").value(5))
                .andReturn());
    JsonNode fullVisits = full.get("todayScheduledVisits");
    ObjectNode fullRest = (ObjectNode) full.deepCopy();
    fullRest.remove("todayScheduledVisits");
    assertThat(fullVisits.get(0).get("scheduleItemId").asLong()).isEqualTo(items.get(1));
    assertThat(fullVisits.get(1).get("scheduleItemId").asLong()).isEqualTo(items.get(3));
    assertThat(fullVisits.get(2).get("scheduleItemId").asLong()).isEqualTo(items.get(4));
    assertThat(fullVisits.get(3).get("scheduleItemId").asLong()).isEqualTo(items.get(5));
    assertThat(fullVisits.get(4).get("scheduleItemId").asLong()).isEqualTo(first);
    for (int limit : List.of(1, 2, 3, 4, 5, 6, 100)) {
      JsonNode limited =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet("/api/home?todayVisitLimit=" + limit, fixture.cookie()))
                  .andExpect(status().isOk())
                  .andExpect(jsonPath("$.todayScheduledVisitCount").value(5))
                  .andReturn());
      JsonNode visits = limited.get("todayScheduledVisits");
      assertThat(visits.size()).as("상한 " + limit).isEqualTo(Math.min(limit, 5));
      for (int i = 0; i < visits.size(); i++) {
        assertThat(visits.get(i)).as("상한 " + limit + " 순서 " + i).isEqualTo(fullVisits.get(i));
      }
      ObjectNode rest = (ObjectNode) limited.deepCopy();
      rest.remove("todayScheduledVisits");
      assertThat(rest).as("상한 " + limit + " 나머지 항목").isEqualTo(fullRest);
    }

    String calendarPath = "/api/home/calendar?date=" + today();
    JsonNode calendar =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet(calendarPath, fixture.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.visits.length()").value(6))
                .andExpect(jsonPath("$.visitTotal").value(6))
                .andReturn());
    JsonNode calendarVisits = calendar.get("visits");
    ObjectNode calendarRest = (ObjectNode) calendar.deepCopy();
    calendarRest.remove("visits");
    assertThat(calendarVisits.get(1).get("scheduleItemId").asLong()).isEqualTo(items.get(3));
    assertThat(calendarVisits.get(2).get("scheduleItemId").asLong()).isEqualTo(items.get(4));
    assertThat(calendarVisits.get(3).get("scheduleItemId").asLong()).isEqualTo(items.get(5));
    for (int limit : List.of(1, 2, 3, 4, 5, 6, 7, 100)) {
      for (int offset : List.of(0, 1, 2, 3, 4, 5, 6, 7)) {
        JsonNode page =
            AuthFlowSupport.json(
                mockMvc
                    .perform(
                        authedGet(
                            calendarPath + "&visitLimit=" + limit + "&visitOffset=" + offset,
                            fixture.cookie()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.visitTotal").value(6))
                    .andReturn());
        JsonNode visits = page.get("visits");
        String label = "달력 상한 " + limit + " 시작 " + offset;
        assertThat(visits.size()).as(label).isEqualTo(Math.max(0, Math.min(limit, 6 - offset)));
        for (int i = 0; i < visits.size(); i++) {
          assertThat(visits.get(i))
              .as(label + " 순서 " + i)
              .isEqualTo(calendarVisits.get(offset + i));
        }
        ObjectNode rest = (ObjectNode) page.deepCopy();
        rest.remove("visits");
        assertThat(rest).as(label + " 나머지 항목").isEqualTo(calendarRest);
      }
    }
    for (int size = 1; size < 6; size++) {
      JsonNode firstPage =
          AuthFlowSupport.json(
                  mockMvc
                      .perform(
                          authedGet(
                              calendarPath + "&visitLimit=" + size + "&visitOffset=0",
                              fixture.cookie()))
                      .andReturn())
              .get("visits");
      JsonNode nextPage =
          AuthFlowSupport.json(
                  mockMvc
                      .perform(
                          authedGet(
                              calendarPath
                                  + "&visitLimit="
                                  + (size + 1)
                                  + "&visitOffset="
                                  + (size - 1),
                              fixture.cookie()))
                      .andReturn())
              .get("visits");
      assertThat(nextPage.get(0)).as("겹침 쪽 " + size).isEqualTo(firstPage.get(size - 1));
    }
    for (String bad :
        List.of(
            "&visitLimit=0", "&visitLimit=101", "&visitLimit=2&visitOffset=-1", "&visitOffset=1")) {
      mockMvc
          .perform(authedGet(calendarPath + bad, fixture.cookie()))
          .andExpect(status().isBadRequest());
    }

    long cancelledCoordination =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO visit_coordination
              (office_id,customer_id,manager_membership_id,status,period_start_date,period_end_date,cancelled_at)
            SELECT office_id,customer_id,manager_membership_id,'CANCELLED',period_start_date,period_end_date,now()
            FROM visit_coordination WHERE id = ? RETURNING id
            """,
            Long.class,
            fixture.coordinationId());
    long cancelledCandidate =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO visit_candidate_property
              (coordination_id,office_id,property_id,property_office_id,sort_order)
            VALUES (?,?,?,?,?) RETURNING id
            """,
            Long.class,
            cancelledCoordination,
            office,
            newProperty(cookieOf(other)),
            other.office().getId(),
            1);
    long cancelledItem =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO visit_schedule_item
              (coordination_id,office_id,candidate_property_id,scheduled_start_at,scheduled_end_at,sort_order)
            VALUES (?,?,?,?,?,?) RETURNING id
            """,
            Long.class,
            cancelledCoordination,
            office,
            cancelledCandidate,
            java.sql.Timestamp.from(at(today(), "23:00")),
            java.sql.Timestamp.from(at(today(), "23:00").plusSeconds(1800)),
            1);
    for (String limit : List.of("", "?todayVisitLimit=1", "?todayVisitLimit=5")) {
      JsonNode withCancelled =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet("/api/home" + limit, fixture.cookie()))
                  .andExpect(status().isOk())
                  .andExpect(jsonPath("$.todayScheduledVisitCount").value(5))
                  .andReturn());
      for (JsonNode visit : withCancelled.get("todayScheduledVisits")) {
        assertThat(visit.get("scheduleItemId").asLong())
            .as("취소 조정 " + limit)
            .isNotEqualTo(cancelledItem);
      }
    }
    JsonNode calendarWithCancelled =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet(calendarPath, fixture.cookie()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.visits.length()").value(7))
                .andExpect(jsonPath("$.visitTotal").value(7))
                .andReturn());
    assertThat(calendarWithCancelled.get("visits").get(6).get("scheduleItemId").asLong())
        .isEqualTo(cancelledItem);
    mockMvc
        .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=6", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visits.length()").value(1))
        .andExpect(jsonPath("$.visitTotal").value(7));

    SelectionFixture otherOffice = confirmed();
    long otherItem = scheduledItem(otherOffice.coordinationId());
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        java.sql.Timestamp.from(at(today(), "11:00")),
        java.sql.Timestamp.from(at(today(), "11:30")),
        otherItem);
    mockMvc
        .perform(authedGet("/api/home?todayVisitLimit=1", otherOffice.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisits.length()").value(1))
        .andExpect(jsonPath("$.todayScheduledVisits[0].scheduleItemId").value(otherItem))
        .andExpect(jsonPath("$.todayScheduledVisitCount").value(1));
    mockMvc
        .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=0", otherOffice.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitTotal").value(1));
    mockMvc
        .perform(authedGet("/api/home?todayVisitLimit=1", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisitCount").value(5));
    mockMvc
        .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=0", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitTotal").value(7));

    TestData.Staff deputy = staffIn(fixture.base().owner().office(), OfficeMembershipRole.DEPUTY);
    Cookie deputyCookie = cookieOf(deputy);
    mockMvc
        .perform(authedGet("/api/home?todayVisitLimit=1", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisitCount").value(0));
    mockMvc
        .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=0", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitTotal").value(0));
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id IN (?, ?)",
        deputy.membership().getId(),
        fixture.coordinationId(),
        cancelledCoordination);
    for (String limit : List.of("?todayVisitLimit=1", "?todayVisitLimit=5", "")) {
      mockMvc
          .perform(authedGet("/api/home" + limit, deputyCookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.todayScheduledVisitCount").value(5));
    }
    mockMvc
        .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=0", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitTotal").value(7));
    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        fixture.base().owner().membership().getId(),
        cancelledCoordination);
    mockMvc
        .perform(authedGet("/api/home?todayVisitLimit=1", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisitCount").value(5));
    mockMvc
        .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=0", deputyCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visitTotal").value(6));
    mockMvc
        .perform(authedGet("/api/home?todayVisitLimit=1", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisitCount").value(5));

    jdbcTemplate.update(
        "UPDATE visit_coordination SET status = 'CANCELLED', cancelled_at = now() WHERE id = ?",
        fixture.coordinationId());
    mockMvc
        .perform(authedGet("/api/home?todayVisitLimit=1", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisits.length()").value(0))
        .andExpect(jsonPath("$.todayScheduledVisitCount").value(0));
    for (String bad : List.of("0", "101", "-1")) {
      mockMvc
          .perform(authedGet("/api/home?todayVisitLimit=" + bad, fixture.cookie()))
          .andExpect(status().isBadRequest());
    }
  }

  @Test
  void 홈_방문_상한과_건수는_다른_사무소와_중개보조원_담당_밖의_방문을_세지_않는다() throws Exception {
    SelectionFixture mine = confirmed();
    SelectionFixture theirs = confirmed();
    long mineItem = scheduledItem(mine.coordinationId());
    long theirItem = scheduledItem(theirs.coordinationId());
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        java.sql.Timestamp.from(at(today(), "12:00")),
        java.sql.Timestamp.from(at(today(), "12:30")),
        mineItem);
    jdbcTemplate.update(
        "UPDATE visit_schedule_item SET scheduled_start_at = ?, scheduled_end_at = ? WHERE id = ?",
        java.sql.Timestamp.from(at(today(), "09:00")),
        java.sql.Timestamp.from(at(today(), "09:30")),
        theirItem);
    String calendarPath = "/api/home/calendar?date=" + today();

    for (var expected :
        List.of(
            new Object[] {mine.cookie(), mineItem}, new Object[] {theirs.cookie(), theirItem})) {
      Cookie cookie = (Cookie) expected[0];
      long item = (Long) expected[1];
      for (String query : List.of("", "?todayVisitLimit=1", "?todayVisitLimit=100")) {
        mockMvc
            .perform(authedGet("/api/home" + query, cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.todayScheduledVisits.length()").value(1))
            .andExpect(jsonPath("$.todayScheduledVisits[0].scheduleItemId").value(item))
            .andExpect(jsonPath("$.todayScheduledVisitCount").value(1));
      }
      for (String query : List.of("", "&visitLimit=1", "&visitLimit=100&visitOffset=0")) {
        mockMvc
            .perform(authedGet(calendarPath + query, cookie))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.visits.length()").value(1))
            .andExpect(jsonPath("$.visits[0].scheduleItemId").value(item))
            .andExpect(jsonPath("$.visitTotal").value(1));
      }
      mockMvc
          .perform(authedGet(calendarPath + "&visitLimit=1&visitOffset=1", cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.visits.length()").value(0))
          .andExpect(jsonPath("$.visitTotal").value(1));
    }

    TestData.Staff deputy = staffIn(mine.base().owner().office(), OfficeMembershipRole.DEPUTY);
    Cookie deputyCookie = cookieOf(deputy);
    for (String query : List.of("", "?todayVisitLimit=1")) {
      mockMvc
          .perform(authedGet("/api/home" + query, deputyCookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.todayScheduledVisits.length()").value(0))
          .andExpect(jsonPath("$.todayScheduledVisitCount").value(0));
    }
    for (String query : List.of("", "&visitLimit=1", "&visitLimit=1&visitOffset=1")) {
      mockMvc
          .perform(authedGet(calendarPath + query, deputyCookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.visits.length()").value(0))
          .andExpect(jsonPath("$.visitTotal").value(0));
    }

    jdbcTemplate.update(
        "UPDATE visit_coordination SET manager_membership_id = ? WHERE id = ?",
        deputy.membership().getId(),
        mine.coordinationId());
    for (String query : List.of("", "?todayVisitLimit=1")) {
      mockMvc
          .perform(authedGet("/api/home" + query, deputyCookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.todayScheduledVisits.length()").value(1))
          .andExpect(jsonPath("$.todayScheduledVisits[0].scheduleItemId").value(mineItem))
          .andExpect(jsonPath("$.todayScheduledVisitCount").value(1));
    }
    for (String query : List.of("", "&visitLimit=1")) {
      mockMvc
          .perform(authedGet(calendarPath + query, deputyCookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.visits.length()").value(1))
          .andExpect(jsonPath("$.visits[0].scheduleItemId").value(mineItem))
          .andExpect(jsonPath("$.visitTotal").value(1));
    }
  }

  @Test
  void sharedVisitDoesNotExposeExternalPropertyNameOrAddressThroughAutomaticTask()
      throws Exception {
    SelectionFixture fixture = confirmed();
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = fixture.base().owner().office().getId();
    long actor = fixture.base().owner().membership().getId();
    long property = newProperty(cookieOf(other));
    long candidate =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO visit_candidate_property
              (coordination_id,office_id,property_id,property_office_id,sort_order)
            VALUES (?,?,?,?,50) RETURNING id
            """,
            Long.class,
            fixture.coordinationId(),
            office,
            property,
            other.office().getId());
    long item =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO visit_schedule_item
              (coordination_id,office_id,candidate_property_id,scheduled_start_at,scheduled_end_at,sort_order)
            VALUES (?,?,?,?,?,50) RETURNING id
            """,
            Long.class,
            fixture.coordinationId(),
            office,
            candidate,
            java.sql.Timestamp.from(at(today(), "11:00")),
            java.sql.Timestamp.from(at(today(), "11:30")));
    long taskId =
        jdbcTemplate.queryForObject(
            """
            INSERT INTO task (office_id,title,assignee_membership_id,due_date,status,source_type,source_id)
            VALUES (?,'방문 안내 · QA 외부 매물명',?,?,'TODO','VISIT',?) RETURNING id
            """,
            Long.class,
            office,
            actor,
            today(),
            item);

    assertThat(taskColumn("title", taskId)).isEqualTo("방문 안내");
    mockMvc
        .perform(authedGet("/api/home/calendar?date=" + today(), fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.visits[0].scheduleItemId").value(item))
        .andExpect(jsonPath("$.visits[0].propertyName").isEmpty())
        .andExpect(jsonPath("$.tasks[0].title").value("방문 안내"));
    mockMvc
        .perform(authedGet("/api/home", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.todayScheduledVisits[0].propertyAddress").value("방문 장소"))
        .andExpect(jsonPath("$.openTasks[0].title").value("방문 안내"));
    mockMvc
        .perform(authedGet("/api/tasks", fixture.cookie()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[?(@.taskId == " + taskId + ")].title").value("방문 안내"));
  }
}
