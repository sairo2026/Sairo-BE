package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportPropertyActivationRepository;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.ResultSet;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.migration.import-executor=async",
      "sairo.import.activation-undo-enabled=false"
    })
class ImportActivationMeasureIntegrationTest extends ImportIntegrationTestBase {

  private static final int ROWS = 10_000;
  private static final int OTHER_BATCHES = 100;
  private static final int OTHER_PROPERTIES = 200_000;
  private static final int OTHER_OFFICE_LINKS = 200_000;
  private static final Path REPORT = Path.of("build", "measure.txt");

  @MockitoSpyBean private ImportPropertyActivationRepository activations;
  @Autowired private OfficeMembershipLock officeLock;
  @Autowired private TransactionTemplate transactions;

  private final long[] spent = new long[ROWS + 1];
  private final long[] stamped = new long[ROWS + 1];
  private final AtomicInteger recorded = new AtomicInteger();
  private volatile long explaining;

  private static synchronized void note(String text) {
    try {
      Files.createDirectories(REPORT.getParent());
      Files.writeString(REPORT, text + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static double ms(long nanos) {
    return Math.round(nanos / 10_000.0) / 100.0;
  }

  private static String spread(List<Long> nanos) {
    if (nanos.isEmpty()) {
      return "n=0";
    }
    long[] sorted = nanos.stream().mapToLong(Long::longValue).sorted().toArray();
    return "n=%d p50=%sms p95=%sms max=%sms"
        .formatted(
            sorted.length,
            ms(sorted[sorted.length / 2]),
            ms(sorted[Math.min(sorted.length - 1, sorted.length * 95 / 100)]),
            ms(sorted[sorted.length - 1]));
  }

  private void seedLinks(long office, long member, int from, int to) {
    jdbcTemplate.update(
        """
        WITH made AS (
          INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system,
              target_type, file_object_key, file_name, row_count, succeeded_count, failed_count,
              status, executed_at, cancellable_until)
          SELECT ?, ?, '합성', 'PROPERTY', 'k', 'f.csv', 10000, 10000, 0, 'COMPLETED',
                 now() - interval '90 days', now() - interval '90 days' + interval '24 hours'
            FROM generate_series(CAST(? AS int), CAST(? AS int))
          RETURNING id)
        INSERT INTO import_record_link (batch_id, office_id, source_system, source_type,
            source_id, target_entity_type, target_entity_id)
        SELECT made.id, ?, '합성', 'PROPERTY', 'S-' || made.id || '-' || n, 'PROPERTY',
               900000000000 + made.id * 100000 + n
          FROM made CROSS JOIN generate_series(1, 10000) n
        """,
        office,
        member,
        from,
        to,
        office);
  }

  private void explain(
      String label, long office, long batch, long property, long version, List<String> fields) {
    long started = System.nanoTime();
    String head =
        "UPDATE import_record_link SET saved_values = coalesce(saved_values, CAST('{}' AS jsonb))"
            + " || jsonb_build_object('activation', jsonb_strip_nulls(jsonb_build_object("
            + "'version', CAST($1 AS bigint), 'fields', to_jsonb(string_to_array($2, ',')),"
            + " 'address', CAST($3 AS text)))) WHERE ";
    String current =
        head
            + "office_id = $4 AND batch_id = $5 AND source_type = 'PROPERTY'"
            + " AND target_entity_type = 'PROPERTY' AND target_entity_id = $6";
    String byId = head + "id = $4";
    String values = version + ", '" + String.join(",", fields) + "', NULL, ";
    jdbcTemplate.execute(
        (ConnectionCallback<Void>)
            connection -> {
              Savepoint before = connection.setSavepoint();
              try (Statement statement = connection.createStatement()) {
                statement.execute(
                    "PREPARE measure_current(bigint, text, text, bigint, bigint, bigint) AS "
                        + current);
                statement.execute("PREPARE measure_id(bigint, text, text, bigint) AS " + byId);
                for (String mode : new String[] {"force_custom_plan", "force_generic_plan"}) {
                  statement.execute("SET LOCAL plan_cache_mode = " + mode);
                  note("== " + label + " " + mode);
                  print(
                      statement,
                      "EXPLAIN (ANALYZE, BUFFERS) EXECUTE measure_current("
                          + values
                          + office
                          + ", "
                          + batch
                          + ", "
                          + property
                          + ")");
                }
                note("== " + label + " 비교: 200건을 한 번에 찾기");
                print(
                    statement,
                    "EXPLAIN (ANALYZE, BUFFERS) SELECT l.target_entity_id, l.id FROM"
                        + " import_record_link l WHERE l.office_id = "
                        + office
                        + " AND l.batch_id = "
                        + batch
                        + " AND l.source_type = 'PROPERTY' AND l.target_entity_type = 'PROPERTY'"
                        + " AND l.target_entity_id = ANY (ARRAY(SELECT generate_series("
                        + property
                        + "::bigint, "
                        + (property + 199)
                        + "::bigint)))");
                long link;
                try (ResultSet row =
                    statement.executeQuery(
                        "SELECT id FROM import_record_link WHERE batch_id = "
                            + batch
                            + " AND target_entity_id = "
                            + property)) {
                  row.next();
                  link = row.getLong(1);
                }
                note("== " + label + " 비교: 연결 번호로 저장");
                print(
                    statement,
                    "EXPLAIN (ANALYZE, BUFFERS) EXECUTE measure_id(" + values + link + ")");
                statement.execute("DEALLOCATE measure_current");
                statement.execute("DEALLOCATE measure_id");
              }
              connection.rollback(before);
              return null;
            });
    explaining += System.nanoTime() - started;
  }

  private static void print(Statement statement, String sql) throws java.sql.SQLException {
    try (ResultSet plan = statement.executeQuery(sql)) {
      while (plan.next()) {
        note("   " + plan.getString(1));
      }
    }
  }

  private void tableState(String label) {
    note(
        label
            + " "
            + jdbcTemplate.queryForMap(
                "SELECT pg_relation_size('import_record_link') / 8192 AS heap_pages,"
                    + " pg_relation_size('ix_import_record_link_batch') / 8192 AS index_pages,"
                    + " (SELECT count(*) FROM import_record_link) AS links,"
                    + " (SELECT count(*) FROM property) AS properties,"
                    + " s.n_tup_upd, s.n_tup_hot_upd, s.n_dead_tup, s.autovacuum_count"
                    + " FROM pg_stat_user_tables s WHERE s.relname = 'import_record_link'"));
  }

  private static void timed(
      Map<String, List<Long>> times, Map<String, String> errors, String name, Callable<?> work) {
    long started = System.nanoTime();
    try {
      work.call();
      times.computeIfAbsent(name, key -> new ArrayList<>()).add(System.nanoTime() - started);
    } catch (Exception | AssertionError exception) {
      errors.merge(
          name, "1 " + exception.getClass().getSimpleName(), (first, next) -> first + "+1");
    }
  }

  private void sample(
      Map<String, List<Long>> times,
      Map<String, String> errors,
      Cookie same,
      Cookie other,
      long office,
      long batch,
      long category) {
    timed(
        times,
        errors,
        "같은 사무소 배타 잠금",
        () -> {
          transactions.executeWithoutResult(tx -> officeLock.lockExclusive(office));
          return null;
        });
    timed(times, errors, "같은 사무소 매물 등록", () -> createProperty(same, "측정매물", category));
    timed(times, errors, "다른 사무소 매물 등록", () -> createProperty(other, "측정매물", category));
    timed(
        times,
        errors,
        "같은 묶음 활성화 목록",
        () ->
            mockMvc
                .perform(authedGet("/api/import-batches/" + batch + "/property-activation", same))
                .andExpect(status().isOk())
                .andReturn());
    timed(
        times,
        errors,
        "같은 묶음 쓰기 잠금",
        () -> {
          transactions.executeWithoutResult(
              tx ->
                  jdbcTemplate.queryForList(
                      "SELECT id FROM import_batch WHERE id = ? FOR UPDATE", batch));
          return null;
        });
  }

  private static void report(
      String label, Map<String, List<Long>> times, Map<String, String> errors) {
    times.forEach((name, values) -> note(label + " " + name + " " + spread(values)));
    errors.forEach((name, text) -> note(label + " 실패 " + name + " " + text));
  }

  @Test
  void 만_줄_묶음_전체_활성화의_시간과_읽은_쪽_수를_잰다() throws Exception {
    Files.deleteIfExists(REPORT);
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var stranger = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    Cookie otherCookie = cookieOf(stranger);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    long category = categoryIdOf("APARTMENT");
    seedLinks(office, member, 1, OTHER_BATCHES / 2);

    long started = System.nanoTime();
    long batch =
        readyPropertyBatch(
            cookie,
            IntStream.rangeClosed(1, ROWS)
                .mapToObj(i -> "P-" + i + ",합성초안" + i + ",,,,,,")
                .toArray(String[]::new));
    executeBatch(cookie, batch);
    while ("EXECUTING".equals(batchStatus(batch))) {
      Thread.sleep(500);
    }
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    note("가져오기 준비와 저장 " + ms(System.nanoTime() - started) + "ms");

    seedLinks(office, member, OTHER_BATCHES / 2 + 1, OTHER_BATCHES);
    seedLinks(
        stranger.office().getId(), stranger.membership().getId(), 1, OTHER_OFFICE_LINKS / 10_000);
    jdbcTemplate.update(
        "UPDATE property SET address = '시험로 ' || id WHERE office_id = ?"
            + " AND registration_stage = 'DRAFT'",
        office);
    jdbcTemplate.update(
        """
        INSERT INTO property (office_id, category_id, name, address, occupancy_status,
                              managing_membership_id, registration_stage)
        SELECT ?, ?, '기존매물 ' || g, '가상로 ' || g, 'VACANT', ?, 'ACTIVE'
          FROM generate_series(1, ?) g
        """,
        office,
        category,
        member,
        OTHER_PROPERTIES);
    jdbcTemplate.execute("VACUUM ANALYZE import_record_link");
    jdbcTemplate.execute("VACUUM ANALYZE property");
    tableState("작업 전");

    Map<String, List<Long>> quiet = new LinkedHashMap<>();
    Map<String, String> quietErrors = new LinkedHashMap<>();
    for (int i = 0; i < 30; i++) {
      sample(quiet, quietErrors, cookie, otherCookie, office, batch, category);
    }
    report("작업 전", quiet, quietErrors);

    ImportPropertyActivationRepository target = AopTestUtils.getUltimateTargetObject(activations);
    doAnswer(
            invocation -> {
              int no = recorded.incrementAndGet();
              if (no == 1 || no == ROWS / 2 || no == ROWS) {
                explain(
                    no + "번째",
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(2),
                    invocation.getArgument(3),
                    invocation.getArgument(4));
              }
              long begun = System.nanoTime();
              Object result = invocation.callRealMethod();
              stamped[no] = System.nanoTime();
              spent[no] = stamped[no] - begun;
              return result;
            })
        .when(target)
        .recordActivation(anyLong(), anyLong(), anyLong(), anyLong(), any(), any());

    AtomicBoolean running = new AtomicBoolean(true);
    AtomicInteger busiest = new AtomicInteger();
    AtomicInteger waiting = new AtomicInteger();
    Map<String, List<Long>> busy = new LinkedHashMap<>();
    Map<String, String> busyErrors = new LinkedHashMap<>();
    HikariDataSource pool = jdbcTemplate.getDataSource().unwrap(HikariDataSource.class);

    long begun = System.nanoTime();
    long job =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/bulk-jobs",
                            "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":"
                                + "{\"type\":\"IMPORT_BATCH\",\"batchId\":"
                                + batch
                                + "}}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("jobId")
            .longValue();
    note("작업 만들기 응답 " + ms(System.nanoTime() - begun) + "ms");
    CompletableFuture<Void> others =
        CompletableFuture.runAsync(
            () -> {
              while (running.get()) {
                sample(busy, busyErrors, cookie, otherCookie, office, batch, category);
                pause(200);
              }
            });
    CompletableFuture<Void> connections =
        CompletableFuture.runAsync(
            () -> {
              while (running.get()) {
                busiest.accumulateAndGet(
                    pool.getHikariPoolMXBean().getActiveConnections(), Math::max);
                waiting.accumulateAndGet(
                    pool.getHikariPoolMXBean().getThreadsAwaitingConnection(), Math::max);
                pause(20);
              }
            });
    String state;
    do {
      Thread.sleep(500);
      state =
          jdbcTemplate.queryForObject(
              "SELECT status FROM bulk_job WHERE id = ?", String.class, job);
    } while (List.of("PENDING", "RUNNING").contains(state)
        && System.nanoTime() - begun < 1_800_000_000_000L);
    long total = System.nanoTime() - begun;
    running.set(false);
    others.join();
    connections.join();

    note(
        "작업 상태 "
            + state
            + " "
            + jdbcTemplate.queryForMap(
                "SELECT total_count, succeeded_count, unchanged_count, failed_count,"
                    + " extract(epoch FROM finished_at - created_at) AS seconds FROM bulk_job"
                    + " WHERE id = ?",
                job));
    note("전체 " + ms(total) + "ms, 실행 계획을 뽑은 시간 " + ms(explaining) + "ms");
    note("활성화 기록 합계 " + ms(Arrays.stream(spent).sum()) + "ms, 횟수 " + recorded.get());
    for (int from = 1; from <= recorded.get(); from += 1_000) {
      int to = Math.min(from + 999, recorded.get());
      long sum = Arrays.stream(spent, from, to + 1).sum();
      note(
          "%d~%d번째 기록 평균 %sms, 구간 전체 %sms"
              .formatted(from, to, ms(sum / (to - from + 1)), ms(stamped[to] - stamped[from])));
    }
    note("첫 기록 " + ms(spent[1]) + "ms, 마지막 기록 " + ms(spent[recorded.get()]) + "ms");
    note("연결 최대 " + busiest + "/" + pool.getMaximumPoolSize() + ", 연결 대기 최대 " + waiting);
    report("작업 중", busy, busyErrors);
    tableState("작업 뒤");

    assertThat(state).isEqualTo("COMPLETED");
    assertThat(recorded.get()).isEqualTo(ROWS);
  }

  private static void pause(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
    }
  }
}
