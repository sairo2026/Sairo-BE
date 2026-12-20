package com.sairo.be.domain.property.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class PropertyCountBoundaryIntegrationTest extends PropertyIntegrationTestBase {

  private static final String KEYWORD = "경계 매물";
  private static final int UNRELATED = 300;

  private Cookie seed(int matches) {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage, updated_at)
        SELECT ?, ?, '경계 매물 ' || n, '서울시', 'VACANT', ?, 'ACTIVE',
               now() - n * interval '1 second'
        FROM generate_series(1, ?) n
        """,
        office,
        categoryIdOf("APARTMENT"),
        manager,
        matches);
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        SELECT ?, ?, '무관 ' || n, '서울시', 'VACANT', ?, 'ACTIVE'
        FROM generate_series(1, ?) n
        """,
        office,
        categoryIdOf("APARTMENT"),
        manager,
        UNRELATED);
    return cookieOf(owner);
  }

  private JsonNode count(Cookie cookie, String criteria) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/properties/count", "{\"criteria\":" + criteria + "}", cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private JsonNode list(Cookie cookie, String keyword) throws Exception {
    var request = authedGet("/api/properties", cookie).param("size", "25").param("page", "0");
    if (keyword != null) {
      request = request.param("keyword", keyword);
    }
    return AuthFlowSupport.json(mockMvc.perform(request).andExpect(status().isOk()).andReturn());
  }

  private JsonNode exactJob(Cookie cookie) throws Exception {
    JsonNode accepted =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/properties/count-jobs",
                        "{\"criteria\":{\"keyword\":\"" + KEYWORD + "\"}}",
                        cookie))
                .andReturn());
    String jobId = accepted.get("jobId").asString();
    for (int i = 0; i < 300; i++) {
      JsonNode body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(authedGet("/api/properties/count-jobs/" + jobId, cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      if (!"RUNNING".equals(body.get("status").asString())) {
        return body;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("작업이 끝나지 않았다");
  }

  private void verifyBoundary(int matches) throws Exception {
    Cookie cookie = seed(matches);
    boolean capped = matches > 10_000;
    JsonNode counted = count(cookie, "{\"keyword\":\"" + KEYWORD + "\"}");
    assertThat(counted.get("capped").asBoolean()).as("keyword count capped").isEqualTo(capped);
    assertThat(counted.get("totalElements").asLong()).isEqualTo(capped ? 10_000 : matches);
    assertThat(counted.get("cappedAt").asInt()).isEqualTo(10_000);
    JsonNode listed = list(cookie, KEYWORD);
    assertThat(listed.get("capped").asBoolean()).as("keyword list capped").isEqualTo(capped);
    assertThat(listed.get("cappedAt").asInt()).isEqualTo(10_000);
    assertThat(listed.get("items").size()).isEqualTo(25);
    if (capped) {
      assertThat(listed.get("totalElements").asLong()).isGreaterThanOrEqualTo(10_000);
    } else {
      assertThat(listed.get("totalElements").asLong()).isEqualTo(matches);
    }
    long all = (long) matches + UNRELATED;
    JsonNode unfilteredCount = count(cookie, "{}");
    assertThat(unfilteredCount.get("capped").asBoolean()).as("무필터 건수는 정확").isFalse();
    assertThat(unfilteredCount.get("totalElements").asLong()).isEqualTo(all);
    JsonNode unfilteredList = list(cookie, null);
    assertThat(unfilteredList.get("capped").asBoolean()).as("무필터 목록은 정확").isFalse();
    assertThat(unfilteredList.get("totalElements").asLong()).isEqualTo(all);
    JsonNode job = exactJob(cookie);
    assertThat(job.get("status").asString()).isEqualTo("SUCCEEDED");
    assertThat(job.get("totalElements").asLong()).as("정확 건수 작업").isEqualTo(matches);
  }

  @Test
  void 일치가_9999건이면_상한_안이고_무필터_건수는_정확하다() throws Exception {
    verifyBoundary(9_999);
  }

  @Test
  void 일치가_10000건이면_상한_안이고_무필터_건수는_정확하다() throws Exception {
    verifyBoundary(10_000);
  }

  @Test
  void 일치가_10001건이면_상한을_넘었다고_알리지만_무필터_건수는_정확하다() throws Exception {
    verifyBoundary(10_001);
  }
}
