package com.sairo.be.perf;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;

@IntegrationTest
@Import(SqlRecordingConfiguration.class)
class PropertyGrowthIntegrationTest extends ImportIntegrationTestBase {

  private static final int ROWS = 10_000;
  private static final Path REPORT = Path.of("build/growth.txt");
  @Autowired private DataSource dataSource;

  @Test
  void 매물이_쌓일수록_어느_문장이_느려지는지_잰다() throws Exception {
    Cookie owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    run("예열", owner, 0, 1_000);
    for (int i = 1; i <= 5; i++) {
      owner = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      run("새 사무소 " + i, owner, 0, ROWS);
    }
    run("같은 사무소 2번째 파일", owner, ROWS, ROWS);
    run("같은 사무소 3번째 파일", owner, 2 * ROWS, ROWS);
    jdbcTemplate.execute("VACUUM ANALYZE");
    run("통계 갱신 뒤 같은 사무소", owner, 3 * ROWS, ROWS);
    run("통계 갱신 뒤 새 사무소", cookieOf(newStaff(OfficeMembershipRole.OWNER)), 0, ROWS);
  }

  private void run(String phase, Cookie cookie, int from, int rows) throws Exception {
    String[] data =
        IntStream.rangeClosed(from + 1, from + rows)
            .mapToObj(
                row ->
                    "P-%d,합성매물%d,합성시 시험구 견본로 %d,%d동 %d호,24.5,10,2027-03-01,공실"
                        .formatted(row, row, row / 200 + 1, row / 50 % 4 + 101, row % 50 + 101))
            .toArray(String[]::new);
    long batch = uploadBatch(cookie, "매물.csv", csvWith(PROPERTY_HEADER, data), "PROPERTY");
    confirmMapping(cookie, batch, PROPERTY_MAPPING);
    Map<String, long[]> tables = tables();
    Map<String, long[]> indexes = indexes();
    long collected = collected();
    SqlRecorder.Scenario scenario = SqlRecorder.begin(phase);
    long started = System.nanoTime();
    executeBatch(cookie, batch);
    long millis = (System.nanoTime() - started) / 1_000_000;
    SqlRecorder.end();
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    List<SqlRecorder.Stat> stats = scenario.byTotalTime();
    double sql = stats.stream().mapToDouble(SqlRecorder.Stat::totalMillis).sum();
    print(
        "%n== %s: 실행 %d ms, SQL %.0f ms, GC %d ms, 문장 %d개"
            .formatted(phase, millis, sql, collected() - collected, scenario.statementCount()));
    for (SqlRecorder.Stat stat : stats.stream().limit(10).toList()) {
      String text = stat.sql.replaceAll("\\s+", " ");
      print(
          "SQL %8.0f ms %6d회 최대 %6.1f | %s"
              .formatted(
                  stat.totalMillis(),
                  stat.count,
                  stat.maxMillis(),
                  text.substring(0, Math.min(170, text.length()))));
    }
    Thread.sleep(2_000);
    difference("표(순차 횟수, 순차로 읽은 줄, 색인으로 읽은 줄)", tables, tables());
    difference("색인(횟수, 읽은 항목, 가져온 줄)", indexes, indexes());
    for (SqlRecorder.Stat stat :
        stats.stream().filter(s -> SqlRecorder.explainable(s.sql)).limit(3).toList()) {
      print("계획 " + stat.sql.replaceAll("\\s+", " "));
      SqlRecorder.explain(dataSource, stat).forEach(PropertyGrowthIntegrationTest::print);
    }
  }

  private static long collected() {
    return ManagementFactory.getGarbageCollectorMXBeans().stream()
        .mapToLong(bean -> bean.getCollectionTime())
        .sum();
  }

  private Map<String, long[]> tables() {
    return counters(
        "SELECT relname, seq_scan, seq_tup_read, coalesce(idx_tup_fetch, 0)"
            + " FROM pg_stat_user_tables");
  }

  private Map<String, long[]> indexes() {
    return counters(
        "SELECT indexrelname, idx_scan, idx_tup_read, idx_tup_fetch FROM pg_stat_user_indexes");
  }

  private Map<String, long[]> counters(String sql) {
    Map<String, long[]> found = new LinkedHashMap<>();
    jdbcTemplate.query(
        sql,
        rs -> {
          found.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3), rs.getLong(4)});
        });
    return found;
  }

  private static void difference(
      String title, Map<String, long[]> before, Map<String, long[]> after) {
    print(title);
    after.entrySet().stream()
        .map(
            entry -> {
              long[] old = before.getOrDefault(entry.getKey(), new long[3]);
              long[] now = entry.getValue();
              return Map.entry(
                  entry.getKey(), new long[] {now[0] - old[0], now[1] - old[1], now[2] - old[2]});
            })
        .filter(entry -> entry.getValue()[1] > 0)
        .sorted(Comparator.comparingLong(entry -> -entry.getValue()[1]))
        .limit(8)
        .forEach(
            entry ->
                print(
                    "  %-50s %10d %14d %14d"
                        .formatted(
                            entry.getKey(),
                            entry.getValue()[0],
                            entry.getValue()[1],
                            entry.getValue()[2])));
  }

  private static void print(String line) {
    try {
      Files.writeString(REPORT, line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (java.io.IOException exception) {
      throw new java.io.UncheckedIOException(exception);
    }
  }
}
