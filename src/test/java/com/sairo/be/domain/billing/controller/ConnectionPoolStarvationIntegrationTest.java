package com.sairo.be.domain.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sairo.be.domain.visit.service.ApproverLinkAccessRecorder;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.support.RateLimitRule;
import com.sairo.be.global.support.RequestRateLimiter;
import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 업무 연결 풀을 작게 잡은 상태에서 풀 크기 이상의 동시 요청이 요청 제한 기록 때문에 서로 연결을 기다리며 멈추지 않는지 본다. 연결 대기 한도를 짧게 잡아 교착이 생기면
 * 대기 한도 안에 실패로 드러나게 한다.
 */
@IntegrationTest
@TestPropertySource(
    properties = {
      "spring.datasource.hikari.maximum-pool-size=" + ConnectionPoolStarvationIntegrationTest.POOL,
      "spring.datasource.hikari.minimum-idle=" + ConnectionPoolStarvationIntegrationTest.POOL,
      "spring.datasource.hikari.connection-timeout=2000"
    })
class ConnectionPoolStarvationIntegrationTest extends BillingIntegrationTestBase {

  static final int POOL = 3;

  private static final RateLimitRule RULE =
      RateLimitRule.of("test-pool-starvation", 100, Duration.ofMinutes(1));

  @Autowired private RequestRateLimiter rateLimiter;
  @Autowired private ApproverLinkAccessRecorder accessRecorder;
  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void 풀_크기만큼_바깥_트랜잭션이_연결을_쥔_상태에서도_요청_제한_기록이_멈추지_않는다() throws Exception {
    CyclicBarrier allHoldConnection = new CyclicBarrier(POOL);
    TransactionTemplate outer = new TransactionTemplate(transactionManager);
    List<Callable<Integer>> tasks = new ArrayList<>();
    for (int i = 0; i < POOL; i++) {
      String subject = "holder-" + i;
      tasks.add(
          () ->
              outer.execute(
                  status -> {
                    jdbcTemplate.queryForObject("SELECT 1", Integer.class);
                    await(allHoldConnection);
                    rateLimiter.hit(RULE, subject);
                    return rateLimiter.peek(RULE, subject).count();
                  }));
    }

    List<Integer> counts = runAll(tasks, Duration.ofSeconds(20));

    assertThat(counts).containsOnly(1);
  }

  @Test
  void 풀_크기만큼_바깥_트랜잭션이_연결을_쥔_상태에서도_승인자_링크_접근_기록이_멈추지_않는다() throws Exception {
    CyclicBarrier allHoldConnection = new CyclicBarrier(POOL);
    TransactionTemplate outer = new TransactionTemplate(transactionManager);
    List<Callable<Integer>> tasks = new ArrayList<>();
    for (int i = 0; i < POOL; i++) {
      tasks.add(
          () ->
              outer.execute(
                  status -> {
                    jdbcTemplate.queryForObject("SELECT 1", Integer.class);
                    await(allHoldConnection);
                    accessRecorder.record(-1L);
                    return 1;
                  }));
    }

    assertThat(runAll(tasks, Duration.ofSeconds(20))).containsOnly(1);
  }

  @Test
  void 바깥_트랜잭션이_되돌려져도_요청_제한_기록은_남고_한도를_넘긴_요청은_횟수에_더하지_않는다() {
    RateLimitRule two = RateLimitRule.of("test-pool-semantics", 2, Duration.ofMinutes(1));
    TransactionTemplate outer = new TransactionTemplate(transactionManager);

    outer.executeWithoutResult(
        status -> {
          rateLimiter.hit(two, "rolled-back");
          status.setRollbackOnly();
        });
    rateLimiter.hit(two, "rolled-back");
    assertThatThrownBy(() -> rateLimiter.hit(two, "rolled-back"))
        .isInstanceOf(BusinessException.class);

    assertThat(rateLimiter.peek(two, "rolled-back").count()).isEqualTo(2);
  }

  @Test
  void 공개_요금_조회를_풀_크기의_네_배로_동시에_보내도_모두_정상_응답한다() throws Exception {
    fixtures.standardPrice("POOL-STD", Instant.now().minus(1, ChronoUnit.DAYS));
    int concurrent = POOL * 4;
    CyclicBarrier start = new CyclicBarrier(concurrent);
    List<Callable<Integer>> tasks = new ArrayList<>();
    for (int i = 0; i < concurrent; i++) {
      tasks.add(
          () -> {
            await(start);
            return mockMvc
                .perform(get("/api/public/pricing"))
                .andReturn()
                .getResponse()
                .getStatus();
          });
    }

    List<Integer> statuses = runAll(tasks, Duration.ofSeconds(30));

    assertThat(statuses).hasSize(concurrent).containsOnly(200);
  }

  private static void await(CyclicBarrier barrier) {
    try {
      barrier.await(10, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static <T> List<T> runAll(List<Callable<T>> tasks, Duration limit) throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> task : tasks) {
        futures.add(executor.submit(task));
      }
      List<T> results = new ArrayList<>();
      long deadline = System.nanoTime() + limit.toNanos();
      for (Future<T> future : futures) {
        results.add(future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
      }
      return results;
    } finally {
      executor.shutdownNow();
    }
  }
}
