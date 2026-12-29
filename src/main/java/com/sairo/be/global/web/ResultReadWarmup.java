package com.sairo.be.global.web;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 2)
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
public class ResultReadWarmup implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(ResultReadWarmup.class);
  static final int ROWS = 100;
  static final String SQL =
      """
      SELECT g AS id, '예열 고객 ' || g AS name, 'warmup-' || g AS code,
             g % 2 = 0 AS active, (g % 100)::int AS position,
             CASE WHEN g % 3 > 0 THEN g END AS optional_id,
             CASE WHEN g % 4 > 0 THEN (g % 50)::int END AS optional_count,
             (g * 1000)::numeric(15, 2) AS amount,
             date '2026-01-01' + (g % 365)::int AS day,
             CASE WHEN g % 5 > 0 THEN timestamptz '2026-01-01 09:00+09' + g * interval '1 hour' END
                 AS changed_at,
             timestamptz '2026-01-01 09:00+09' + g * interval '1 minute' AS created_at,
             CAST(lpad(to_hex(g), 32, '0') AS uuid) AS token
      FROM generate_series(CAST(:from AS bigint), CAST(:from AS bigint) + :rows - 1) g
      """;

  enum State {
    ACTIVE,
    CLOSED
  }

  record Item(
      long id,
      String name,
      String code,
      State state,
      int position,
      Long optionalId,
      Integer optionalCount,
      BigDecimal amount,
      LocalDate day,
      Instant changedAt,
      OffsetDateTime createdAt,
      UUID token) {}

  record Page(List<Item> content, int page, int size, boolean hasNext, String nextCursor) {}

  record Result(int rounds, long rows, long bytes) {}

  private final ApplicationContext context;
  private final JdbcClient jdbcClient;
  private final ObjectMapper objectMapper;
  private final String runtimeMode;
  private final Duration budget;

  public ResultReadWarmup(
      ApplicationContext context,
      JdbcClient jdbcClient,
      ObjectMapper objectMapper,
      @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode,
      @Value("${sairo.warmup.read-budget:PT4S}") Duration budget) {
    this.context = context;
    this.jdbcClient = jdbcClient;
    this.objectMapper = objectMapper;
    this.runtimeMode = runtimeMode;
    this.budget = budget;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (budget.isZero()
        || "OPERATOR".equalsIgnoreCase(runtimeMode.strip())
        || !(context instanceof WebServerApplicationContext web)
        || web.getWebServer() == null) {
      return;
    }
    long started = System.nanoTime();
    try {
      Result result = warm();
      log.info(
          "조회 결과 예열 완료: {}바퀴, {}행, {}ms",
          result.rounds(),
          result.rows(),
          Duration.ofNanos(System.nanoTime() - started).toMillis());
    } catch (RuntimeException e) {
      log.warn("조회 결과 예열을 마치지 못했습니다. 원인={}", e.getClass().getSimpleName());
    }
  }

  Result warm() {
    long deadline = System.nanoTime() + budget.toNanos();
    int rounds = 0;
    long rows = 0;
    long bytes = 0;
    do {
      List<Item> items = read(1L + rounds * ROWS);
      bytes += objectMapper.writeValueAsBytes(new Page(items, rounds, ROWS, true, "warmup")).length;
      rows += items.size();
      rounds++;
    } while (System.nanoTime() < deadline);
    return new Result(rounds, rows, bytes);
  }

  List<Item> read(long from) {
    return jdbcClient
        .sql(SQL)
        .param("from", from)
        .param("rows", ROWS)
        .query((rs, rowNum) -> item(rs))
        .list();
  }

  private static Item item(ResultSet rs) throws SQLException {
    Timestamp changedAt = rs.getTimestamp("changed_at");
    return new Item(
        rs.getLong("id"),
        rs.getString("name"),
        rs.getString("code"),
        rs.getBoolean("active") ? State.ACTIVE : State.CLOSED,
        rs.getInt("position"),
        rs.getObject("optional_id", Long.class),
        rs.getObject("optional_count", Integer.class),
        rs.getBigDecimal("amount"),
        rs.getObject("day", LocalDate.class),
        changedAt == null ? null : changedAt.toInstant(),
        rs.getObject("created_at", OffsetDateTime.class),
        rs.getObject("token", UUID.class));
  }
}
