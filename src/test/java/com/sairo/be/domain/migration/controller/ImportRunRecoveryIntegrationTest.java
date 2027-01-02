package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.service.ImportRunResumer;
import com.sairo.be.domain.migration.service.ImportRunTransactions;
import com.sairo.be.domain.migration.service.ImportStuckBatchRecovery;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportRunRecoveryIntegrationTest extends ImportIntegrationTestBase {

  private static final String BATCHES = "/api/import-batches";

  private static final class Crash extends Error {
    private Crash() {
      super("합성 중단", null, false, false);
    }
  }

  @MockitoSpyBean private ImportRunTransactions transactions;
  @Autowired private ImportRunResumer resumer;
  @Autowired private ImportBatchRepository batches;

  private long interrupted(Cookie cookie) throws Exception {
    return interrupted(cookie, "C");
  }

  private long interrupted(Cookie cookie, String prefix) throws Exception {
    String first = prefix + "-1,합성하나" + prefix + ",,,";
    String third = prefix + "-3,합성셋" + prefix + ",,,";
    ImportRunTransactions target = AopTestUtils.getUltimateTargetObject(transactions);
    long batch = readyCustomerBatch(cookie, first, prefix + "-2,,,,", third);
    doThrow(new Crash())
        .when(target)
        .writeRow(any(), any(), any(), any(), eq(4), anyBoolean(), any(), any());
    executeBatch(cookie, batch);
    doCallRealMethod()
        .when(target)
        .writeRow(any(), any(), any(), any(), eq(4), anyBoolean(), any(), any());
    assertThat(batchStatus(batch)).isEqualTo("EXECUTING");
    String key =
        jdbcTemplate.queryForObject(
            "SELECT file_object_key FROM import_batch WHERE id = ?", String.class, batch);
    objectStorage.put(
        key, customerCsv(first, prefix + "-2,합성둘" + prefix + ",,,", third), "text/csv");
    passTenMinutes(batch);
    return batch;
  }

  private void passTenMinutes(long batch) {
    jdbcTemplate.update(
        "UPDATE import_batch SET updated_at = updated_at - interval '10 minutes',"
            + " run_generation = run_generation - interval '10 minutes',"
            + " run_heartbeat_at = run_heartbeat_at - interval '10 minutes' WHERE id = ?",
        batch);
    jdbcTemplate.update(
        "UPDATE import_row_result SET updated_at = updated_at - interval '10 minutes'"
            + " WHERE batch_id = ?",
        batch);
  }

  private JsonNode listed(Cookie cookie, long batch) throws Exception {
    JsonNode items =
        AuthFlowSupport.json(
                mockMvc.perform(authedGet(BATCHES, cookie)).andExpect(status().isOk()).andReturn())
            .get("items");
    for (JsonNode item : items) {
      if (item.get("batchId").longValue() == batch) {
        return item;
      }
    }
    throw new AssertionError(batch);
  }

  private void assertSame(
      Cookie cookie, long batch, String status, int succeeded, int failed, int unprocessed)
      throws Exception {
    JsonNode item = listed(cookie, batch);
    JsonNode detail = detail(cookie, batch);
    JsonNode counts = detail.get("counts");
    assertThat(item.get("status").asString()).isEqualTo(status);
    assertThat(detail.get("status").asString()).isEqualTo(status);
    assertThat(item.get("succeededCount").intValue()).isEqualTo(succeeded);
    assertThat(counts.get("succeeded").intValue()).isEqualTo(succeeded);
    assertThat(item.get("failedCount").intValue()).isEqualTo(failed);
    assertThat(counts.get("failed").intValue()).isEqualTo(failed);
    assertThat(item.get("unprocessedCount").intValue()).isEqualTo(unprocessed);
    assertThat(counts.get("unprocessed").intValue()).isEqualTo(unprocessed);
    assertThat(item.get("retryable").booleanValue())
        .isEqualTo(detail.get("retryable").booleanValue());
  }

  @Test
  void 진행_표시가_끊긴_실행은_남은_줄부터_이어서_끝내고_중복을_만들지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = interrupted(cookie);
    assertSame(cookie, batch, "EXECUTING", 1, 1, 1);

    assertThat(resumer.resume()).isEqualTo(1);

    assertSame(cookie, batch, "COMPLETED", 3, 0, 0);
    assertThat(count("customer")).isEqualTo(3);
    assertThat(count("import_row_result")).isEqualTo(3);
    assertThat(count("import_record_link")).isEqualTo(3);
    assertThat(resumer.resume()).isZero();
  }

  @Test
  void 묶음_실행_중에_서버가_다시_켜져도_확인한_목록과_버전_안에서만_이어_간다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long session =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("sessionId")
            .longValue();
    long first = inSession(cookie, session, "C-1,합성하나,,,", "C-2,합성둘,,,", "C-3,합성셋,,,");
    long second = inSession(cookie, session, "D-1,합성넷,,,");
    long changed = inSession(cookie, session, "E-1,합성다섯,,,");
    long unlisted = inSession(cookie, session, "F-1,합성여섯,,,");
    ImportRunTransactions target = AopTestUtils.getUltimateTargetObject(transactions);
    doThrow(new Crash())
        .when(target)
        .writeRow(any(), any(), any(), any(), eq(4), anyBoolean(), any(), any());
    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-sessions/" + session + "/execute",
                sessionFiles(first, second, changed),
                cookie))
        .andExpect(status().isOk());
    doCallRealMethod()
        .when(target)
        .writeRow(any(), any(), any(), any(), eq(4), anyBoolean(), any(), any());
    assertThat(batchStatus(first)).isEqualTo("EXECUTING");
    assertThat(batchStatus(second)).isEqualTo("MAPPING");
    confirmMapping(cookie, changed, CUSTOMER_MAPPING);
    passTenMinutes(first);

    assertThat(resumer.resume()).isEqualTo(1);

    assertThat(batchStatus(first)).isEqualTo("COMPLETED");
    assertThat(batchStatus(second)).isEqualTo("COMPLETED");
    assertThat(batchStatus(changed)).isEqualTo("MAPPING");
    assertThat(batchStatus(unlisted)).isEqualTo("MAPPING");
    assertThat(count("customer")).isEqualTo(4);
    mockMvc
        .perform(authedGet("/api/import-sessions/" + session, cookie))
        .andExpect(jsonPath("$.status").value("IDLE"))
        .andExpect(jsonPath("$.stoppedReason").value("FILE_CHANGED"))
        .andExpect(jsonPath("$.stoppedBatchId").value(changed));
  }

  private long inSession(Cookie cookie, long session, String... rows) throws Exception {
    long batch = readyCustomerBatch(cookie, rows);
    jdbcTemplate.update("UPDATE import_batch SET session_id = ? WHERE id = ?", session, batch);
    return batch;
  }

  private void passHours(long batch, int hours) {
    jdbcTemplate.update(
        "UPDATE import_batch SET updated_at = updated_at - make_interval(hours => ?),"
            + " run_generation = run_generation - make_interval(hours => ?),"
            + " run_heartbeat_at = run_heartbeat_at - make_interval(hours => ?) WHERE id = ?",
        hours,
        hours,
        hours,
        batch);
    jdbcTemplate.update(
        "UPDATE import_row_result SET updated_at = updated_at - make_interval(hours => ?)"
            + " WHERE batch_id = ?",
        hours,
        batch);
  }

  private int recoverStuck() {
    return new ImportStuckBatchRecovery(JdbcClient.create(jdbcTemplate), transactions).recover();
  }

  @Test
  void 서버가_오래_멈춰도_이어_할_수_있는_실행은_실패로_돌리지_않고_이어서_끝낸다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = interrupted(cookie);
    passHours(batch, 3);

    assertThat(recoverStuck()).isZero();
    assertThat(batchStatus(batch)).isEqualTo("EXECUTING");
    assertThat(resumer.resume()).isEqualTo(1);

    assertSame(cookie, batch, "COMPLETED", 3, 0, 0);
  }

  @Test
  void 이어_할_횟수를_다_썼거나_하루가_지나도_이어지지_않은_실행은_실패로_끝낸다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long used = interrupted(cookie);
    passHours(used, 3);
    jdbcTemplate.update("UPDATE import_batch SET run_attempts = 99 WHERE id = ?", used);
    long abandoned = interrupted(cookie, "D");
    passHours(abandoned, 25);

    assertThat(recoverStuck()).isEqualTo(2);

    assertThat(batchStatus(used)).isEqualTo("FAILED");
    assertThat(batchStatus(abandoned)).isEqualTo("FAILED");
    assertThat(resumer.resume()).isZero();
  }

  @Test
  void 진행_표시가_살아_있거나_옛_실행이면_이어받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = interrupted(cookie);
    jdbcTemplate.update("UPDATE import_batch SET run_heartbeat_at = now() WHERE id = ?", batch);
    assertThat(resumer.resume()).isZero();
    jdbcTemplate.update(
        "UPDATE import_batch SET run_heartbeat_at = now() - interval '10 minutes',"
            + " run_generation = NULL WHERE id = ?",
        batch);
    assertThat(resumer.resume()).isZero();
    assertThat(batchStatus(batch)).isEqualTo("EXECUTING");
  }

  @Test
  void 이전_서버가_실패로_돌린_뒤_다시_시작한_실행도_이어받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = interrupted(cookie);
    jdbcTemplate.update(
        "UPDATE import_batch SET status = 'FAILED', version = version + 1,"
            + " updated_at = updated_at + interval '20 seconds' WHERE id = ?",
        batch);
    assertThat(resumer.resume()).isZero();
    jdbcTemplate.update(
        "UPDATE import_batch SET status = 'EXECUTING', failure_reason = NULL,"
            + " version = version + 1, updated_at = updated_at + interval '20 seconds'"
            + " WHERE id = ?",
        batch);

    assertThat(resumer.resume()).isZero();

    assertThat(batchStatus(batch)).isEqualTo("EXECUTING");
    assertThat(count("customer")).isEqualTo(1);
  }

  @Test
  void 이어하기를_다_쓰거나_권한이_회수되면_실패로_남기고_직접_다시_시도할_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long exhausted = interrupted(cookie);
    jdbcTemplate.update("UPDATE import_batch SET run_attempts = 3 WHERE id = ?", exhausted);
    assertThat(resumer.resume()).isZero();
    assertSame(cookie, exhausted, "FAILED", 1, 1, 1);
    assertThat(detail(cookie, exhausted).get("retryable").booleanValue()).isTrue();
    mockMvc
        .perform(jsonPostAs(BATCHES + "/" + exhausted + "/retry-failed", "", cookie))
        .andExpect(status().isOk());
    assertSame(cookie, exhausted, "COMPLETED", 3, 0, 0);
    assertThat(detail(cookie, exhausted).get("retryable").booleanValue()).isFalse();

    long revoked = interrupted(member, "D");
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":false}",
                cookie,
                null))
        .andExpect(status().isOk());
    assertThat(resumer.resume()).isEqualTo(1);
    assertThat(batchStatus(revoked)).isEqualTo("FAILED");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT failure_reason FROM import_batch WHERE id = ?", String.class, revoked))
        .contains("가져오기 권한이 없어 멈췄습니다");
    assertThat(count("customer")).isEqualTo(4);
  }

  @Test
  void 실행을_멈추면_저장한_줄은_남고_이어서_처리하거나_되돌릴_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    Cookie cookie = cookieOf(owner);
    long batch = interrupted(cookie);
    String stop = BATCHES + "/" + batch + "/stop";
    Cookie agent = cookieOf(staffIn(owner.office(), OfficeMembershipRole.AGENT));
    assertError(mockMvc.perform(jsonPostAs(stop, "", agent)), ErrorCode.RESOURCE_NOT_FOUND);

    mockMvc
        .perform(jsonPostAs(stop, "", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("FAILED"));

    assertSame(cookie, batch, "FAILED", 1, 1, 1);
    assertError(mockMvc.perform(jsonPostAs(stop, "", cookie)), ErrorCode.INVALID_TRANSITION);
    mockMvc
        .perform(jsonPostAs(BATCHES + "/" + batch + "/cancel", "", cookie))
        .andExpect(status().isOk());
    assertThat(batchStatus(batch)).isEqualTo("CANCELLED");
    assertThat(detail(cookie, batch).get("retryable").booleanValue()).isFalse();
  }

  @Test
  void 이전_서버가_다시_시작한_실행은_새_서버가_이어받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = readyCustomerBatch(cookie, "C-1,합성하나,,,", "C-2,,,,");
    executeBatch(cookie, batch);
    jdbcTemplate.update(
        "UPDATE import_batch SET status = 'EXECUTING', cancellable_until = NULL, failure_reason ="
            + " NULL, version = version + 1, updated_at = now() - interval '10 minutes',"
            + " run_heartbeat_at = CASE WHEN run_heartbeat_at IS NOT NULL THEN now() - interval '10"
            + " minutes 10 seconds' END WHERE id = ?",
        batch);
    jdbcTemplate.update(
        "UPDATE import_row_result SET updated_at = now() - interval '11 minutes'"
            + " WHERE batch_id = ?",
        batch);

    assertThat(resumer.resume()).isZero();

    assertThat(batchStatus(batch)).isEqualTo("EXECUTING");
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_batch WHERE run_heartbeat_at IS NULL"
                    + " AND run_membership_id IS NULL AND run_managing_membership_id IS NULL"
                    + " AND run_mapping_version_id IS NULL AND run_attempts IS NULL",
                Long.class))
        .isEqualTo(1);
  }

  @Test
  void 쓰기가_막힌_사무소에는_실패와_건너뛴_줄도_남기지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    long id = interrupted(cookieOf(owner));
    ImportBatch batch = batches.findById(id).orElseThrow();
    jdbcTemplate.update(
        "INSERT INTO subscription (office_id, plan, status) VALUES (?, 'SOLO', 'SUSPENDED')",
        owner.office().getId());
    assertThatThrownBy(
            () ->
                transactions.recordFailure(
                    owner.principal(), batch, 4, "합성 사유", false, batch.getUpdatedAt()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            blocked ->
                assertThat(blocked.getErrorCode()).isEqualTo(ErrorCode.OFFICE_WRITE_RESTRICTED));
    assertThatThrownBy(
            () ->
                transactions.recordSkipped(
                    owner.principal(),
                    batch,
                    "합성",
                    null,
                    4,
                    ImportSkipReason.DUPLICATE_IN_FILE,
                    null,
                    false,
                    batch.getUpdatedAt()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            blocked ->
                assertThat(blocked.getErrorCode()).isEqualTo(ErrorCode.OFFICE_WRITE_RESTRICTED));
    assertThat(count("import_row_result")).isEqualTo(2);
  }
}
