package com.sairo.be.domain.customer.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class ClosedFeatureIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;

  @DynamicPropertySource
  static void closeFeatures(DynamicPropertyRegistry registry) {
    registry.add("sairo.customer.inquiry-enabled", () -> "false");
    registry.add("sairo.quick-record.unclassified-property-enabled", () -> "false");
    registry.add("sairo.record-scope.settings-enabled", () -> "false");
    registry.add("sairo.task.create-retry-enabled", () -> "false");
    registry.add("sairo.task.site-visit-kind-enabled", () -> "false");
    registry.add("sairo.work.handoff-enabled", () -> "false");
  }

  @BeforeEach
  void member() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
  }

  @Test
  void 문의_등록이_닫혀_있어도_고객_상세와_문의_조회와_고객_등록은_그대로_된다() throws Exception {
    long customer = createCustomer(cookie, "기존 고객", "010-1111-2222", owner.membership().getId());
    String url = "/api/customers/" + customer;
    mockMvc
        .perform(authedGet("/api/work/features", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.inquiryStatus").value(false))
        .andExpect(jsonPath("$.unclassifiedProperty").value(false))
        .andExpect(jsonPath("$.recommendationReasons").value(false))
        .andExpect(jsonPath("$.propertyFieldSearch").value(false))
        .andExpect(jsonPath("$.coverPhoto").value(false))
        .andExpect(jsonPath("$.matchExclusion").value(false))
        .andExpect(jsonPath("$.propertyBuildingName").value(false))
        .andExpect(jsonPath("$.contactDetails").value(true))
        .andExpect(jsonPath("$.taskDetail").value(true))
        .andExpect(jsonPath("$.deletionEffects").value(false))
        .andExpect(jsonPath("$.contactDates").value(true))
        .andExpect(jsonPath("$.homeRecontact").value(true))
        .andExpect(jsonPath("$.siteVisitTask").value(false))
        .andExpect(jsonPath("$.taskImportance").value(true))
        .andExpect(jsonPath("$.changeHistory").value(true))
        .andExpect(jsonPath("$.recordScope").value(false))
        .andExpect(jsonPath("$.myRecordScope").value("ALL"))
        .andExpect(jsonPath("$.openTasks").value(false))
        .andExpect(jsonPath("$.workDelegation").value(false))
        .andExpect(jsonPath("$.taskCreateRetry").value(false))
        .andExpect(jsonPath("$.handoverPreview").value(true))
        .andExpect(jsonPath("$.quickRecords").value(true));
    assertError(
        mockMvc.perform(jsonPostAs(url + "/inquiries", "{\"role\":\"DEMAND\"}", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(jsonPutAs(url + "/contact-hours", "{\"windows\":[]}", cookie, null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM customer_inquiry", Long.class))
        .isZero();

    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.name").value("기존 고객"));
    mockMvc
        .perform(authedGet(url + "/inquiries", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc
        .perform(authedGet(url + "/contact-hours", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.version").value(0));
    mockMvc.perform(authedGet(url + "/timeline", cookie)).andExpect(status().isOk());
    mockMvc
        .perform(
            deleteAs(url, cookie).header("If-Match", String.valueOf(customerVersion(customer))))
        .andExpect(status().isNoContent());
  }

  @Test
  void 분류_없는_매물_저장이_닫혀_있으면_분류를_요구하고_분류를_고르면_저장한다() throws Exception {
    String url = "/api/quick-records/properties";
    assertFieldError(
        mockMvc.perform(jsonPostAs(url, "{\"name\":\"현장 매물\"}", cookie)), "categoryId", "REQUIRED");
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM property", Long.class)).isZero();
    mockMvc
        .perform(
            jsonPostAs(
                url,
                "{\"name\":\"현장 매물\",\"categoryId\":" + categoryIdOf("APARTMENT") + "}",
                cookie))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.unclassified").value(false));
  }

  private long openTask(long assignee) {
    long task =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?,"
                + " '맡을 업무', ?, '2027-01-05') RETURNING id",
            Long.class,
            owner.office().getId(),
            assignee);
    jdbcTemplate.update(
        "INSERT INTO open_task (task_id, office_id, opened_by_membership_id, opened_at) VALUES"
            + " (?, ?, ?, now())",
        task,
        owner.office().getId(),
        assignee);
    return task;
  }

  @Test
  void 업무_넘기기가_닫혀_있으면_나눠_맡기와_휴가_위임을_막고_올린_업무는_내릴_수_있다() throws Exception {
    long member = owner.membership().getId();
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long waiting = openTask(member);
    long customer = insertCustomer(owner.office().getId(), member, "넘길 고객");
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/tasks/open", "{\"title\":\"새 업무\",\"dueDate\":\"2027-01-05\"}", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    for (String action : List.of("open", "take", "put-back")) {
      assertError(
          mockMvc.perform(
              jsonPostAs("/api/tasks/" + waiting + "/" + action, "", cookie)
                  .header("If-Match", "1")),
          ErrorCode.FEATURE_NOT_OPEN);
    }
    mockMvc
        .perform(authedGet("/api/tasks/open", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc
        .perform(authedGet("/api/tasks/" + waiting, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.openTask").doesNotExist());
    mockMvc
        .perform(deleteAs("/api/tasks/" + waiting + "/open", cookie).header("If-Match", "1"))
        .andExpect(status().isOk());

    String transfer =
        "{\"fromMembershipId\":"
            + member
            + ",\"toMembershipId\":"
            + agent.membership().getId()
            + ",\"mode\":\"%s\"%s,\"items\":[{\"targetType\":\"CUSTOMER\",\"targetId\":"
            + customer
            + ",\"version\":1}]}";
    String url = "/api/work/handover/transfer";
    assertError(
        mockMvc.perform(
            jsonPostAs(url, transfer.formatted("LEAVE", ",\"returnOn\":\"2099-01-01\""), cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(jsonPostAs("/api/work/handover/delegations/1/return", "", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM work_delegation", Long.class))
        .isZero();
    mockMvc
        .perform(jsonPostAs(url, transfer.formatted("TRANSFER", ""), cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.moved").value(1));
  }

  @Test
  void 업무_등록_재전송이_닫혀_있으면_같은_키를_다시_보내도_지금처럼_새_업무를_만든다() throws Exception {
    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(
              jsonPostAs(
                      "/api/tasks",
                      "{\"title\":\"전화하기\",\"dueDate\":\"2027-01-10\",\"assigneeMembershipId\":"
                          + owner.membership().getId()
                          + "}",
                      cookie)
                  .header("Idempotency-Key", "task-1"))
          .andExpect(status().isCreated());
    }
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM task", Long.class)).isEqualTo(2);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_record", Long.class))
        .isZero();
  }

  @Test
  void 임장이_닫혀_있으면_받지_않고_저장된_값도_어느_응답에도_내지_않는다() throws Exception {
    long customer = insertCustomer(owner.office().getId(), owner.membership().getId(), "임장 고객");
    String body =
        "{\"title\":\"임장\",\"dueDate\":\"2027-01-05\",\"assigneeMembershipId\":"
            + owner.membership().getId()
            + ",\"taskKind\":\"SITE_VISIT\"}";
    assertFieldError(
        mockMvc.perform(jsonPostAs("/api/tasks", body, cookie)), "taskKind", "NOT_ALLOWED");
    long task =
        jdbcTemplate.queryForObject(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date,"
                + " related_customer_id, task_kind) VALUES (?, '임장', ?, '2027-01-05', ?,"
                + " 'SITE_VISIT') RETURNING id",
            Long.class,
            owner.office().getId(),
            owner.membership().getId(),
            customer);
    for (String url :
        List.of(
            "/api/tasks",
            "/api/tasks/" + task,
            "/api/customers/" + customer + "/timeline",
            "/api/calendar/items?from=2027-01-01&to=2027-01-31",
            "/api/home/overview")) {
      mockMvc
          .perform(authedGet(url, cookie))
          .andExpect(status().isOk())
          .andExpect(content().string(not(containsString("SITE_VISIT"))));
    }
    mockMvc
        .perform(jsonPatchAs("/api/tasks/" + task, "{\"title\":\"현장\"}", cookie, 1))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.taskKind").doesNotExist());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT task_kind FROM task WHERE id = ?", String.class, task))
        .isEqualTo("SITE_VISIT");
  }

  @Test
  void 범위_설정이_닫혀_있으면_저장은_거절하고_조회와_미리보기는_ALL로_답한다() throws Exception {
    String url = "/api/offices/current/record-scope";
    String body = "{\"staffScope\":\"ASSIGNED_AND_SHARED\",\"members\":[]}";
    assertError(
        mockMvc.perform(jsonPutAs(url, body, cookie, null).header("If-Match", "1")),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.staffScope").value("ALL"))
        .andExpect(jsonPath("$.version").value(1));
    mockMvc.perform(jsonPostAs(url + "/preview", body, cookie)).andExpect(status().isOk());
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM office_record_scope", Long.class))
        .isZero();
  }
}
