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
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class TaskSliceIntegrationTest extends CustomerIntegrationTestBase {

  private static final String URL = "/api/tasks/slice";

  private void tasks(TestData.Staff staff, int count) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time) SELECT ?,"
            + " '업무 ' || n, ?, DATE '2027-01-01' + n / 7, CASE WHEN n % 3 = 0 THEN NULL ELSE"
            + " TIME '09:00' + (n % 2) * interval '30 minutes' END FROM generate_series(1, ?) n",
        staff.office().getId(), staff.membership().getId(), count);
  }

  private List<Long> all(String sort, Cookie cookie) throws Exception {
    List<Long> ids = new ArrayList<>();
    String cursor = "null";
    for (int page = 0; page < 5; page++) {
      JsonNode body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(
                      jsonPostAs(
                          URL,
                          "{\"criteria\":{\"status\":\"TODO\"},\"sort\":\""
                              + sort
                              + "\",\"size\":25,\"cursor\":"
                              + cursor
                              + "}",
                          cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      body.get("items").forEach(item -> ids.add(item.get("taskId").longValue()));
      if (!body.get("hasNext").booleanValue()) {
        break;
      }
      cursor = "\"" + body.get("nextCursor").asString() + "\"";
    }
    return ids;
  }

  @Test
  void 앞뒤_순서_모두_쪽을_넘겨_한_번씩_읽고_기존_목록과_순서가_같다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    tasks(owner, 60);
    List<Long> ascending = all("dueDate,asc", cookie);
    assertThat(ascending).hasSize(60).doesNotHaveDuplicates();
    assertThat(all("dueDate,desc", cookie)).containsExactlyElementsOf(ascending.reversed());
    JsonNode offset =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/tasks?status=TODO&size=100", cookie))
                .andExpect(status().isOk())
                .andReturn());
    List<Long> listed = new ArrayList<>();
    offset.get("items").forEach(item -> listed.add(item.get("taskId").longValue()));
    assertThat(ascending).containsExactlyElementsOf(listed);
  }

  @Test
  void 기한_범위와_본인_범위를_지키고_잘못된_조건을_알린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    tasks(owner, 20);
    tasks(deputy, 1);
    mockMvc
        .perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"dueFrom\":\"2027-01-02\",\"dueTo\":\"2027-01-02\"}}",
                cookieOf(owner)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(7));
    mockMvc
        .perform(jsonPostAs(URL, "{\"criteria\":{}}", cookieOf(deputy)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items.length()").value(1));
    mockMvc
        .perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"assigneeMembershipId\":" + owner.membership().getId() + "}}",
                cookieOf(deputy)))
        .andExpect(status().isForbidden());
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(
                URL,
                "{\"criteria\":{\"dueFrom\":\"2027-01-03\",\"dueTo\":\"2027-01-02\"}}",
                cookieOf(owner))),
        "dueTo",
        "OUT_OF_RANGE");
    assertFieldError(
        mockMvc.perform(
            jsonPostAs(URL, "{\"criteria\":{},\"cursor\":\"D.2027-01-01.0.1\"}", cookieOf(owner))),
        "cursor",
        "INVALID_FORMAT");
  }
}
