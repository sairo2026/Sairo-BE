package com.sairo.be.global.web;

import com.sairo.be.global.support.IndependentTransactions;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
public class ResultReadWarmup {

  static final int ROWS = 100;
  private static final String SELECT =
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
      FROM generate_series
      """;

  static final String REPEATED_SQL =
      SELECT + "(CAST(:from AS bigint), CAST(:from AS bigint) + :rows - 1) g";

  static String freshSql(long from) {
    return SELECT + "(" + from + "::bigint, " + from + "::bigint + :rows - 1) g";
  }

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

  private final JdbcClient jdbcClient;
  private final IndependentTransactions independent;
  private final ObjectMapper objectMapper;

  public ResultReadWarmup(
      JdbcClient jdbcClient, IndependentTransactions independent, ObjectMapper objectMapper) {
    this.jdbcClient = jdbcClient;
    this.independent = independent;
    this.objectMapper = objectMapper;
  }

  void round(int round, int timeoutSeconds) {
    if (round == 0) {
      independent.call(client -> client.sql("SELECT 1").query(Integer.class).single());
    }
    long from = 1L + (long) round * ROWS;
    int rows = round % 3 == 0 ? ROWS : round % 3 == 1 ? 25 : 1;
    write(read(freshSql(from), from, rows, timeoutSeconds), round);
    write(read(REPEATED_SQL, from, rows, timeoutSeconds), round);
  }

  List<Item> read(String sql, long from, int rows, int timeoutSeconds) {
    var query = jdbcClient.sql(sql).withQueryTimeout(timeoutSeconds).param("rows", rows);
    if (sql.equals(REPEATED_SQL)) {
      query = query.param("from", from);
    }
    return query.query((rs, rowNum) -> item(rs)).list();
  }

  private void write(List<Item> items, int round) {
    List<Item> content =
        items.stream()
            .filter(item -> item.id() > 0)
            .sorted(Comparator.comparing(Item::day).thenComparing(Item::id))
            .toList();
    objectMapper.writeValue(
        OutputStream.nullOutputStream(),
        new Page(content, round, items.size(), items.size() == ROWS, "warmup"));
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
