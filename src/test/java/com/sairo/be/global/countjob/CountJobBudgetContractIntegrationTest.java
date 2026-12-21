package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.count-job.office-interval-seconds=0",
      "sairo.count-job.office-hourly-budget=2"
    })
class CountJobBudgetContractIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private CountJobStore store;

  private MvcResult start(Cookie cookie, String keyword) throws Exception {
    return mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/count-jobs",
                "{\"criteria\":{\"keyword\":\"" + keyword + "\"}}",
                cookie))
        .andReturn();
  }

  private void awaitFinished(Cookie cookie, long officeId, String jobId) throws Exception {
    for (int i = 0; i < 100; i++) {
      JsonNode body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(get("/api/customers/count-jobs/" + jobId).cookie(cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      if (!"RUNNING".equals(body.get("status").asString())
          && store.laneOwner(CountJobKind.CUSTOMER, officeId).isEmpty()) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("작업과 자리 반납이 끝나지 않았다");
  }

  @Test
  void 제한에_걸린_접수는_최상위_사유와_대기_초가_본문과_헤더에_같게_실린다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    for (int i = 0; i < 2; i++) {
      MvcResult accepted = start(cookie, "계약 시험 " + i);
      assertThat(accepted.getResponse().getStatus()).isEqualTo(202);
      awaitFinished(
          cookie, owner.office().getId(), AuthFlowSupport.json(accepted).get("jobId").asString());
    }
    MvcResult limited = start(cookie, "계약 시험 제한");
    assertThat(limited.getResponse().getStatus()).isEqualTo(429);
    JsonNode body = AuthFlowSupport.json(limited);
    assertThat(body.get("reason").asString()).isEqualTo("COUNT_JOB_BUDGET");
    assertThat(body.get("code").asString()).isEqualTo("RATE_LIMITED");
    long retry = body.get("retryAfterSeconds").asLong();
    assertThat(retry).isBetween(1L, 3600L);
    assertThat(limited.getResponse().getHeader("Retry-After")).isEqualTo(Long.toString(retry));
    assertThat(body.has("details")).isFalse();
  }
}
