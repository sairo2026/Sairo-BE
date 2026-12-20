package com.sairo.be.domain.customer.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CustomerCountBoundaryIntegrationTest extends CustomerIntegrationTestBase {

  private static final String KEYWORD = "경계 고객";

  private Cookie seed(int rows) {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until, updated_at) SELECT ?, '경계 고객 ' || g, ?, 'test', 'test',"
            + " current_date + 30, now() - g * interval '1 second' FROM generate_series(1, ?) g",
        owner.office().getId(),
        owner.membership().getId(),
        rows);
    return cookieOf(owner);
  }

  private JsonNode count(Cookie cookie, String limitJson) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/customers/count",
                    "{\"criteria\":{\"keyword\":\"" + KEYWORD + "\"}" + limitJson + "}",
                    cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private JsonNode list(Cookie cookie, int page) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                get("/api/customers")
                    .cookie(cookie)
                    .param("keyword", KEYWORD)
                    .param("page", Integer.toString(page))
                    .param("size", "25"))
            .andExpect(status().isOk())
            .andReturn());
  }

  private JsonNode exactJob(Cookie cookie) throws Exception {
    JsonNode accepted =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/customers/count-jobs",
                        "{\"criteria\":{\"keyword\":\"" + KEYWORD + "\"}}",
                        cookie))
                .andReturn());
    String jobId = accepted.get("jobId").asString();
    for (int i = 0; i < 300; i++) {
      JsonNode body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(get("/api/customers/count-jobs/" + jobId).cookie(cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      if (!"RUNNING".equals(body.get("status").asString())) {
        return body;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("작업이 끝나지 않았다");
  }

  private void verifyBoundary(int rows) throws Exception {
    Cookie cookie = seed(rows);
    boolean capped = rows > 10_000;
    JsonNode counted = count(cookie, "");
    assertThat(counted.get("capped").asBoolean()).as("count capped").isEqualTo(capped);
    assertThat(counted.get("totalElements").asLong()).isEqualTo(capped ? 10_000 : rows);
    assertThat(counted.get("cappedAt").asInt()).isEqualTo(10_000);
    JsonNode listed = list(cookie, 0);
    assertThat(listed.get("capped").asBoolean()).as("list capped").isEqualTo(capped);
    assertThat(listed.get("cappedAt").asInt()).isEqualTo(10_000);
    assertThat(listed.get("items").size()).isEqualTo(25);
    if (capped) {
      assertThat(listed.get("totalElements").asLong()).isGreaterThanOrEqualTo(10_000);
    } else {
      assertThat(listed.get("totalElements").asLong()).isEqualTo(rows);
    }
    JsonNode job = exactJob(cookie);
    assertThat(job.get("status").asString()).isEqualTo("SUCCEEDED");
    assertThat(job.get("totalElements").asLong()).as("정확 건수 작업").isEqualTo(rows);
  }

  @Test
  void 일치가_9999건이면_상한_안이고_정확_건수와_같다() throws Exception {
    verifyBoundary(9_999);
  }

  @Test
  void 일치가_10000건이면_상한_안이고_정확_건수와_같다() throws Exception {
    verifyBoundary(10_000);
  }

  @Test
  void 일치가_10001건이면_상한을_넘었다고_알리고_정확_건수_작업은_10001을_센다() throws Exception {
    verifyBoundary(10_001);
  }
}
