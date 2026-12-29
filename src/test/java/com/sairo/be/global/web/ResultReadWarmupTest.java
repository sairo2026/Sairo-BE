package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.ObjectMapper;

@IntegrationTest
class ResultReadWarmupTest {

  @Autowired private ApplicationContext context;
  @Autowired private JdbcClient jdbcClient;
  @Autowired private ObjectMapper objectMapper;

  @Test
  void 가상_행으로_값이_있을_때와_없을_때를_모두_읽고_응답으로_바꾼다() {
    ResultReadWarmup warmup = warmup();

    List<ResultReadWarmup.Item> items = warmup.read(1);
    ResultReadWarmup.Result result = warmup.warm();

    assertThat(items).hasSize(ResultReadWarmup.ROWS);
    assertThat(items).extracting(ResultReadWarmup.Item::optionalId).contains((Long) null, 1L);
    assertThat(items).extracting(ResultReadWarmup.Item::optionalCount).contains((Integer) null, 1);
    assertThat(items).extracting(ResultReadWarmup.Item::changedAt).containsNull();
    assertThat(items).extracting(ResultReadWarmup.Item::token).doesNotContainNull();
    assertThat(result.rounds()).isEqualTo(1);
    assertThat(result.rows()).isEqualTo(ResultReadWarmup.ROWS);
    assertThat(result.bytes()).isPositive();
  }

  @Test
  void 예열_질의는_어떤_표도_읽거나_쓰지_않는다() {
    String plan =
        String.join(
            "\n",
            jdbcClient
                .sql("EXPLAIN " + ResultReadWarmup.SQL)
                .param("from", 1L)
                .param("rows", ResultReadWarmup.ROWS)
                .query(String.class)
                .list());

    assertThat(plan).contains("Function Scan on generate_series").doesNotContain("Seq Scan");
    assertThat(plan).doesNotContain("Index").doesNotContain("Insert").doesNotContain("Update");
  }

  private ResultReadWarmup warmup() {
    return new ResultReadWarmup(context, jdbcClient, objectMapper, "LEGACY", Duration.ZERO);
  }
}
