package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.service.BulkJobRunner;
import com.sairo.be.domain.migration.service.PropertyManagerLinker;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportRaceIntegrationTest extends ImportIntegrationTestBase {

  @MockitoSpyBean private BulkJobRunner runner;
  @MockitoSpyBean private PropertyManagerLinker linker;
  @MockitoSpyBean private ImportSessionRepository sessionRows;
  @Autowired private OfficeMembershipLock officeLock;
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
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock(waiting));
                assertThat(started.isDone()).isFalse();
                CompletableFuture.runAsync(() -> suspend(staff)).join();
                return started;
              });
      running.get(60, TimeUnit.SECONDS);
    }
  }

  private boolean waitingForLock(String query) {
    return CompletableFuture.supplyAsync(
            () ->
                Boolean.TRUE.equals(
                    jdbcTemplate.queryForObject(
                        "SELECT EXISTS (SELECT FROM pg_stat_activity"
                            + " WHERE wait_event_type = 'Lock' AND query ILIKE ?)",
                        Boolean.class,
                        query)))
        .join();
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
                Awaitility.await()
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> started.isDone() || waitingForLock("%"));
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
}
