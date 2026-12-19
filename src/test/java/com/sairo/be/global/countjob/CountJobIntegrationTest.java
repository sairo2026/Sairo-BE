package com.sairo.be.global.countjob;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class CountJobIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private CountJobService jobs;

  private void seedCustomers(long office, long manager, int rows) {
    jdbcTemplate.update(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT ?, '작업 고객 ' || g, ?, 'test', 'test',"
            + " current_date + 30 FROM generate_series(1, ?) g",
        office,
        manager,
        rows);
  }

  private JsonNode start(Cookie cookie, String keyword) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/customers/count-jobs",
                    "{\"criteria\":{\"keyword\":\"" + keyword + "\"}}",
                    cookie))
            .andReturn());
  }

  private JsonNode poll(Cookie cookie, String jobId) throws Exception {
    for (int i = 0; i < 100; i++) {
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

  private static StaffPrincipal principalOf(long officeId) {
    return new StaffPrincipal(1L, 1L, officeId, "시험", StaffRole.OWNER);
  }

  @Test
  void 정확_건수_작업은_상한을_넘는_일치_건수를_정확히_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    seedCustomers(owner.office().getId(), owner.membership().getId(), 10_237);
    JsonNode accepted = start(cookie, "작업");
    assertThat(accepted.get("jobId").asString()).isNotBlank();
    JsonNode done = poll(cookie, accepted.get("jobId").asString());
    assertThat(done.get("status").asString()).isEqualTo("SUCCEEDED");
    assertThat(done.get("totalElements").asLong()).isEqualTo(10_237);
    assertThat(done.get("countedAt").asString()).isNotBlank();
    assertThat(done.get("elapsedMs").asLong()).isNotNegative();
    JsonNode again = start(cookie, "작업");
    assertThat(again.get("jobId").asString()).isEqualTo(accepted.get("jobId").asString());
    assertThat(again.get("deduplicated").asBoolean()).isTrue();
    assertThat(again.get("status").asString()).isEqualTo("SUCCEEDED");
  }

  @Test
  void 다른_사무소는_작업을_조회하거나_취소할_수_없고_404이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    seedCustomers(owner.office().getId(), owner.membership().getId(), 5);
    String jobId = start(cookieOf(owner), "작업").get("jobId").asString();
    mockMvc
        .perform(get("/api/customers/count-jobs/" + jobId).cookie(cookieOf(other)))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + jobId).cookie(cookieOf(other))))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(get("/api/properties/count-jobs/" + jobId).cookie(cookieOf(owner)))
        .andExpect(status().isNotFound());
    mockMvc
        .perform(get("/api/customers/count-jobs/없는작업").cookie(cookieOf(owner)))
        .andExpect(status().isNotFound());
  }

  @Test
  void 취소한_작업은_CANCELED로_남고_끝난_작업의_취소는_204이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountJobView view =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "취소 시험",
            (who, marker, timeout) -> {
              started.countDown();
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return 7;
            });
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + view.jobId()).cookie(cookie)))
        .andExpect(status().isNoContent());
    release.countDown();
    Thread.sleep(500);
    JsonNode body = poll(cookie, view.jobId());
    assertThat(body.get("status").asString()).isEqualTo("CANCELED");
    assertThat(body.has("totalElements") && !body.get("totalElements").isNull()).isFalse();
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + view.jobId()).cookie(cookie)))
        .andExpect(status().isNoContent());
  }

  @Test
  void 같은_사무소에서_다른_조건의_작업은_진행_중이면_429로_거절한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountJobView first =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "조건 하나",
            (who, marker, timeout) -> {
              started.countDown();
              try {
                release.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return 1;
            });
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    CountJobView same =
        jobs.start(principalOf(office), CountJobKind.CUSTOMER, "조건 하나", (who, m, t) -> 1);
    assertThat(same.jobId()).isEqualTo(first.jobId());
    assertThat(same.deduplicated()).isTrue();
    assertThatThrownBy(
            () -> jobs.start(principalOf(office), CountJobKind.CUSTOMER, "조건 둘", (who, m, t) -> 1))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
    release.countDown();
  }

  @Test
  void 실패한_작업은_FAILED와_사유로_남는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    CountJobView view =
        jobs.start(
            principalOf(owner.office().getId()),
            CountJobKind.CUSTOMER,
            "실패 시험",
            (who, marker, timeout) -> {
              throw new IllegalStateException("실패");
            });
    JsonNode body = poll(cookie, view.jobId());
    assertThat(body.get("status").asString()).isEqualTo("FAILED");
    assertThat(body.get("errorCode").asString()).isEqualTo("COUNT_FAILED");
  }
}
