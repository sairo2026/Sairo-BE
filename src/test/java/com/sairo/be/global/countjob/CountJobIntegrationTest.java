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
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers/count-jobs",
                "{\"criteria\":{\"keyword\":\"다른 조건\"}}",
                cookieOf(owner)))
        .andExpect(status().isTooManyRequests())
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                .string("Retry-After", "5"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.reason")
                .value("COUNT_JOB_BUSY"))
        .andExpect(
            org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath(
                    "$.retryAfterSeconds")
                .value(5));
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

  private void awaitSucceeded(StaffPrincipal principal, String jobId) throws Exception {
    for (int i = 0; i < 100; i++) {
      if (jobs.get(principal, CountJobKind.CUSTOMER, jobId).status() == CountJobStatus.SUCCEEDED) {
        return;
      }
      Thread.sleep(50);
    }
    throw new AssertionError("작업이 끝나지 않았다");
  }

  @Test
  void 같은_조건이어도_다른_사무소의_결과는_공유하지_않는다() throws Exception {
    var first = newStaff(OfficeMembershipRole.OWNER);
    var second = newStaff(OfficeMembershipRole.OWNER);
    var firstPrincipal = principalOf(first.office().getId());
    var secondPrincipal = principalOf(second.office().getId());
    CountJobView one =
        jobs.start(firstPrincipal, CountJobKind.CUSTOMER, "공통 조건", (who, m, t) -> 11);
    awaitSucceeded(firstPrincipal, one.jobId());
    CountJobView two =
        jobs.start(secondPrincipal, CountJobKind.CUSTOMER, "공통 조건", (who, m, t) -> 22);
    awaitSucceeded(secondPrincipal, two.jobId());
    assertThat(two.jobId()).isNotEqualTo(one.jobId());
    assertThat(two.deduplicated()).isFalse();
    assertThat(jobs.get(secondPrincipal, CountJobKind.CUSTOMER, two.jobId()).totalElements())
        .isEqualTo(22);
    assertThat(jobs.get(firstPrincipal, CountJobKind.CUSTOMER, one.jobId()).totalElements())
        .isEqualTo(11);
  }

  @Test
  void 실행_자리가_사라진_진행_중_작업은_조회할_때_INTERRUPTED로_실패한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountJobView view =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "중단 시험",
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
    redisTemplate.delete("sairo:count-job:lane:customer:" + office);
    JsonNode body =
        AuthFlowSupport.json(
            mockMvc
                .perform(get("/api/customers/count-jobs/" + view.jobId()).cookie(cookie))
                .andExpect(status().isOk())
                .andReturn());
    assertThat(body.get("status").asString()).isEqualTo("FAILED");
    assertThat(body.get("errorCode").asString()).isEqualTo("INTERRUPTED");
    release.countDown();
  }

  private int activeMarkers(String marker) {
    Integer count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE application_name = ? AND state = 'active'",
            Integer.class,
            marker);
    return count == null ? 0 : count;
  }

  @Test
  void 취소하면_실제_질의가_pg_stat_activity의_표지로_보이다가_중단된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    CountJobView view =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "질의 취소 시험",
            (who, marker, timeout) ->
                jdbcTemplate.execute(
                    (java.sql.Connection connection) -> {
                      try (var statement = connection.createStatement()) {
                        statement.execute("SET application_name = '" + marker + "'");
                        statement.execute("SELECT pg_sleep(40)");
                        return 1L;
                      } finally {
                        try (var reset = connection.createStatement()) {
                          reset.execute("RESET application_name");
                        }
                      }
                    }));
    String marker = "count-job:" + view.jobId();
    long deadline = System.currentTimeMillis() + 15_000;
    while (activeMarkers(marker) == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(100);
    }
    assertThat(activeMarkers(marker)).isEqualTo(1);
    long canceledAt = System.currentTimeMillis();
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + view.jobId()).cookie(cookie)))
        .andExpect(status().isNoContent());
    while (activeMarkers(marker) > 0 && System.currentTimeMillis() < canceledAt + 15_000) {
      Thread.sleep(100);
    }
    assertThat(activeMarkers(marker)).isZero();
    assertThat(System.currentTimeMillis() - canceledAt).isLessThan(15_000);
    JsonNode body = poll(cookie, view.jobId());
    assertThat(body.get("status").asString()).isEqualTo("CANCELED");
  }

  @Test
  void 매물_정확_건수_작업도_접수하고_끝까지_센다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        SELECT ?, ?, '작업 매물 ' || n, '서울시', 'VACANT', ?, 'ACTIVE'
        FROM generate_series(1, 7) n
        """,
        owner.office().getId(),
        categoryIdOf("APARTMENT"),
        owner.membership().getId());
    JsonNode accepted =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/properties/count-jobs",
                        "{\"criteria\":{\"keyword\":\"작업\"}}",
                        cookie))
                .andExpect(status().isAccepted())
                .andReturn());
    String jobId = accepted.get("jobId").asString();
    JsonNode body = null;
    for (int i = 0; i < 100; i++) {
      body =
          AuthFlowSupport.json(
              mockMvc
                  .perform(get("/api/properties/count-jobs/" + jobId).cookie(cookie))
                  .andExpect(status().isOk())
                  .andReturn());
      if (!"RUNNING".equals(body.get("status").asString())) {
        break;
      }
      Thread.sleep(100);
    }
    assertThat(body.get("status").asString()).isEqualTo("SUCCEEDED");
    assertThat(body.get("totalElements").asLong()).isEqualTo(7);
  }

  private int visibleMarkers(String marker) {
    Integer count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE application_name = ?",
            Integer.class,
            marker);
    return count == null ? 0 : count;
  }

  @Test
  void 표지가_보이지만_질의_시작_전인_트랜잭션에_온_취소도_질의가_시작되면_중단된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    CountJobView view =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "질의 시작 전 취소 시험",
            (who, marker, timeout) ->
                jdbcTemplate.execute(
                    (java.sql.Connection connection) -> {
                      try (var statement = connection.createStatement()) {
                        connection.setAutoCommit(false);
                        statement.execute("SET LOCAL application_name = '" + marker + "'");
                        statement.execute("SELECT 1");
                        Thread.sleep(3_000);
                        statement.execute("SELECT pg_sleep(40)");
                        return 1L;
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return 0L;
                      } finally {
                        connection.rollback();
                        connection.setAutoCommit(true);
                      }
                    }));
    String marker = "count-job:" + view.jobId();
    long deadline = System.currentTimeMillis() + 15_000;
    while (visibleMarkers(marker) == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    assertThat(visibleMarkers(marker)).isEqualTo(1);
    assertThat(activeMarkers(marker)).isZero();
    long canceledAt = System.currentTimeMillis();
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + view.jobId()).cookie(cookie)))
        .andExpect(status().isNoContent());
    while (visibleMarkers(marker) > 0 && System.currentTimeMillis() < canceledAt + 20_000) {
      Thread.sleep(100);
    }
    assertThat(visibleMarkers(marker)).isZero();
    assertThat(System.currentTimeMillis() - canceledAt).isLessThan(20_000);
    assertThat(poll(cookie, view.jobId()).get("status").asString()).isEqualTo("CANCELED");
  }

  @Test
  void 표지가_보이기_전에_온_취소도_질의가_시작되면_중단된다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    CountJobView view =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "표지 이전 취소 시험",
            (who, marker, timeout) -> {
              try {
                Thread.sleep(2_000);
              } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return 0L;
              }
              return jdbcTemplate.execute(
                  (java.sql.Connection connection) -> {
                    try (var statement = connection.createStatement()) {
                      statement.execute("SET application_name = '" + marker + "'");
                      statement.execute("SELECT pg_sleep(40)");
                      return 1L;
                    } finally {
                      try (var reset = connection.createStatement()) {
                        reset.execute("RESET application_name");
                      }
                    }
                  });
            });
    String marker = "count-job:" + view.jobId();
    long canceledAt = System.currentTimeMillis();
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + view.jobId()).cookie(cookie)))
        .andExpect(status().isNoContent());
    long deadline = System.currentTimeMillis() + 20_000;
    while (activeMarkers(marker) == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(50);
    }
    long started = System.currentTimeMillis();
    while (visibleMarkers(marker) > 0 && System.currentTimeMillis() < started + 15_000) {
      Thread.sleep(100);
    }
    assertThat(visibleMarkers(marker)).isZero();
    assertThat(System.currentTimeMillis() - canceledAt).isLessThan(30_000);
    assertThat(poll(cookie, view.jobId()).get("status").asString()).isEqualTo("CANCELED");
  }

  @Test
  void 취소_신호가_짧은_문장에_닿아_버려져도_표지가_남아_있으면_뒤따르는_긴_질의를_중단한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long office = owner.office().getId();
    CountDownLatch longQueryCanceled = new CountDownLatch(1);
    CountJobView view =
        jobs.start(
            principalOf(office),
            CountJobKind.CUSTOMER,
            "신호 유실 시험",
            (who, marker, timeout) ->
                jdbcTemplate.execute(
                    (java.sql.Connection connection) -> {
                      try (var statement = connection.createStatement()) {
                        connection.setAutoCommit(false);
                        statement.execute("SET LOCAL application_name = '" + marker + "'");
                        try {
                          statement.execute("SELECT pg_sleep(1.5)");
                        } catch (java.sql.SQLException absorbed) {
                          connection.rollback();
                          statement.execute("SET LOCAL application_name = '" + marker + "'");
                        }
                        Thread.sleep(3_000);
                        try {
                          statement.execute("SELECT pg_sleep(40)");
                          return 1L;
                        } catch (java.sql.SQLException failure) {
                          if ("57014".equals(failure.getSQLState())) {
                            longQueryCanceled.countDown();
                          }
                          throw failure;
                        }
                      } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return 0L;
                      } finally {
                        connection.rollback();
                        connection.setAutoCommit(true);
                      }
                    }));
    String marker = "count-job:" + view.jobId();
    long deadline = System.currentTimeMillis() + 15_000;
    while (activeMarkers(marker) == 0 && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertThat(activeMarkers(marker)).isEqualTo(1);
    long canceledAt = System.currentTimeMillis();
    mockMvc
        .perform(
            AuthFlowSupport.withCsrf(
                delete("/api/customers/count-jobs/" + view.jobId()).cookie(cookie)))
        .andExpect(status().isNoContent());
    // 첫 문장의 롤백과 SET LOCAL 사이에는 표지가 잠시 사라진다. 긴 문장의 취소부터 확인한다.
    long remaining = canceledAt + 20_000 - System.currentTimeMillis();
    assertThat(longQueryCanceled.await(remaining, TimeUnit.MILLISECONDS)).isTrue();
    while (visibleMarkers(marker) > 0 && System.currentTimeMillis() < canceledAt + 20_000) {
      Thread.sleep(100);
    }
    assertThat(visibleMarkers(marker)).isZero();
    assertThat(System.currentTimeMillis() - canceledAt).isLessThan(20_000);
    assertThat(poll(cookie, view.jobId()).get("status").asString()).isEqualTo("CANCELED");
  }

  @Test
  void 대리인은_접수_조회_취소_모두_403이고_로그인하지_않으면_401이다() throws Exception {
    var deputy = newStaff(OfficeMembershipRole.DEPUTY);
    Cookie cookie = cookieOf(deputy);
    mockMvc
        .perform(
            jsonPostAs("/api/customers/count-jobs", "{\"criteria\":{\"keyword\":\"대리\"}}", cookie))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(get("/api/customers/count-jobs/아무작업").cookie(cookie))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(AuthFlowSupport.withCsrf(delete("/api/customers/count-jobs/아무작업").cookie(cookie)))
        .andExpect(status().isForbidden());
    mockMvc.perform(get("/api/customers/count-jobs/아무작업")).andExpect(status().isUnauthorized());
  }
}
