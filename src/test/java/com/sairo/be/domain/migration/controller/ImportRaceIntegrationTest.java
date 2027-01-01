package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.domain.migration.service.BulkJobRunner;
import com.sairo.be.domain.migration.service.ImportPermissions;
import com.sairo.be.domain.migration.service.ImportWriteGate;
import com.sairo.be.domain.migration.service.PropertyManagerLinker;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.settlement.repository.SettlementMetricRepository;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.InMemoryObjectStorage;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportRaceIntegrationTest extends ImportIntegrationTestBase {

  @MockitoSpyBean private BulkJobRunner runner;
  @MockitoSpyBean private PropertyManagerLinker linker;
  @MockitoSpyBean private ImportSessionRepository sessionRows;
  @MockitoSpyBean private ImportUploadRepository uploadRows;
  @MockitoSpyBean private SettlementMetricRepository metrics;
  @MockitoSpyBean private ImportWriteGate gate;
  @Autowired private OfficeMembershipLock officeLock;
  @Autowired private ImportPermissions permissions;
  @MockitoSpyBean private InMemoryObjectStorage storage;
  @Autowired private TransactionTemplate transactions;

  private List<Long> properties(Cookie cookie, int count) throws Exception {
    List<Long> ids = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      ids.add(createProperty(cookie, "합성매물" + index, categoryIdOf("APARTMENT")));
    }
    return ids;
  }

  private long queuedAssignment(Cookie cookie, long manager, List<Long> ids, int versionOffset)
      throws Exception {
    doNothing().when(runner).dispatch(anyLong());
    String items =
        ids.stream()
            .map(
                id ->
                    "{\"id\":" + id + ",\"version\":" + (propertyVersion(id) + versionOffset) + "}")
            .collect(java.util.stream.Collectors.joining(","));
    long job =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/bulk-jobs",
                            "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":"
                                + manager
                                + ",\"selection\":{\"type\":\"ITEMS\",\"items\":["
                                + items
                                + "]}}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("jobId")
            .longValue();
    doCallRealMethod().when(runner).dispatch(anyLong());
    return job;
  }

  private long assignedTo(long manager) {
    Long count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM property WHERE managing_membership_id = ?", Long.class, manager);
    return count == null ? -1 : count;
  }

  private String jobState(long job) {
    return jdbcTemplate.queryForObject(
        "SELECT concat_ws(' ', status, failure_reason, succeeded_count, failed_count,"
            + " conflict_count) FROM bulk_job WHERE id = ?",
        String.class,
        job);
  }

  @Test
  void 실제와_다른_버전으로_만든_작업은_뒤에_버전이_같아져도_덮어쓰지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long requested = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    long edited = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    Cookie cookie = cookieOf(owner);
    List<Long> ids = properties(cookie, 1);
    long job = queuedAssignment(cookie, requested, ids, 1);
    jdbcTemplate.update(
        "UPDATE property SET managing_membership_id = ?, version = version + 1 WHERE id = ?",
        edited,
        ids.getFirst());

    runner.dispatch(job);

    assertThat(assignedTo(edited)).isEqualTo(1);
    assertThat(assignedTo(requested)).isZero();
    assertThat(jobState(job)).isEqualTo("COMPLETED 0 1 1");
  }

  @Test
  void 실제보다_낮은_버전도_만들_때_충돌로_정하고_맞는_항목만_처리한다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long requested = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    Cookie cookie = cookieOf(owner);
    List<Long> ids = properties(cookie, 2);
    jdbcTemplate.update("UPDATE property SET version = 5 WHERE id = ?", ids.getFirst());
    doNothing().when(runner).dispatch(anyLong());
    long job =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/bulk-jobs",
                            "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":"
                                + requested
                                + ",\"selection\":{\"type\":\"ITEMS\",\"items\":[{\"id\":"
                                + ids.get(0)
                                + ",\"version\":4},{\"id\":"
                                + ids.get(1)
                                + ",\"version\":"
                                + propertyVersion(ids.get(1))
                                + "}]}}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("jobId")
            .longValue();
    assertThat(jobState(job)).isEqualTo("PENDING 0 1 1");
    doCallRealMethod().when(runner).dispatch(anyLong());

    runner.dispatch(job);

    assertThat(jobState(job)).isEqualTo("COMPLETED 1 1 1");
    assertThat(assignedTo(requested)).isEqualTo(1);
  }

  @Test
  void 만들_때_없던_대상은_실패로_정하고_나중에_같은_번호가_생겨도_바꾸지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long requested = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    Cookie cookie = cookieOf(owner);
    long next = properties(cookie, 1).getFirst() + 1;
    doNothing().when(runner).dispatch(anyLong());
    long job =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/bulk-jobs",
                            "{\"kind\":\"PROPERTY_ASSIGN\",\"managingMembershipId\":"
                                + requested
                                + ",\"selection\":{\"type\":\"ITEMS\",\"items\":[{\"id\":"
                                + next
                                + ",\"version\":1}]}}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("jobId")
            .longValue();
    doCallRealMethod().when(runner).dispatch(anyLong());
    assertThat(properties(cookie, 1)).containsExactly(next);
    assertThat(propertyVersion(next)).isEqualTo(1);

    runner.dispatch(job);

    assertThat(assignedTo(requested)).isZero();
    assertThat(jobState(job)).isEqualTo("COMPLETED 0 1 1");
    assertError(
        mockMvc.perform(jsonPostAs("/api/bulk-jobs/" + job + "/retry", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertThat(assignedTo(requested)).isZero();
  }

  private static final String CONTRACT_HEADER =
      "매물번호,거래유형,계약일,보증금(만원),잔금일,시작일,만기일,임대인,임차인,종료여부,해지일";

  private static final String CONTRACT_MAPPING =
      "{\"sourceSystem\":\"양셀\",\"mappings\":["
          + String.join(
              ",",
              map("매물번호", "contractPropertySourceId"),
              map("거래유형", "contractDealType"),
              map("계약일", "contractSignedDate"),
              map("보증금(만원)", "contractDepositAmount"),
              map("잔금일", "contractBalanceDueDate"),
              map("시작일", "contractLeaseStartDate"),
              map("만기일", "contractLeaseEndDate"),
              map("임대인", "contractSellerName"),
              map("임차인", "contractBuyerName"),
              map("종료여부", "contractEnded"),
              map("해지일", "contractEndedDate"))
          + "]}";

  private static String map(String column, String field) {
    return "{\"sourceColumn\":\"" + column + "\",\"targetField\":\"" + field + "\"}";
  }

  private static String contract(
      String property, LocalDate signed, LocalDate start, LocalDate last, LocalDate ended) {
    return String.join(
        ",",
        property,
        "전세",
        signed.toString(),
        "20000",
        start.toString(),
        start.toString(),
        last.toString(),
        "홍길동",
        "박임차",
        ended == null ? "아니오" : "예",
        ended == null ? "" : ended.toString());
  }

  private long readyContracts(Cookie cookie, String... rows) throws Exception {
    long batch = uploadBatch(cookie, "계약.csv", csvWith(CONTRACT_HEADER, rows), "CONTRACT");
    confirmMapping(cookie, batch, CONTRACT_MAPPING);
    return batch;
  }

  private void importProperties(Cookie cookie) throws Exception {
    executeBatch(
        cookie, readyPropertyBatch(cookie, "P1,첫째,서울 합성로 1,101호,,,,", "P2,둘째,서울 합성로 2,201호,,,,"));
  }

  @Test
  void 원본_번호가_없는_같은_종료_계약을_동시에_가져와도_하나만_만든다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importProperties(cookie);
    LocalDate today = TimeRules.displayDate(Instant.now());
    String row =
        contract(
            "P1",
            today.minusDays(900),
            today.minusDays(880),
            today.minusDays(150),
            today.minusDays(150));
    long first = readyContracts(cookie, row);
    long second = readyContracts(cookie, row);
    AtomicInteger started = new AtomicInteger();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              if (started.incrementAndGet() == 1) {
                CompletableFuture.runAsync(() -> execute(cookie, second)).join();
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .requireUnchanged(anyLong(), any());

    executeBatch(cookie, first);

    assertThat(started).hasValue(2);
    assertThat(batchStatus(second)).isEqualTo("COMPLETED");
    assertThat(count("contract")).isEqualTo(1);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT concat_ws(' ', result, skip_reason) FROM import_row_result"
                    + " WHERE batch_id IN (?, ?) ORDER BY batch_id",
                String.class,
                first,
                second))
        .containsExactly("SKIPPED DUPLICATE_EXISTING", "SUCCEEDED");
  }

  @Test
  void 실패한_줄을_다시_저장한_뒤_응답만_실패하면_성공을_실패로_덮어쓰지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyPropertyBatch(cookie, "R-1,다시처리,가상로 1,,,,,");
    AtomicInteger started = new AtomicInteger();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              if (started.incrementAndGet() == 1) {
                throw new QueryTimeoutException("시험용 저장 실패");
              }
              TransactionSynchronizationManager.registerSynchronization(
                  new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                      throw new DataAccessResourceFailureException("시험용 응답 유실");
                    }
                  });
              return invocation.callRealMethod();
            })
        .when(target)
        .requireUnchanged(anyLong(), any());
    executeBatch(cookie, batch);
    assertThat(rowResults(batch)).containsExactly("FAILED");

    mockMvc
        .perform(jsonPostAs("/api/import-batches/" + batch + "/retry-failed", "", cookie))
        .andExpect(status().isOk());

    assertThat(started).hasValue(2);
    assertThat(count("property")).isEqualTo(1);
    assertThat(rowResults(batch)).containsExactly("SUCCEEDED");
    assertThat(detail(cookie, batch).get("counts").get("failed").asInt()).isZero();
  }

  private List<String> rowResults(long batch) {
    return jdbcTemplate.queryForList(
        "SELECT concat_ws(' ', result, skip_reason) FROM import_row_result WHERE batch_id = ?"
            + " ORDER BY source_row_number",
        String.class,
        batch);
  }

  @Test
  void 실행_중인_묶음의_원본_대조도_이미_실패한_줄을_0건으로_보이지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyCustomerBatch(cookie, "C-1,,,,", "C-2,가람,,,");
    List<String> seen = new ArrayList<>();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              seen.add(
                  CompletableFuture.supplyAsync(
                          () -> {
                            try {
                              JsonNode report =
                                  AuthFlowSupport.json(
                                      mockMvc
                                          .perform(
                                              authedGet(
                                                  "/api/import-batches/"
                                                      + batch
                                                      + "/reconciliation",
                                                  cookie))
                                          .andExpect(status().isOk())
                                          .andReturn());
                              return report.get("executed")
                                  + " "
                                  + report.get("matched")
                                  + " "
                                  + report.get("rows").get("failed")
                                  + " "
                                  + report.get("rows").get("unprocessed");
                            } catch (Exception exception) {
                              throw new IllegalStateException(exception);
                            }
                          })
                      .join());
              return invocation.callRealMethod();
            })
        .when(target)
        .requireUnchanged(anyLong(), any());

    executeBatch(cookie, batch);

    assertThat(seen).containsExactly("false false 1 1");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 8})
  void 원본_번호가_없는_같은_고객을_두_묶음이_동시에_가져와도_한_번만_만든다(int rows) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    String[] lines = new String[rows];
    for (int index = 0; index < rows; index++) {
      lines[index] = ",합성고객" + index + ",010-0000-100" + index + ",,";
    }
    long first = readyCustomerBatch(cookie, lines);
    long second = readyCustomerBatch(cookie, lines);
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      List<Future<?>> running =
          transactions.execute(
              tx -> {
                for (int index = 0; index < rows; index++) {
                  jdbcTemplate.queryForList(
                      "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                      "import-customer:"
                          + owner.office().getId()
                          + ":합성고객"
                          + index
                          + "|0100000100"
                          + index);
                }
                List<Future<?>> started =
                    List.of(
                        pool.submit(() -> execute(cookie, first)),
                        pool.submit(() -> execute(cookie, second)));
                awaitWaiting(backend(), "%pg_advisory_xact_lock%", 2);
                return started;
              });
      for (Future<?> each : running) {
        each.get(60, TimeUnit.SECONDS);
      }
    }

    assertThat(count("customer")).isEqualTo(rows);
    List<String> results = new ArrayList<>(rowResults(first));
    results.addAll(rowResults(second));
    assertThat(results)
        .hasSize(rows * 2)
        .containsOnly("SUCCEEDED", "SKIPPED DUPLICATE_EXISTING")
        .filteredOn("SUCCEEDED"::equals)
        .hasSize(rows);
  }

  private int backend() {
    return jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
  }

  private long waitingOn(int blocker, String query) {
    return CompletableFuture.supplyAsync(
            () ->
                jdbcTemplate.queryForObject(
                    """
                    WITH RECURSIVE waiting(pid) AS (
                      SELECT a.pid FROM pg_stat_activity a
                       WHERE ? = ANY(pg_blocking_pids(a.pid))
                      UNION
                      SELECT a.pid FROM waiting w
                        JOIN pg_stat_activity a ON w.pid = ANY(pg_blocking_pids(a.pid)))
                    SELECT count(*) FROM waiting JOIN pg_stat_activity a USING (pid)
                     WHERE a.query ILIKE ?
                    """,
                    Long.class,
                    blocker,
                    query))
        .join();
  }

  private void awaitWaiting(int blocker, String query, int sessions) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(20))
        .until(() -> waitingOn(blocker, query) >= sessions);
  }

  @Test
  void 삭제된_매물의_원본을_두_묶음이_동시에_다시_가져와도_하나만_만든다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String row = "P-1,주소 없는 매물,,,,,,";
    executeBatch(cookie, readyPropertyBatch(cookie, row));
    long deleted = jdbcTemplate.queryForObject("SELECT id FROM property", Long.class);
    mockMvc
        .perform(deleteAs("/api/properties/" + deleted, cookie))
        .andExpect(status().isNoContent());
    long first = readyPropertyBatch(cookie, row);
    long second = readyPropertyBatch(cookie, row);
    AtomicInteger started = new AtomicInteger();
    List<Future<?>> others = new ArrayList<>();
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
      doAnswer(
              invocation -> {
                if (started.incrementAndGet() == 1) {
                  others.add(pool.submit(() -> execute(cookie, second)));
                  awaitWaiting(backend(), "%DELETE FROM import_record_link%", 1);
                }
                return invocation.callRealMethod();
              })
          .when(target)
          .requireUnchanged(anyLong(), any());

      executeBatch(cookie, first);
      for (Future<?> other : others) {
        other.get(60, TimeUnit.SECONDS);
      }
    }

    assertThat(others).hasSize(1);
    assertThat(rowResults(first)).containsExactly("SUCCEEDED");
    assertThat(rowResults(second)).containsExactly("SKIPPED ALREADY_IMPORTED");
    assertThat(count("property")).isEqualTo(1);
    assertThat(count("import_record_link")).isEqualTo(1);
  }

  @Test
  void 같은_고객을_찾은_직후_다른_묶음의_취소로_지워지면_건너뛰지_않고_저장한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long earlier = readyCustomerBatch(cookie, ",가람,010-0000-2000,,");
    long batch = readyCustomerBatch(cookie, ",나래,010-0000-2001,,", ",가람,010-0000-2000,,");
    AtomicInteger started = new AtomicInteger();
    List<Future<?>> others = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
      doAnswer(
              invocation -> {
                int call = started.incrementAndGet();
                if (call == 1) {
                  pool.submit(() -> execute(cookie, earlier)).get(60, TimeUnit.SECONDS);
                } else if (call == 3) {
                  CompletableFuture<Integer> blocker = new CompletableFuture<>();
                  others.add(
                      pool.submit(() -> cancelWhileImportWaits(cookie, earlier, pool, blocker)));
                  awaitWaiting(blocker.get(20, TimeUnit.SECONDS), "%FROM customer%FOR UPDATE%", 1);
                }
                return invocation.callRealMethod();
              })
          .when(target)
          .requireUnchanged(anyLong(), any());

      executeBatch(cookie, batch);
      for (Future<?> other : others) {
        other.get(60, TimeUnit.SECONDS);
      }
    }

    assertThat(started).hasValue(4);
    assertThat(batchStatus(earlier)).isEqualTo("CANCELLED");
    assertThat(rowResults(batch)).containsExactly("SUCCEEDED", "SUCCEEDED");
    assertThat(jdbcTemplate.queryForList("SELECT name FROM customer ORDER BY name", String.class))
        .containsExactly("가람", "나래");
  }

  private void cancelWhileImportWaits(
      Cookie cookie, long batch, ExecutorService pool, CompletableFuture<Integer> blocker) {
    Future<?> cancelled =
        transactions.execute(
            tx -> {
              jdbcTemplate.queryForList("SELECT id FROM customer WHERE name = '가람' FOR UPDATE");
              blocker.complete(backend());
              Future<?> started = pool.submit(() -> cancel(cookie, batch));
              awaitWaiting(backend(), "%FROM customer%FOR UPDATE%", 2);
              return started;
            });
    try {
      cancelled.get(60, TimeUnit.SECONDS);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  @Test
  void 중복_고객을_기다리는_사이_병합되고_그_묶음이_취소돼도_서로_기다리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long earlier =
        readyCustomerBatch(
            cookie, ",가람,010-0000-2000,,", ",나래,010-0000-2001,,", ",다온,010-0000-2002,,");
    long batch = readyCustomerBatch(cookie, ",나래,010-0000-2001,,");
    AtomicInteger started = new AtomicInteger();
    List<Future<?>> others = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
      doAnswer(
              invocation -> {
                if (started.incrementAndGet() == 1) {
                  pool.submit(() -> execute(cookie, earlier)).get(60, TimeUnit.SECONDS);
                  CompletableFuture<Integer> locked = new CompletableFuture<>();
                  others.add(
                      pool.submit(
                          () ->
                              mergeWhileBothWait(
                                  cookie, earlier, owner.membership().getId(), pool, locked)));
                  locked.get(20, TimeUnit.SECONDS);
                }
                return invocation.callRealMethod();
              })
          .when(target)
          .requireUnchanged(anyLong(), any());

      executeBatch(cookie, batch);
      for (Future<?> other : others) {
        other.get(60, TimeUnit.SECONDS);
      }
    }

    assertThat(others).hasSize(1);
    assertThat(batchStatus(earlier)).isEqualTo("CANCELLED");
    assertThat(rowResults(batch)).containsExactly("SKIPPED DUPLICATE_EXISTING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT c.name FROM import_row_result r JOIN customer c ON c.id ="
                    + " r.matched_entity_id WHERE r.batch_id = ?",
                String.class,
                batch))
        .isEqualTo("가람");
    assertThat(jdbcTemplate.queryForList("SELECT name FROM customer ORDER BY name", String.class))
        .containsExactly("가람", "나래");
  }

  private void mergeWhileBothWait(
      Cookie cookie,
      long batch,
      long member,
      ExecutorService pool,
      CompletableFuture<Integer> locked) {
    Future<?> cancelled =
        transactions.execute(
            tx -> {
              List<Long> ids =
                  jdbcTemplate.queryForList(
                      "SELECT id FROM customer WHERE name IN ('가람', '나래') ORDER BY name FOR UPDATE",
                      Long.class);
              locked.complete(backend());
              Future<?> started = pool.submit(() -> cancel(cookie, batch));
              awaitWaiting(backend(), "%FROM customer%FOR UPDATE%", 2);
              jdbcTemplate.update(
                  "INSERT INTO customer_merge_log (primary_customer_id, merged_customer_id,"
                      + " executed_by_membership_id) VALUES (?, ?, ?)",
                  ids.get(0),
                  ids.get(1),
                  member);
              jdbcTemplate.update(
                  "UPDATE customer SET version = version + 1 WHERE name IN ('가람', '나래')");
              return started;
            });
    try {
      cancelled.get(60, TimeUnit.SECONDS);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  @Test
  void 실패와_건너뛴_줄도_사무소를_먼저_잠그고_직원을_확인한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    executeBatch(cookie, readyCustomerBatch(cookie, "C-1,가람,,,"));
    long batch = readyCustomerBatch(cookie, "C-0,,,,", "C-1,가람,,,", "C-2,나래,,,");
    List<String> seen = new ArrayList<>();
    ImportWriteGate target = AopTestUtils.getUltimateTargetObject(gate);
    doAnswer(
            invocation -> {
              String name = TransactionSynchronizationManager.getCurrentTransactionName();
              if (name != null && name.contains("ImportRunTransactions")) {
                seen.add(
                    name.substring(name.lastIndexOf('.') + 1)
                        + " "
                        + jdbcTemplate.queryForObject(
                            "SELECT count(*) > 0 FROM pg_locks WHERE locktype = 'advisory'"
                                + " AND granted AND pid = pg_backend_pid()",
                            Boolean.class));
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .require(any(), any());

    executeBatch(cookie, batch);

    assertThat(rowResults(batch))
        .containsExactly("FAILED", "SKIPPED ALREADY_IMPORTED", "SUCCEEDED");
    assertThat(seen).containsExactly("recordFailure true", "recordSkipped true", "writeRow true");
  }

  @Test
  void 중복으로_본_고객의_연락처가_그_사이_바뀌었으면_건너뛰지_않고_저장한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    executeBatch(cookie, readyCustomerBatch(cookie, ",가람,010-0000-2000,,"));
    long batch = readyCustomerBatch(cookie, ",나래,010-0000-2001,,", ",가람,010-0000-2000,,");
    AtomicInteger started = new AtomicInteger();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              if (started.incrementAndGet() == 1) {
                CompletableFuture.runAsync(
                        () ->
                            jdbcTemplate.update(
                                "UPDATE customer SET phone = '010-0000-9999',"
                                    + " version = version + 1 WHERE name = '가람'"))
                    .join();
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .requireUnchanged(anyLong(), any());

    executeBatch(cookie, batch);

    assertThat(rowResults(batch)).containsExactly("SUCCEEDED", "SUCCEEDED");
    assertThat(count("customer")).isEqualTo(3);
  }

  @ParameterizedTest
  @ValueSource(strings = {"SAVED", "SKIPPED", "FAILED"})
  void 줄의_결과를_남긴_뒤_응답만_실패하면_묶음을_실패로_남기지_않는다(String first) throws Exception {
    boolean skipped = "SKIPPED".equals(first);
    boolean failed = "FAILED".equals(first);
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String[] lines = new String[skipped ? 1 : failed ? 2 : 8];
    for (int index = 0; index < lines.length; index++) {
      lines[index] = "C-" + index + (failed && index == 0 ? ",,,," : ",합성고객" + index + ",,,");
    }
    if (skipped) {
      executeBatch(cookie, readyCustomerBatch(cookie, lines));
    }
    long batch = readyCustomerBatch(cookie, lines);
    AtomicInteger lost = new AtomicInteger();
    ImportWriteGate target = AopTestUtils.getUltimateTargetObject(gate);
    doAnswer(
            invocation -> {
              if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        if (!CompletableFuture.supplyAsync(() -> rowResults(batch)).join().isEmpty()
                            && lost.incrementAndGet() == 1) {
                          throw new DataAccessResourceFailureException("시험용 응답 유실");
                        }
                      }
                    });
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .require(any(), any());

    executeBatch(cookie, batch);

    assertThat(lost.get()).isPositive();
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    if (failed) {
      assertThat(rowResults(batch)).containsExactly("FAILED", "SUCCEEDED");
    } else {
      assertThat(rowResults(batch))
          .hasSize(lines.length)
          .containsOnly(skipped ? "SKIPPED ALREADY_IMPORTED" : "SUCCEEDED");
    }
    assertThat(count("customer")).isEqualTo(failed ? 1 : lines.length);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 대표가_직원을_바꾸는_동안_그_직원의_활성화와_되돌리기도_서로_기다리지_않는다(boolean undo) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long batch = readyPropertyBatch(member, "P-1,겹침확인,,,,,,");
    executeBatch(member, batch);
    long property = jdbcTemplate.queryForObject("SELECT id FROM property", Long.class);
    String url = "/api/import-batches/" + batch + "/property-activation";
    if (undo) {
      mockMvc
          .perform(jsonPostAs(url, activationBody(property, ",\"address\":\"가상로 1\""), member))
          .andExpect(jsonPath("$.items[0].status").value("ACTIVATED"));
    }
    String body = activationBody(property, undo ? "" : ",\"address\":\"가상로 1\"");
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> running =
          transactions.execute(
              tx -> {
                officeLock.lockExclusive(owner.office().getId());
                Future<ResultActions> started =
                    pool.submit(
                        () ->
                            mockMvc.perform(jsonPostAs(undo ? url + "/undo" : url, body, member)));
                int blocker = backend();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock(blocker, "%advisory%"));
                assertThat(started.isDone()).isFalse();
                jdbcTemplate.update(
                    "UPDATE office_membership SET role = role WHERE id = ?",
                    agent.membership().getId());
                return started;
              });
      running
          .get(60, TimeUnit.SECONDS)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items[0].status").value(undo ? "RESTORED" : "ACTIVATED"));
    }
  }

  private String activationBody(long property, String fields) {
    return "{\"confirm\":true,\"items\":[{\"propertyId\":"
        + property
        + ",\"version\":"
        + propertyVersion(property)
        + fields
        + "}]}";
  }

  @Test
  void 쓰기가_막힌_사무소의_목록은_되돌릴_수_없다고_보인다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = readyPropertyBatch(cookie, "P-1,읽기만,,,,,,");
    executeBatch(cookie, batch);
    long property = jdbcTemplate.queryForObject("SELECT id FROM property", Long.class);
    String url = "/api/import-batches/" + batch + "/property-activation";
    mockMvc
        .perform(jsonPostAs(url, activationBody(property, ",\"address\":\"가상로 1\""), cookie))
        .andExpect(jsonPath("$.items[0].status").value("ACTIVATED"));
    mockMvc.perform(authedGet(url, cookie)).andExpect(jsonPath("$.items[0].undoable").value(true));
    subscribe(owner);
    suspend(owner);

    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].undoable").value(false));
    assertError(
        mockMvc.perform(jsonPostAs(url + "/undo", activationBody(property, ""), cookie)),
        ErrorCode.OFFICE_WRITE_RESTRICTED);
  }

  private String draftItems() {
    return jdbcTemplate.queryForObject(
        "SELECT string_agg(json_build_object('id', id, 'version', version)::text, ',')"
            + " FROM property",
        String.class);
  }

  private String activation(String selection) {
    return "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"" + selection + "\",";
  }

  @ParameterizedTest
  @ValueSource(strings = {"IMPORT_BATCH", "ITEMS", "FILTER"})
  void 가져오기를_취소하면_기다리던_일괄_활성화는_남은_초안을_바꾸지_않고_다시_시도할_수도_없다(String selection) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyPropertyBatch(cookie, "P-1,고친초안,,,,,,", "P-2,그대로,,,,,,");
    executeBatch(cookie, batch);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
    jdbcTemplate.update("UPDATE property SET version = version + 1 WHERE name = '고친초안'");
    doNothing().when(runner).dispatch(anyLong());
    long job =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/bulk-jobs",
                            activation(selection)
                                + switch (selection) {
                                  case "IMPORT_BATCH" -> "\"batchId\":" + batch;
                                  case "FILTER" -> "\"property\":{\"registrationStage\":\"DRAFT\"}";
                                  default -> "\"items\":[" + draftItems() + "]";
                                }
                                + "}}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("jobId")
            .longValue();
    doCallRealMethod().when(runner).dispatch(anyLong());
    cancel(cookie, batch);

    runner.dispatch(job);

    boolean whole = "IMPORT_BATCH".equals(selection);
    assertThat(jobState(job))
        .isEqualTo(whole ? "FAILED IMPORT_CANCELLED 0 0 0" : "COMPLETED 0 2 2");
    mockMvc
        .perform(authedGet("/api/bulk-jobs/" + job, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.retryable").value(false));
    assertError(
        mockMvc.perform(jsonPostAs("/api/bulk-jobs/" + job + "/retry", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name || ':' || registration_stage FROM property", String.class))
        .containsExactly("고친초안:DRAFT");
    if (whole) {
      return;
    }
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT reason FROM bulk_job_item ORDER BY reason", String.class))
        .containsExactly("IMPORT_CANCELLED", "RESOURCE_NOT_FOUND");
    mockMvc
        .perform(
            jsonPostAs(
                "/api/bulk-jobs",
                activation("FILTER") + "\"property\":{\"registrationStage\":\"DRAFT\"}}}",
                cookie))
        .andExpect(status().isCreated());
    assertThat(jdbcTemplate.queryForObject("SELECT registration_stage FROM property", String.class))
        .isEqualTo("ACTIVE");
  }

  @Test
  void 취소가_기다리는_동안_만든_일괄_활성화도_남은_초안을_바꾸지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyPropertyBatch(cookie, "P-1,고친초안,,,,,,", "P-2,그대로,,,,,,");
    executeBatch(cookie, batch);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
    jdbcTemplate.update("UPDATE property SET version = version + 1 WHERE name = '고친초안'");
    String body = activation("ITEMS") + "\"items\":[" + draftItems() + "]}}";
    doNothing().when(runner).dispatch(anyLong());
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      Future<?> cancelled =
          transactions.execute(
              tx -> {
                jdbcTemplate.queryForList("SELECT id FROM property ORDER BY id FOR UPDATE");
                Future<?> started = pool.submit(() -> cancel(cookie, batch));
                awaitWaiting(backend(), "%FROM property%FOR UPDATE%", 1);
                try {
                  pool.submit(
                          () ->
                              mockMvc
                                  .perform(jsonPostAs("/api/bulk-jobs", body, cookie))
                                  .andExpect(status().isCreated()))
                      .get(20, TimeUnit.SECONDS);
                } catch (Exception exception) {
                  throw new IllegalStateException(exception);
                }
                return started;
              });
      cancelled.get(60, TimeUnit.SECONDS);
    }
    doCallRealMethod().when(runner).dispatch(anyLong());
    long job = jdbcTemplate.queryForObject("SELECT id FROM bulk_job", Long.class);

    runner.dispatch(job);

    assertThat(jobState(job)).isEqualTo("COMPLETED 0 2 2");
    assertThat(
            jdbcTemplate.queryForList(
                "SELECT name || ':' || registration_stage FROM property", String.class))
        .containsExactly("고친초안:DRAFT");
  }

  @Test
  void 대표가_직원을_바꾸는_동안_그_직원의_일괄_작업_재시도와_서로_기다리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long job = queuedAssignment(member, agent.membership().getId(), properties(member, 1), 0);
    jdbcTemplate.update(
        "UPDATE bulk_job SET status = 'FAILED', failure_reason = 'INTERNAL_ERROR',"
            + " finished_at = now() WHERE id = ?",
        job);
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> running =
          transactions.execute(
              tx -> {
                officeLock.lockExclusive(owner.office().getId());
                Future<ResultActions> started =
                    pool.submit(
                        () ->
                            mockMvc.perform(
                                jsonPostAs("/api/bulk-jobs/" + job + "/retry", "", member)));
                int blocker = backend();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock(blocker, "%advisory%"));
                assertThat(started.isDone()).isFalse();
                jdbcTemplate.update(
                    "UPDATE office_membership SET role = role WHERE id = ?",
                    agent.membership().getId());
                return started;
              });
      running.get(60, TimeUnit.SECONDS).andExpect(status().isOk());
    }
  }

  @Test
  void 중복으로_본_고객이_그_사이_취소로_지워졌으면_건너뛰지_않고_저장한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long earlier = readyCustomerBatch(cookie, "C-1,가람,,,");
    executeBatch(cookie, earlier);
    long batch = readyCustomerBatch(cookie, "C-2,나래,,,", "C-1,가람,,,");
    AtomicInteger started = new AtomicInteger();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              if (started.incrementAndGet() == 1) {
                CompletableFuture.runAsync(() -> cancel(cookie, earlier)).join();
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .requireUnchanged(anyLong(), any());

    executeBatch(cookie, batch);

    assertThat(batchStatus(earlier)).isEqualTo("CANCELLED");
    assertThat(rowResults(batch)).containsExactly("SUCCEEDED", "SUCCEEDED");
    assertThat(jdbcTemplate.queryForList("SELECT name FROM customer ORDER BY name", String.class))
        .containsExactly("가람", "나래");
  }

  private void cancel(Cookie cookie, long batch) {
    try {
      mockMvc
          .perform(jsonPostAs("/api/import-batches/" + batch + "/cancel", "", cookie))
          .andExpect(status().isOk());
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private void execute(Cookie cookie, long batch) {
    try {
      executeBatch(cookie, batch);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  @Test
  void 같은_달의_계약을_동시에_저장해도_저장된_결산에_모두_들어간다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    importProperties(cookie);
    YearMonth month = YearMonth.from(TimeRules.displayDate(Instant.now())).minusMonths(1);
    jdbcTemplate.update(
        "UPDATE office SET created_at = now() - interval '1 year' WHERE id = ?",
        owner.office().getId());
    mockMvc
        .perform(authedGet("/api/settlements/" + month, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.contractSignedCount").value(0));
    LocalDate day = month.atDay(10);
    long first = readyContracts(cookie, contract("P1", day, day, day.plusDays(5), day.plusDays(5)));
    long second =
        readyContracts(cookie, contract("P2", day, day, day.plusDays(5), day.plusDays(5)));
    AtomicInteger started = new AtomicInteger();
    SettlementMetricRepository target = AopTestUtils.getUltimateTargetObject(metrics);
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      List<Future<?>> other = new ArrayList<>();
      doAnswer(
              invocation -> {
                Object totals = invocation.callRealMethod();
                if (started.incrementAndGet() == 1) {
                  Future<?> running = pool.submit(() -> execute(cookie, second));
                  other.add(running);
                  int blocker = backend();
                  Awaitility.await()
                      .atMost(Duration.ofSeconds(20))
                      .until(() -> running.isDone() || waitingForLock(blocker, "%"));
                }
                return totals;
              })
          .when(target)
          .aggregateContracts(any());

      executeBatch(cookie, first);

      assertThat(other).hasSize(1);
      other.getFirst().get(60, TimeUnit.SECONDS);
    }

    assertThat(count("contract")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT contract_signed_count FROM monthly_settlement WHERE office_id = ?",
                Long.class,
                owner.office().getId()))
        .isEqualTo(2);
  }

  @Test
  void 가져오기를_취소하는_동안_직원이_고친_업무와_그_계약은_지우지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    importProperties(cookie);
    LocalDate today = TimeRules.displayDate(Instant.now());
    LocalDate start = today.plusDays(20);
    long batch =
        readyContracts(
            cookie,
            contract("P1", today.minusDays(10), start, today.plusDays(700), null),
            contract("P2", today.minusDays(10), start, today.plusDays(700), null));
    executeBatch(cookie, batch);
    List<Long> tasks =
        jdbcTemplate.queryForList(
            "SELECT id FROM task WHERE source_type = 'CONTRACT_BALANCE' ORDER BY id", Long.class);
    assertThat(tasks).hasSize(2);

    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<?> cancelling =
          transactions.execute(
              tx -> {
                jdbcTemplate.update(
                    "UPDATE task SET memo = '직원 메모', version = version + 1 WHERE id = ?",
                    tasks.getFirst());
                Future<?> running =
                    pool.submit(
                        () ->
                            mockMvc
                                .perform(
                                    jsonPostAs(
                                        "/api/import-batches/" + batch + "/cancel", "", cookie))
                                .andExpect(status().isOk())
                                .andExpect(jsonPath("$.cancelledCount").value(1))
                                .andExpect(
                                    jsonPath("$.notCancelled[0].reason").value("FOLLOW_UP_EDIT")));
                int blocker = backend();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> running.isDone() || waitingForLock(blocker, "%"));
                assertThat(running.isDone()).isFalse();
                return running;
              });
      assertThat(CompletableFuture.supplyAsync(() -> outcome(cancelling)).join()).isEmpty();
    }

    assertThat(jdbcTemplate.queryForList("SELECT memo FROM task", String.class))
        .containsExactly("직원 메모");
    assertThat(count("contract")).isEqualTo(1);
  }

  private static String outcome(Future<?> work) {
    try {
      work.get(60, TimeUnit.SECONDS);
      return "";
    } catch (Exception exception) {
      return String.valueOf(exception.getCause());
    }
  }

  private void fillSession(TestData.Staff staff, long session, int files) {
    jdbcTemplate.update(
        "INSERT INTO import_batch (office_id, uploaded_by_membership_id, source_system,"
            + " target_type, file_object_key, file_name, status, session_id)"
            + " SELECT ?, ?, '합성', 'CUSTOMER', 'k' || n, 'f.csv', 'UPLOADED', ?"
            + " FROM generate_series(1, ?) AS n",
        staff.office().getId(),
        staff.membership().getId(),
        session,
        files);
  }

  @Test
  void 큰_파일을_나누는_사이에_묶음이_차면_이백_장을_넘기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    byte[] content = customerCsv("C-1,가람,,,");
    JsonNode upload =
        AuthFlowSupport.json(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/import-uploads",
                        "{\"fileName\":\"고객.csv\",\"size\":"
                            + content.length
                            + ",\"sha256\":\""
                            + HmacSupport.sha256Hex(content)
                            + "\",\"targetType\":\"CUSTOMER\"}",
                        cookie))
                .andExpect(status().isCreated())
                .andReturn());
    String url = "/api/import-uploads/" + upload.get("uploadId").longValue();
    long session = upload.get("sessionId").longValue();
    fillSession(owner, session, 199);
    mockMvc
        .perform(
            put(url + "/parts/0")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(content)
                .cookie(cookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isNoContent());
    ImportUploadRepository target = AopTestUtils.getUltimateTargetObject(uploadRows);
    doAnswer(
            invocation -> {
              Object saved = invocation.callRealMethod();
              fillSession(owner, session, 1);
              return saved;
            })
        .when(target)
        .saveTotals(anyLong(), anyInt(), any(), anyInt(), anyInt(), any());

    mockMvc.perform(jsonPostAs(url + "/complete", "", cookie)).andExpect(status().isOk());

    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(jsonPath("$.status").value("FAILED"))
        .andExpect(jsonPath("$.failureCode").value("TOO_LARGE"));
    assertThat(count("import_batch")).isEqualTo(200);
  }

  @Test
  void 묶음의_마지막_자리에_올린_파일은_같은_멱등_키로_다시_보내도_그대로_돌려준다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long session =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    fillSession(owner, session, 199);
    long first = addWithKey(cookie, session, "4f9c2c1e-6a53-4f0e-9d0a-3c1b5a7e8d21");

    assertThat(addWithKey(cookie, session, "4f9c2c1e-6a53-4f0e-9d0a-3c1b5a7e8d21"))
        .isEqualTo(first);

    assertThat(count("import_batch")).isEqualTo(200);
  }

  private long addWithKey(Cookie cookie, long session, String key) throws Exception {
    return AuthFlowSupport.json(
            mockMvc
                .perform(
                    multipart("/api/import-batches")
                        .file(
                            new MockMultipartFile(
                                "file", "고객.csv", "text/csv", customerCsv("C-1,가람,,,")))
                        .param("targetType", "CUSTOMER")
                        .param("sessionId", String.valueOf(session))
                        .header("Idempotency-Key", key)
                        .cookie(cookie)
                        .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .andExpect(status().isOk())
                .andReturn())
        .get("batchId")
        .longValue();
  }

  private void subscribe(TestData.Staff staff) {
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'ACTIVE')",
        staff.office().getId());
  }

  private void suspend(TestData.Staff staff) {
    jdbcTemplate.update(
        "UPDATE subscription SET status = 'SUSPENDED' WHERE office_id = ?", staff.office().getId());
  }

  private void restrictWhileWaiting(
      TestData.Staff staff, String lock, String waiting, Callable<?> work) throws Exception {
    subscribe(staff);
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<?> running =
          transactions.execute(
              tx -> {
                jdbcTemplate.queryForList(lock);
                Future<?> started = pool.submit(work);
                int blocker = backend();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock(blocker, waiting));
                assertThat(started.isDone()).isFalse();
                CompletableFuture.runAsync(() -> suspend(staff)).join();
                return started;
              });
      running.get(60, TimeUnit.SECONDS);
    }
  }

  private boolean waitingForLock(int blocker, String query) {
    return waitingOn(blocker, query) > 0;
  }

  @Test
  void 일괄_작업_도중_쓰기가_막히면_이미_시작한_항목_하나만_저장하고_다음부터_멈춘다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long manager = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    Cookie cookie = cookieOf(owner);
    List<Long> ids = properties(cookie, 4);
    long job = queuedAssignment(cookie, manager, ids, 0);

    restrictWhileWaiting(
        owner,
        "SELECT id FROM property WHERE id = " + ids.getFirst() + " FOR UPDATE",
        "%property%",
        () -> {
          runner.dispatch(job);
          return null;
        });

    assertThat(jobState(job)).isEqualTo("FAILED OFFICE_WRITE_RESTRICTED 1 0 0");
    assertThat(assignedTo(manager)).isEqualTo(1);
  }

  @Test
  void 가져오기_도중_쓰기가_막히면_이미_시작한_줄_하나만_저장하고_다음부터_멈춘다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = readyCustomerBatch(cookie, "C-1,가람,,,", "C-2,나래,,,", "C-3,다온,,,", "C-4,라온,,,");

    subscribe(owner);
    AtomicInteger started = new AtomicInteger();
    PropertyManagerLinker target = AopTestUtils.getUltimateTargetObject(linker);
    doAnswer(
            invocation -> {
              if (started.incrementAndGet() == 1) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                CompletableFuture.runAsync(() -> suspend(owner)).join();
              }
              return invocation.callRealMethod();
            })
        .when(target)
        .requireUnchanged(anyLong(), any());

    executeBatch(cookie, batch);

    assertThat(started).hasValue(1);
    assertThat(count("customer")).isEqualTo(1);
    assertThat(count("import_row_result")).isEqualTo(1);
    assertThat(batchStatus(batch)).isEqualTo("FAILED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM import_batch WHERE id = ?", String.class, batch))
        .startsWith("사무소가 읽기만 가능한 상태라 멈췄습니다.");
  }

  @Test
  void 대표가_직원을_바꾸는_동안_그_직원의_가져오기와_서로_기다리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long batch = readyCustomerBatch(member, "C-1,가람,,,");
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<?> running =
          transactions.execute(
              tx -> {
                officeLock.lockExclusive(owner.office().getId());
                Future<?> started = pool.submit(() -> executeBatch(member, batch));
                int blocker = backend();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock(blocker, "%"));
                assertThat(started.isDone()).isFalse();
                jdbcTemplate.update(
                    "UPDATE office_membership SET role = role WHERE id = ?",
                    agent.membership().getId());
                return started;
              });
      running.get(60, TimeUnit.SECONDS);
    }
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(1);
  }

  private void saveRow(TestData.Staff staff, long batch, int row) {
    jdbcTemplate.update(
        "INSERT INTO import_row_result (batch_id, office_id, source_row_number, result)"
            + " VALUES (?, ?, ?, 'SUCCEEDED')",
        batch,
        staff.office().getId(),
        row);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void 묶음_조회_도중_권한을_회수하면_이미_읽은_목록과_상세도_반환하지_않는다(boolean detail) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie member = cookieOf(agent);
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/import-sessions", "{}", member))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    ImportSessionRepository target = AopTestUtils.getUltimateTargetObject(sessionRows);
    doAnswer(
            invocation -> {
              Object totals = invocation.callRealMethod();
              CompletableFuture.runAsync(
                      () -> permissions.set(owner.principal(), agent.membership().getId(), false))
                  .get(10, TimeUnit.SECONDS);
              return totals;
            })
        .when(target)
        .totals(anyList());

    String url = detail ? "/api/import-sessions/" + id : "/api/import-sessions";
    assertError(mockMvc.perform(authedGet(url, member)), ErrorCode.FORBIDDEN);
  }

  @Test
  void 묶음_상세의_파일별_건수와_합계는_같은_시점의_값이다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long session =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    long batch =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        multipart("/api/import-batches")
                            .file(
                                new MockMultipartFile(
                                    "file",
                                    "고객.csv",
                                    "text/csv",
                                    customerCsv("C-1,가람,,,", "C-2,나래,,,")))
                            .param("targetType", "CUSTOMER")
                            .param("sessionId", String.valueOf(session))
                            .cookie(cookie)
                            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("batchId")
            .longValue();
    forceStatus(batch, "EXECUTING");
    saveRow(owner, batch, 2);
    ImportSessionRepository target = AopTestUtils.getUltimateTargetObject(sessionRows);
    doAnswer(
            invocation -> {
              CompletableFuture.runAsync(() -> saveRow(owner, batch, 3)).join();
              return invocation.callRealMethod();
            })
        .when(target)
        .totals(anyList());

    JsonNode view =
        AuthFlowSupport.json(
            mockMvc
                .perform(authedGet("/api/import-sessions/" + session, cookie))
                .andExpect(status().isOk())
                .andReturn());

    assertThat(count("import_row_result")).isEqualTo(2);
    assertThat(view.get("files").get(0).get("batch").get("succeededCount").asInt()).isEqualTo(1);
    assertThat(view.get("summary").get("succeededRows").asInt()).isEqualTo(1);
  }

  @Test
  void 사람이_주소를_고치는_중에_되돌리기를_눌러도_고친_주소를_덮지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyPropertyBatch(cookie, "P-1,겹침확인,,,,,,");
    executeBatch(cookie, batch);
    long property = jdbcTemplate.queryForObject("SELECT id FROM property", Long.class);
    String url = "/api/import-batches/" + batch + "/property-activation";
    mockMvc
        .perform(
            jsonPostAs(
                url,
                "{\"confirm\":true,\"items\":[{\"propertyId\":"
                    + property
                    + ",\"version\":"
                    + propertyVersion(property)
                    + ",\"address\":\"가상로 1\"}]}",
                cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].status").value("ACTIVATED"));
    String undo =
        "{\"confirm\":true,\"items\":[{\"propertyId\":"
            + property
            + ",\"version\":"
            + propertyVersion(property)
            + "}]}";
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<ResultActions> undone =
          transactions.execute(
              tx -> {
                jdbcTemplate.update(
                    "UPDATE property SET address = '직접 고친 주소', version = version + 1"
                        + " WHERE id = ?",
                    property);
                Future<ResultActions> started =
                    pool.submit(() -> mockMvc.perform(jsonPostAs(url + "/undo", undo, cookie)));
                int blocker = backend();
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock(blocker, "%property%"));
                assertThat(started.isDone()).isFalse();
                return started;
              });
      undone
          .get(60, TimeUnit.SECONDS)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items[0].status").value("VERSION_CONFLICT"));
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT registration_stage || ':' || address FROM property", String.class))
        .isEqualTo("ACTIVE:직접 고친 주소");
  }

  private String startUpload(Cookie cookie, byte[] content) throws Exception {
    return "/api/import-uploads/"
        + AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            "/api/import-uploads",
                            "{\"fileName\":\"고객.csv\",\"size\":"
                                + content.length
                                + ",\"sha256\":\""
                                + HmacSupport.sha256Hex(content)
                                + "\",\"targetType\":\"CUSTOMER\"}",
                            cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("uploadId")
            .longValue();
  }

  private ResultActions sendPart(Cookie cookie, String url, byte[] content) throws Exception {
    return mockMvc.perform(
        put(url + "/parts/0")
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .content(content)
            .cookie(cookie)
            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE));
  }

  @Test
  void 조각을_저장한_뒤_응답만_실패하면_파일을_지우지_않고_다시_보내면_이어서_끝낸다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    String url = startUpload(cookie, content);
    AtomicInteger saved = new AtomicInteger();
    ImportUploadRepository target = AopTestUtils.getUltimateTargetObject(uploadRows);
    doAnswer(
            invocation -> {
              Object result = invocation.callRealMethod();
              if (saved.incrementAndGet() == 1) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        throw new IllegalStateException("response lost");
                      }
                    });
              }
              return result;
            })
        .when(target)
        .insertPart(anyLong(), any(), any());

    sendPart(cookie, url, content).andExpect(status().is5xxServerError());

    String key =
        jdbcTemplate.queryForObject("SELECT object_key FROM import_upload_part", String.class);
    assertThat(storage.find(key)).isPresent();
    sendPart(cookie, url, content).andExpect(status().isNoContent());
    mockMvc.perform(jsonPostAs(url + "/complete", "", cookie)).andExpect(status().isOk());
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.createdRows").value(1));
    assertThat(saved).hasValue(1);
  }

  @Test
  void 확정하는_순간_연결이_끊기면_결과를_확인한_뒤에만_파일을_지우고_다시_시작하면_한_번만_등록한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    String url = startUpload(cookie, content);
    sendPart(cookie, url, content).andExpect(status().isNoContent());
    List<String> staged = new ArrayList<>();
    List<String> transactionIds = new ArrayList<>();
    List<String> resultsAtDeletion = new ArrayList<>();
    doAnswer(
            invocation -> {
              if (staged.contains(invocation.getArgument(0, String.class))) {
                resultsAtDeletion.add(
                    jdbcTemplate.queryForObject(
                        "SELECT pg_xact_status(CAST(? AS xid8))",
                        String.class,
                        transactionIds.getFirst()));
              }
              return invocation.callRealMethod();
            })
        .when(storage)
        .delete(anyString());
    ImportUploadRepository target = AopTestUtils.getUltimateTargetObject(uploadRows);
    doAnswer(
            invocation -> {
              Object result = invocation.callRealMethod();
              if (staged.isEmpty()) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void beforeCommit(boolean readOnly) {
                        staged.add(
                            jdbcTemplate.queryForObject(
                                "SELECT file_object_key FROM import_batch", String.class));
                        transactionIds.add(
                            jdbcTemplate.queryForObject(
                                "SELECT CAST(pg_current_xact_id() AS text)", String.class));
                        Integer backend =
                            jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);
                        assertThat(
                                CompletableFuture.supplyAsync(
                                        () ->
                                            jdbcTemplate.queryForObject(
                                                "SELECT pg_terminate_backend(?, 5000)",
                                                Boolean.class,
                                                backend))
                                    .join())
                            .isTrue();
                      }
                    });
              }
              return result;
            })
        .when(target)
        .advance(anyLong(), anyInt(), anyInt(), anyInt(), any());

    mockMvc.perform(jsonPostAs(url + "/complete", "", cookie)).andExpect(status().isOk());

    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(jsonPath("$.status").value("FAILED"))
        .andExpect(jsonPath("$.failureCode").value("INTERNAL_ERROR"))
        .andExpect(jsonPath("$.retryable").value(true));
    assertThat(staged).hasSize(1);
    assertThat(count("import_batch")).isZero();
    assertThat(resultsAtDeletion).containsExactly("aborted");
    assertThat(storage.find(staged.getFirst())).isEmpty();
    assertThat(count("deletion_pending_object")).isZero();
    mockMvc.perform(jsonPostAs(url + "/complete", "", cookie)).andExpect(status().isOk());
    mockMvc.perform(authedGet(url, cookie)).andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(count("import_batch")).isOne();
  }

  @Test
  void 나눈_파일을_등록한_뒤_응답만_끊기면_파일을_지우지_않고_다시_시작해도_한_번만_등록한다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] content = customerCsv("C-1,가람,,,");
    String url = startUpload(cookie, content);
    sendPart(cookie, url, content).andExpect(status().isNoContent());
    AtomicInteger saved = new AtomicInteger();
    ImportUploadRepository target = AopTestUtils.getUltimateTargetObject(uploadRows);
    doAnswer(
            invocation -> {
              Object result = invocation.callRealMethod();
              if (saved.incrementAndGet() == 1) {
                TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                      @Override
                      public void afterCommit() {
                        throw new IllegalStateException("response lost");
                      }
                    });
              }
              return result;
            })
        .when(target)
        .advance(anyLong(), anyInt(), anyInt(), anyInt(), any());

    mockMvc.perform(jsonPostAs(url + "/complete", "", cookie)).andExpect(status().isOk());

    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(jsonPath("$.failureCode").value("INTERNAL_ERROR"))
        .andExpect(jsonPath("$.retryable").value(true));
    String key =
        jdbcTemplate.queryForObject("SELECT file_object_key FROM import_batch", String.class);
    assertThat(storage.find(key)).isPresent();
    assertThat(count("deletion_pending_object")).isZero();
    mockMvc.perform(jsonPostAs(url + "/complete", "", cookie)).andExpect(status().isOk());
    mockMvc.perform(authedGet(url, cookie)).andExpect(jsonPath("$.status").value("COMPLETED"));
    assertThat(count("import_batch")).isOne();
    assertThat(storage.find(key)).isPresent();
    assertThat(saved).hasValue(1);
  }
}
