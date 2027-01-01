package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.task.site-visit-kind-enabled=false")
class ClosedTaskKindIntegrationTest extends ExportIntegrationTestBase {

  @Test
  void 임장이_닫혀_있으면_받지_않고_저장된_값도_어느_응답에도_내지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    mockMvc
        .perform(authedGet("/api/work/features", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.siteVisitTask").value(false))
        .andExpect(jsonPath("$.taskImportance").value(true));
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
    var exported = unzipExport(createExport(cookie, tablesBody("TASK")));
    assertThat(new String(exported.get("data/task.csv"), StandardCharsets.UTF_8))
        .contains("task_kind", "현장")
        .doesNotContain("SITE_VISIT");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT task_kind FROM task WHERE id = ?", String.class, task))
        .isEqualTo("SITE_VISIT");
  }
}
