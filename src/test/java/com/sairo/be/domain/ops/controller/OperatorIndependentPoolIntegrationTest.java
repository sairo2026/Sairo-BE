package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.support.IndependentTransactions;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.support.ConnectionPoolSnapshot;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@TestPropertySource(
    properties = {
      "spring.datasource.hikari.maximum-pool-size="
          + OperatorIndependentPoolIntegrationTest.BUSINESS_POOL,
      "spring.datasource.hikari.minimum-idle=1",
      "sairo.independent-pool.maximum-size="
          + OperatorIndependentPoolIntegrationTest.INDEPENDENT_POOL,
      "sairo.independent-pool.connection-timeout=2s"
    })
class OperatorIndependentPoolIntegrationTest {

  static final int BUSINESS_POOL = 5;
  static final int INDEPENDENT_POOL = 3;

  private static final int ROUNDS = 20;
  private static final RateLimitRule RULE =
      RateLimitRule.of("test-operator-pool", 1000, Duration.ofMinutes(1));

  @Autowired private MockMvc mockMvc;
  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private RequestRateLimiter rateLimiter;
  @Autowired private IndependentTransactions independent;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private DataSource dataSource;
  @Autowired private JdbcConnectionDetails connectionDetails;

  @Test
  void 업무_연결을_모두_쥔_요청이_한꺼번에_횟수를_적어도_세_연결로_모두_끝난다() throws Exception {
    CountDownLatch allHoldConnection = new CountDownLatch(BUSINESS_POOL);
    CountDownLatch record = new CountDownLatch(1);
    TransactionTemplate outer = new TransactionTemplate(transactionManager);
    ExecutorService executor = Executors.newFixedThreadPool(BUSINESS_POOL);
    try {
      List<Future<Integer>> results = new ArrayList<>();
      for (int i = 0; i < BUSINESS_POOL; i++) {
        String subject = "operator-" + i;
        results.add(
            executor.submit(
                () ->
                    outer.execute(
                        status -> {
                          jdbcTemplate.queryForObject("SELECT 1", Integer.class);
                          allHoldConnection.countDown();
                          awaitRelease(record);
                          for (int round = 0; round < ROUNDS; round++) {
                            rateLimiter.hit(RULE, subject);
                          }
                          return rateLimiter.peek(RULE, subject).count();
                        })));
      }

      if (!allHoldConnection.await(10, TimeUnit.SECONDS)) {
        String snapshot = ConnectionPoolSnapshot.take(dataSource, connectionDetails);
        for (Future<Integer> result : results) {
          if (result.isDone()) {
            result.get();
          }
        }
        fail(snapshot);
      }
      record.countDown();
      for (Future<Integer> result : results) {
        assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo(ROUNDS);
      }
    } finally {
      record.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void 연결이_모이지_않을_때_남기는_기록에_연결을_쥔_쪽이_보인다() {
    String snapshot =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  jdbcTemplate.queryForObject("SELECT 1 AS held_by_test", Integer.class);
                  return ConnectionPoolSnapshot.take(dataSource, connectionDetails);
                });

    assertThat(snapshot)
        .contains("pool max=" + BUSINESS_POOL)
        .contains("active=1")
        .contains("adderQueued=")
        .containsPattern("state=idle in transaction .*held_by_test")
        .doesNotContain("read failed");
  }

  @Test
  void 독립_연결이_모두_묶이면_대기_한도_뒤에_503으로_답하고_풀리면_다시_처리한다() throws Exception {
    CountDownLatch allHeld = new CountDownLatch(INDEPENDENT_POOL);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(INDEPENDENT_POOL);
    try {
      List<Future<?>> holders = new ArrayList<>();
      for (int i = 0; i < INDEPENDENT_POOL; i++) {
        holders.add(
            executor.submit(
                () ->
                    independent.run(
                        client -> {
                          client.sql("SELECT 1").query(Integer.class).single();
                          allHeld.countDown();
                          awaitRelease(release);
                        })));
      }
      assertThat(allHeld.await(10, TimeUnit.SECONDS)).isTrue();

      preview(503, "SERVICE_UNAVAILABLE");
      release.countDown();
      for (Future<?> holder : holders) {
        holder.get(10, TimeUnit.SECONDS);
      }

      preview(404, "RESOURCE_NOT_FOUND");
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private void preview(int expectedStatus, String expectedCode) throws Exception {
    mockMvc
        .perform(
            jsonPost(
                "/api/ops/auth/invitations/preview",
                "{\"token\":\"unknown-operator-invitation-token\"}"))
        .andExpect(status().is(expectedStatus))
        .andExpect(jsonPath("$.code").value(expectedCode));
  }

  private static void awaitRelease(CountDownLatch release) {
    try {
      release.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
