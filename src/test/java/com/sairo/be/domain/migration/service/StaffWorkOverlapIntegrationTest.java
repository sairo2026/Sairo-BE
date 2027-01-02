package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.repository.BulkJobRepository.Item;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class StaffWorkOverlapIntegrationTest extends ImportIntegrationTestBase {

  private static final class Crash extends Error {
    private Crash() {
      super("합성 중단", null, false, false);
    }
  }

  @MockitoSpyBean private ImportRunTransactions transactions;
  @MockitoSpyBean private BulkJobProcessor processor;
  @Autowired private ImportRunResumer resumer;
  @Autowired private BulkJobRunner runner;
  @Autowired private StaffWorkPoller poller;

  private void onSecondRow(Answer<?> answer) {
    ImportRunTransactions target = AopTestUtils.getUltimateTargetObject(transactions);
    doAnswer(answer)
        .when(target)
        .writeRow(any(), any(), any(), any(), eq(3), anyBoolean(), any(), any());
  }

  private void onSecondItem(Answer<?> answer) {
    BulkJobProcessor target = AopTestUtils.getUltimateTargetObject(processor);
    doAnswer(answer).when(target).processItem(any(), any(), anyInt(), secondItem());
  }

  private static Item secondItem() {
    return argThat(item -> item != null && item.itemNo() == 2);
  }

  private static Answer<Object> firstTime(Runnable step) {
    AtomicBoolean used = new AtomicBoolean();
    return invocation -> {
      if (used.compareAndSet(false, true)) {
        step.run();
      }
      return invocation.callRealMethod();
    };
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(60, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private void assertImportedOnce(long batch, int rows) {
    assertThat(batchStatus(batch)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(rows);
    assertThat(count("import_record_link")).isEqualTo(rows);
    assertThat(count("import_row_result")).isEqualTo(rows);
    assertThat(count("entity_lifecycle_event")).isEqualTo(rows);
  }

  @Test
  void 두_실행자가_겹쳐도_가져오기_줄은_한_번만_저장하고_옛_실행자는_멈춘다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyCustomerBatch(cookie, "C-1,가람,,,", "C-2,나래,,,", "C-3,다온,,,");
    CountDownLatch paused = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    onSecondRow(
        firstTime(
            () -> {
              paused.countDown();
              await(release);
            }));
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<JsonNode> old = pool.submit(() -> executeBatch(cookie, batch));
      try {
        await(paused);
        assertThat(count("customer")).isEqualTo(1);
        assertThat(resumer.resume(Duration.ZERO)).isEqualTo(1);
        assertImportedOnce(batch, 3);
      } finally {
        release.countDown();
      }
      old.get(60, TimeUnit.SECONDS);
    }
    assertImportedOnce(batch, 3);
    ImportRunTransactions target = AopTestUtils.getUltimateTargetObject(transactions);
    verify(target, times(2))
        .writeRow(any(), any(), any(), any(), eq(3), anyBoolean(), any(), any());
    verify(target, times(1))
        .writeRow(any(), any(), any(), any(), eq(4), anyBoolean(), any(), any());
  }

  @Test
  void 가져오는_중에_권한이_회수되면_남은_줄을_저장하지_않고_이유를_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long batch = readyCustomerBatch(member, "C-1,가람,,,", "C-2,나래,,,", "C-3,다온,,,");
    onSecondRow(firstTime(() -> elsewhere(() -> revoke(boss, agent))));

    executeBatch(member, batch);

    assertThat(batchStatus(batch)).isEqualTo("FAILED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM import_batch WHERE id = ?", String.class, batch))
        .isEqualTo(ImportRunTransactions.PERMISSION_REVOKED);
    assertThat(count("customer")).isEqualTo(1);
    assertThat(count("import_row_result")).isEqualTo(1);
  }

  private static void elsewhere(Runnable step) {
    CompletableFuture.runAsync(step).join();
  }

  private void revoke(Cookie boss, TestData.Staff staff) {
    try {
      mockMvc
          .perform(
              jsonPutAs(
                  "/api/import-permissions/" + staff.membership().getId(),
                  "{\"allowed\":false}",
                  boss,
                  null))
          .andExpect(status().isOk());
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private long drafts(Cookie cookie) throws Exception {
    long batch = readyPropertyBatch(cookie, "P-1,가람,,,,,,", "P-2,나래,,,,,,", "P-3,다온,,,,,,");
    executeBatch(cookie, batch);
    jdbcTemplate.update("UPDATE property SET address = '시험로 ' || id");
    return batch;
  }

  private static String activation(long batch) {
    return "{\"kind\":\"PROPERTY_ACTIVATE\",\"selection\":{\"type\":\"IMPORT_BATCH\",\"batchId\":"
        + batch
        + "}}";
  }

  private JsonNode created(Cookie cookie, String body) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(jsonPostAs("/api/bulk-jobs", body, cookie))
            .andExpect(status().isCreated())
            .andReturn());
  }

  private JsonNode job(Cookie cookie, long id) throws Exception {
    return AuthFlowSupport.json(
        mockMvc
            .perform(authedGet("/api/bulk-jobs/" + id, cookie))
            .andExpect(status().isOk())
            .andReturn());
  }

  private void holdLock(String until) {
    jdbcTemplate.update(
        "INSERT INTO shedlock (name, lock_until, locked_at, locked_by)"
            + " VALUES ('staff-work-bulk-job', "
            + until
            + ", now(), '다른 서버') ON CONFLICT (name) DO UPDATE SET lock_until = "
            + until);
  }

  private void forgetHeartbeat() {
    jdbcTemplate.update("UPDATE bulk_job SET updated_at = now() - interval '10 minutes'");
  }

  private void assertActivatedOnce(JsonNode job, int runs) {
    assertThat(job.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(job.get("succeeded").asInt()).isEqualTo(3);
    assertThat(job.get("failed").asInt()).isZero();
    assertThat(jdbcTemplate.queryForObject("SELECT run_token FROM bulk_job", Integer.class))
        .isEqualTo(runs);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM property p JOIN bulk_job_item i ON i.target_id = p.id"
                    + " WHERE p.registration_stage = 'ACTIVE' AND p.version = i.target_version + 1",
                Long.class))
        .isEqualTo(3);
  }

  @Test
  void 두_실행자가_겹쳐도_일괄_작업_항목은_한_번만_바꾸고_옛_실행자는_멈춘다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = drafts(cookie);
    CountDownLatch paused = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    onSecondItem(
        firstTime(
            () -> {
              paused.countDown();
              await(release);
            }));
    long id;
    try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
      Future<JsonNode> old = pool.submit(() -> created(cookie, activation(batch)));
      try {
        await(paused);
        id = jdbcTemplate.queryForObject("SELECT id FROM bulk_job", Long.class);
        runner.dispatch(id);
        assertThat(job(cookie, id).get("processed").asInt()).isEqualTo(1);
        forgetHeartbeat();
        runner.dispatch(id);
        assertActivatedOnce(job(cookie, id), 2);
      } finally {
        release.countDown();
      }
      old.get(60, TimeUnit.SECONDS);
    }
    assertActivatedOnce(job(cookie, id), 2);
  }

  @Test
  void 처리하다_죽은_작업은_주기_처리가_남은_항목만_이어서_끝낸다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = drafts(cookie);
    onSecondItem(
        firstTime(
            () -> {
              throw new Crash();
            }));
    long id = created(cookie, activation(batch)).get("jobId").longValue();
    JsonNode dead = job(cookie, id);
    assertThat(dead.get("status").asString()).isEqualTo("RUNNING");
    assertThat(dead.get("succeeded").asInt()).isEqualTo(1);
    poller.poll();
    assertThat(job(cookie, id).get("succeeded").asInt()).isEqualTo(1);

    forgetHeartbeat();
    holdLock("now() + interval '1 minute'");
    poller.poll();
    assertThat(job(cookie, id).get("succeeded").asInt()).isEqualTo(1);

    holdLock("now() - interval '1 second'");
    poller.poll();

    assertActivatedOnce(job(cookie, id), 2);
  }

  @Test
  void 일괄_작업_중에_권한이_회수되면_남은_항목을_두고_이유를_남긴다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie boss = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long batch = drafts(member);
    onSecondItem(firstTime(() -> elsewhere(() -> revoke(boss, agent))));

    long id = created(member, activation(batch)).get("jobId").longValue();

    JsonNode stopped = job(boss, id);
    assertThat(stopped.get("status").asString()).isEqualTo("FAILED");
    assertThat(stopped.get("failureReason").asString()).isEqualTo("PERMISSION_REVOKED");
    assertThat(stopped.get("succeeded").asInt()).isEqualTo(1);
    assertThat(stopped.get("unprocessed").asInt()).isEqualTo(2);
  }
}
