package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.sairo.be.support.IntegrationTest;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
class ResultReadWarmupTest {

  @Autowired private JdbcClient jdbcClient;
  @Autowired private ObjectMapper objectMapper;

  @Test
  void 가상_행은_값이_있을_때와_없을_때를_모두_담고_두_질의의_결과가_같다() {
    ResultReadWarmup warmup = new ResultReadWarmup(jdbcClient, objectMapper);

    List<ResultReadWarmup.Item> items =
        warmup.read(ResultReadWarmup.freshSql(1), 1, ResultReadWarmup.ROWS, 5);

    assertThat(items).hasSize(ResultReadWarmup.ROWS);
    assertThat(items).extracting(ResultReadWarmup.Item::optionalId).contains((Long) null, 1L);
    assertThat(items).extracting(ResultReadWarmup.Item::optionalCount).contains((Integer) null, 1);
    assertThat(items).extracting(ResultReadWarmup.Item::changedAt).containsNull();
    assertThat(items).extracting(ResultReadWarmup.Item::token).doesNotContainNull();
    for (int repeat = 0; repeat < 8; repeat++) {
      assertThat(warmup.read(ResultReadWarmup.REPEATED_SQL, 1, ResultReadWarmup.ROWS, 5))
          .containsExactlyElementsOf(items);
    }
  }

  @Test
  void 바퀴마다_읽고_응답으로_바꾸는_일을_끝까지_마친다() {
    ResultReadWarmup warmup = new ResultReadWarmup(jdbcClient, objectMapper);

    for (int round = 0; round < 6; round++) {
      int current = round;
      assertThatCode(() -> warmup.round(current, System.nanoTime() + 5_000_000_000L))
          .doesNotThrowAnyException();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void 첫_조회_뒤에_마감이_지나거나_중단되면_두_번째_조회를_시작하지_않는다(boolean interrupted) {
    var calls = new AtomicInteger();
    long deadline = System.nanoTime() + (interrupted ? 60_000_000_000L : 1_000_000_000L);
    var warmup =
        new ResultReadWarmup(jdbcClient, objectMapper) {
          @Override
          List<Item> read(String sql, long from, int rows, int timeoutSeconds) {
            calls.incrementAndGet();
            assertThat(timeoutSeconds).isBetween(1, 10);
            if (interrupted) {
              Thread.currentThread().interrupt();
            } else {
              LockSupport.parkNanos(deadline - System.nanoTime());
              while (System.nanoTime() < deadline) {
                Thread.onSpinWait();
              }
            }
            return List.of();
          }
        };
    try {
      warmup.round(0, deadline);
    } finally {
      assertThat(Thread.interrupted()).isEqualTo(interrupted);
    }
    assertThat(calls).hasValue(1);
    warmup.round(1, System.nanoTime());
    assertThat(calls).hasValue(1);
  }

  @Test
  void 예열_질의는_어떤_표도_읽거나_쓰지_않는다() {
    for (String sql : List.of(ResultReadWarmup.REPEATED_SQL, ResultReadWarmup.freshSql(1))) {
      var query = jdbcClient.sql("EXPLAIN " + sql).param("rows", ResultReadWarmup.ROWS);
      if (sql.equals(ResultReadWarmup.REPEATED_SQL)) {
        query = query.param("from", 1L);
      }
      String plan = String.join("\n", query.query(String.class).list());

      assertThat(plan).contains("Function Scan on generate_series").doesNotContain("Seq Scan");
      assertThat(plan).doesNotContain("Index").doesNotContain("Insert").doesNotContain("Update");
    }
  }
}
