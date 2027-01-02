package com.sairo.be.domain.home.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class SharedTaskScopeIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private Clock clock;

  private LocalDate day() {
    return TimeRules.displayDate(clock.instant());
  }

  private JsonNode ok(ResultActions actions) throws Exception {
    return AuthFlowSupport.json(actions.andExpect(status().isOk()).andReturn());
  }

  private JsonNode getPage(String path, Cookie cookie) throws Exception {
    return ok(mockMvc.perform(authedGet(path, cookie)));
  }

  private JsonNode createShared(Cookie creator, long customer, long participant) throws Exception {
    String body =
        """
        {"title":"합성제목","memo":"syntheticmemo","dueDate":"%s",
         "relatedCustomerId":%d,"participantMembershipIds":[%d]}
        """
            .formatted(day(), customer, participant);
    return AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/tasks/shared", body, creator))
                .andExpect(status().isCreated())
                .andReturn())
        .get("task");
  }

  private ResultActions shares(Cookie actor, long task, String expected, String desired)
      throws Exception {
    String body =
        """
        {"membershipIds":[%s],"expectedMembershipIds":[%s]}
        """
            .formatted(desired, expected);
    return mockMvc.perform(jsonPutAs("/api/work/shares/TASK/" + task, body, actor, null));
  }

  private ResultActions assign(Cookie actor, long task, long version, long to) throws Exception {
    String body =
        """
        {"toMembershipId":%d,"items":[{"targetType":"TASK","targetId":%d,"version":%d}]}
        """
            .formatted(to, task, version);
    return mockMvc.perform(jsonPostAs("/api/work/reassign", body, actor));
  }

  private JsonNode slice(Cookie viewer) throws Exception {
    return ok(mockMvc.perform(jsonPostAs("/api/tasks/slice", "{\"criteria\":{}}", viewer)));
  }

  private String calendarDays() {
    return "/api/calendar/days?from=" + day() + "&to=" + day();
  }

  private String calendarItems() {
    return "/api/calendar/items?from=" + day() + "&to=" + day();
  }

  private String timeline(long customer) {
    return "/api/customers/" + customer + "/timeline?types=TASK";
  }

  private void visible(Cookie viewer, long task) throws Exception {
    var list = getPage("/api/tasks", viewer);
    assertThat(list.get("totalElements").asInt()).isOne();
    var item = list.get("items").get(0);
    assertThat(item.get("taskId").longValue()).isEqualTo(task);
    assertThat(item.get("title").asString()).isEqualTo("합성제목");
    assertThat(item.get("relatedCustomerName").asString()).isEqualTo("합성고객");
    assertThat(getPage("/api/home", viewer).get("openTasks")).hasSize(1);
    var calendar = getPage("/api/home/calendar?date=" + day(), viewer);
    assertThat(calendar.get("tasks")).hasSize(1);
    assertThat(calendar.get("monthDays").get(0).get("taskCount").asInt()).isOne();
    assertThat(getPage("/api/tasks/" + task, viewer).get("taskId").longValue()).isEqualTo(task);
    assertThat(slice(viewer).get("items")).hasSize(1);
    var overview = getPage("/api/home/overview", viewer);
    assertThat(overview.get("today").get("items")).hasSize(1);
    assertThat(getPage(calendarDays(), viewer).get("days")).hasSize(1);
    assertThat(getPage(calendarItems(), viewer).get("items")).hasSize(1);
    long customer = item.get("relatedCustomerId").longValue();
    assertThat(getPage(timeline(customer), viewer).get("items")).hasSize(1);
  }

  private void hidden(Cookie viewer, long customer, long participant) throws Exception {
    for (String path :
        List.of(
            "/api/tasks",
            "/api/tasks?q=syntheticmemo",
            "/api/tasks?relatedCustomerId=" + customer,
            "/api/tasks?view=SHARED&participantMembershipId=" + participant)) {
      var list = getPage(path, viewer);
      assertThat(list.get("totalElements").asInt()).isZero();
      assertThat(list.get("items")).isEmpty();
      assertThat(list.toString()).doesNotContain("합성제목", "합성고객", "syntheticmemo");
    }
    var home = getPage("/api/home", viewer);
    assertThat(home.get("openTasks")).isEmpty();
    assertThat(home.get("calendarDays")).isEmpty();
    var calendar = getPage("/api/home/calendar?date=" + day(), viewer);
    assertThat(calendar.get("tasks")).isEmpty();
    assertThat(calendar.get("monthDays")).isEmpty();
    assertThat(slice(viewer).get("items")).isEmpty();
    var overview = getPage("/api/home/overview", viewer);
    assertThat(overview.get("today").get("items")).isEmpty();
    assertThat(overview.get("priority")).isEmpty();
    assertThat(getPage(calendarDays(), viewer).get("days")).isEmpty();
    assertThat(getPage(calendarItems(), viewer).get("items")).isEmpty();
    assertThat(getPage(timeline(customer), viewer).get("items")).isEmpty();
  }

  private void denied(Cookie viewer, long id, long version, long self) throws Exception {
    String path = "/api/tasks/" + id;
    assertError(mockMvc.perform(authedGet(path, viewer)), ErrorCode.RESOURCE_NOT_FOUND);
    String patch = "{\"assigneeMembershipId\":" + self + "}";
    assertError(mockMvc.perform(jsonPatchAs(path, patch, viewer, version)), ErrorCode.FORBIDDEN);
    assertError(mockMvc.perform(deleteAs(path, viewer)), ErrorCode.FORBIDDEN);
    assertError(assign(viewer, id, version, self), ErrorCode.FORBIDDEN);
  }

  @Test
  void 비참여자와_반납_후_공유가_해제된_직원에게_목록과_집계와_변경을_허용하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var other = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long ownerId = owner.membership().getId();
    long member = participant.membership().getId();
    long customer = insertCustomer(owner.office().getId(), ownerId, "합성고객");
    Cookie boss = cookieOf(owner);
    Cookie holder = cookieOf(participant);
    Cookie outside = cookieOf(other);
    var task = createShared(boss, customer, member);
    long id = task.get("taskId").longValue();
    long version = task.get("version").longValue();

    visible(boss, id);
    visible(holder, id);
    hidden(outside, customer, ownerId);
    denied(outside, id, version, other.membership().getId());
    ok(
        mockMvc.perform(
            jsonPatchAs("/api/tasks/" + id, "{\"memo\":\"syntheticmemo2\"}", holder, version)));
    ok(
        mockMvc.perform(
            jsonPostAs("/api/tasks/" + id + "/claim", "", holder).header("If-Match", version + 1)));
    String recall =
        """
        {"items":[{"targetType":"TASK","targetId":%d,"version":%d}]}
        """
            .formatted(id, version + 2);
    ok(mockMvc.perform(jsonPostAs("/api/work/recall", recall, holder)));
    ok(shares(boss, id, ownerId + "," + member, Long.toString(ownerId)));

    hidden(holder, customer, ownerId);
    denied(holder, id, version + 3, member);
    assertError(
        shares(holder, id, Long.toString(ownerId), ownerId + "," + member), ErrorCode.FORBIDDEN);
    visible(boss, id);
    ok(shares(boss, id, Long.toString(ownerId), ownerId + "," + member));
    visible(holder, id);
  }

  @Test
  void 현재_담당자와_원래_담당자와_현_배정자는_참여_목록_밖에서도_유효하다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var creator = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var delegate = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var recipient = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie author = cookieOf(creator);
    Cookie assigning = cookieOf(delegate);
    long ownerId = owner.membership().getId();
    long authorId = creator.membership().getId();
    long delegateId = delegate.membership().getId();
    long customer = insertCustomer(owner.office().getId(), ownerId, "합성고객");
    var task = createShared(author, customer, delegateId);
    long id = task.get("taskId").longValue();
    long version = task.get("version").longValue();

    ok(assign(assigning, id, version, recipient.membership().getId()));
    ok(shares(boss, id, authorId + "," + delegateId, Long.toString(ownerId)));
    visible(author, id);
    visible(assigning, id);
    visible(cookieOf(recipient), id);
    visible(boss, id);
  }

  private List<String> taskTitles(JsonNode customer) {
    return customer.get("tasks").valueStream().map(task -> task.get("title").asString()).toList();
  }

  private List<String> titlesInCustomer(Cookie viewer, long customer) throws Exception {
    return taskTitles(getPage("/api/customers/" + customer, viewer));
  }

  @Test
  void 고객_상세의_공유_업무는_대표와_담당자와_참여자와_배정자만_보고_참여하지_않은_직원에게는_없다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var creator = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var assignee = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie author = cookieOf(creator);
    Cookie helper = cookieOf(participant);
    Cookie holder = cookieOf(assignee);
    Cookie outside = cookieOf(outsider);
    long authorId = creator.membership().getId();
    long helperId = participant.membership().getId();
    long customer = insertCustomer(owner.office().getId(), outsider.membership().getId(), "합성고객");
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
            + " related_customer_id) VALUES (?, '일반 업무', ?, ?, ?)",
        owner.office().getId(),
        authorId,
        day().plusDays(1),
        customer);
    var task = createShared(author, customer, helperId);
    long id = task.get("taskId").longValue();

    ok(assign(author, id, task.get("version").longValue(), assignee.membership().getId()));

    for (Cookie viewer : List.of(boss, author, helper, holder)) {
      assertThat(titlesInCustomer(viewer, customer)).containsExactly("합성제목", "일반 업무");
    }
    assertThat(titlesInCustomer(outside, customer)).containsExactly("일반 업무");
    var edited =
        ok(
            mockMvc.perform(
                jsonPatchAs(
                    "/api/customers/" + customer,
                    "{\"memo\":\"담당자 메모\"}",
                    outside,
                    getPage("/api/customers/" + customer, outside).get("version").longValue())));
    assertThat(taskTitles(edited)).containsExactly("일반 업무");
    assertThat(edited.toString()).doesNotContain("합성제목");

    ok(shares(boss, id, authorId + "," + helperId, Long.toString(authorId)));
    assertThat(titlesInCustomer(helper, customer)).containsExactly("일반 업무");
    ok(shares(boss, id, Long.toString(authorId), ""));
    assertThat(titlesInCustomer(outside, customer)).containsExactly("합성제목", "일반 업무");
  }

  private String lookup(Cookie viewer, Object... ids) throws Exception {
    String joined = Arrays.stream(ids).map(String::valueOf).collect(Collectors.joining(","));
    return mockMvc
        .perform(authedGet("/api/work/lookup?targetType=TASK&ids=" + joined, viewer))
        .andExpect(status().isOk())
        .andReturn()
        .getResponse()
        .getContentAsString(StandardCharsets.UTF_8);
  }

  @Test
  void 번호로_찾아도_볼_수_없는_공유_업무는_없는_업무와_응답이_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie helper = cookieOf(participant);
    Cookie outside = cookieOf(outsider);
    long ownerId = owner.membership().getId();
    long helperId = participant.membership().getId();
    long customer = insertCustomer(owner.office().getId(), ownerId, "합성고객");
    long shared = createShared(boss, customer, helperId).get("taskId").longValue();
    long plain =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES"
                + " (?, '일반 업무', ?, ?) RETURNING id",
            Long.class,
            owner.office().getId(),
            ownerId,
            day());
    long missing = 999_999_999L;

    assertThat(lookup(outside, shared)).isEqualTo(lookup(outside, missing));
    assertThat(lookup(outside, shared, plain)).isEqualTo(lookup(outside, missing, plain));
    assertThat(lookup(outside, plain)).contains("\"targetId\":" + plain);
    for (Cookie viewer : List.of(boss, helper)) {
      assertThat(lookup(viewer, shared)).contains("\"targetId\":" + shared, "\"shared\":true");
    }

    ok(shares(boss, shared, ownerId + "," + helperId, ""));
    assertThat(lookup(outside, shared)).contains("\"targetId\":" + shared);
  }

  private void assertCalendarCounts(Cookie viewer, int expected) throws Exception {
    var calendar = getPage("/api/home/calendar?date=" + day(), viewer);
    assertThat(calendar.get("tasks")).hasSize(expected);
    var days = calendar.get("monthDays");
    assertThat(days).hasSize(1);
    assertThat(days.get(0).get("date").asString()).isEqualTo(day().toString());
    assertThat(days.get(0).get("taskCount").asInt()).isEqualTo(expected);
    assertThat(getPage("/api/home", viewer).get("calendarDays")).isEqualTo(days);
  }

  @Test
  void 다른_사무소와_현재_사무소에_공유_업무가_생겨도_홈과_달력은_열람_가능한_업무만_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var former = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    Cookie viewer = cookieOf(outsider);
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES"
            + " (?, '일반 업무', ?, ?), (?, '보조 업무', ?, ?)",
        office,
        former.membership().getId(),
        day(),
        office,
        deputy.membership().getId(),
        day());
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        former.user().getId());
    jdbcTemplate.update(
        "UPDATE office_membership SET withdrawn_alias_no = 1 WHERE id = ?",
        former.membership().getId());
    assertCalendarCounts(viewer, 2);

    var other = newStaff(OfficeMembershipRole.OWNER);
    var colleague = staffIn(other.office(), OfficeMembershipRole.AGENT);
    long customer = insertCustomer(other.office().getId(), other.membership().getId(), "합성고객");
    createShared(cookieOf(other), customer, colleague.membership().getId());
    assertCalendarCounts(viewer, 2);

    Cookie boss = cookieOf(owner);
    createShared(boss, insertCustomer(office, manager, "합성고객"), participant.membership().getId());
    assertCalendarCounts(viewer, 2);
    assertCalendarCounts(cookieOf(participant), 3);
    assertCalendarCounts(boss, 3);
    assertCalendarCounts(cookieOf(deputy), 1);
  }

  @Test
  void 공유하지_않은_일반_업무의_기존_조회와_수동_수정을_유지한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    String body =
        """
        {"title":"합성일반","dueDate":"%s","assigneeMembershipId":%d}
        """
            .formatted(day(), owner.membership().getId());
    var task =
        AuthFlowSupport.json(
            mockMvc
                .perform(jsonPostAs("/api/tasks", body, cookieOf(owner)))
                .andExpect(status().isCreated())
                .andReturn());
    assertThat(getPage("/api/tasks", agent).get("totalElements").asInt()).isOne();
    ok(
        mockMvc.perform(
            jsonPatchAs(
                "/api/tasks/" + task.get("taskId").longValue(),
                "{\"memo\":\"합성수정\"}",
                agent,
                task.get("version").longValue())));
  }
}
