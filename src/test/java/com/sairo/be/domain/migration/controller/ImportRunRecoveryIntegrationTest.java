package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.domain.migration.service.ImportRunDispatcher;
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
import tools.jackson.databind.JsonNode;

@IntegrationTest
class ImportRunRecoveryIntegrationTest extends ImportIntegrationTestBase {

  private static final String BATCHES = "/api/import-batches";

  @Autowired private ImportRunTransactions transactions;
  @Autowired private ImportRunDispatcher dispatcher;
  @Autowired private ImportSupportJdbcRepository members;
  @Autowired private ImportBatchRepository batches;

  private ImportStuckBatchRecovery recovery() {
    return new ImportStuckBatchRecovery(
        JdbcClient.create(jdbcTemplate), transactions, dispatcher, members);
  }

  private long interrupted(Cookie cookie) throws Exception {
    long batch = readyCustomerBatch(cookie, "C-1,합성하나,,,", "C-2,,,,");
    executeBatch(cookie, batch);
    String key =
        jdbcTemplate.queryForObject(
            "SELECT file_object_key FROM import_batch WHERE id = ?", String.class, batch);
    objectStorage.put(key, customerCsv("C-1,합성하나,,,", "C-2,합성둘,,,", "C-3,합성셋,,,"), "text/csv");
    jdbcTemplate.update(
        "UPDATE import_batch SET status = 'EXECUTING', row_count = 3, succeeded_count = NULL,"
            + " failed_count = NULL, skipped_duplicate_count = NULL, cancellable_until = NULL,"
            + " updated_at = now() - interval '10 minutes',"
            + " run_heartbeat_at = now() - interval '9 minutes' WHERE id = ?",
        batch);
    jdbcTemplate.update(
        "UPDATE import_row_result SET updated_at = now() - interval '10 minutes'"
            + " WHERE batch_id = ?",
        batch);
    return batch;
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

    assertThat(recovery().resume()).isEqualTo(1);

    assertSame(cookie, batch, "COMPLETED", 3, 0, 0);
    assertThat(count("customer")).isEqualTo(3);
    assertThat(count("import_row_result")).isEqualTo(3);
    assertThat(count("import_record_link")).isEqualTo(3);
    assertThat(recovery().resume()).isZero();
  }

  @Test
  void 진행_표시가_살아_있거나_옛_실행이면_이어받지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batch = interrupted(cookie);
    jdbcTemplate.update("UPDATE import_batch SET run_heartbeat_at = now() WHERE id = ?", batch);
    assertThat(recovery().resume()).isZero();
    jdbcTemplate.update(
        "UPDATE import_batch SET run_heartbeat_at = now() - interval '2 hours' WHERE id = ?",
        batch);
    assertThat(recovery().resume()).isZero();
    assertThat(batchStatus(batch)).isEqualTo("EXECUTING");
  }

  @Test
  void 이어하기를_다_쓰거나_권한이_회수되면_실패로_남기고_직접_다시_시도할_수_있다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie cookie = cookieOf(owner);
    Cookie member = cookieOf(agent);
    long exhausted = interrupted(cookie);
    jdbcTemplate.update("UPDATE import_batch SET run_attempts = 3 WHERE id = ?", exhausted);
    assertThat(recovery().resume()).isZero();
    assertSame(cookie, exhausted, "FAILED", 1, 1, 1);
    assertThat(detail(cookie, exhausted).get("retryable").booleanValue()).isTrue();
    mockMvc
        .perform(jsonPostAs(BATCHES + "/" + exhausted + "/retry-failed", "", cookie))
        .andExpect(status().isOk());
    assertSame(cookie, exhausted, "COMPLETED", 3, 0, 0);
    assertThat(detail(cookie, exhausted).get("retryable").booleanValue()).isFalse();

    long revoked = interrupted(member);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/import-permissions/" + agent.membership().getId(),
                "{\"allowed\":false}",
                cookie,
                null))
        .andExpect(status().isOk());
    recovery().resume();
    assertThat(batchStatus(revoked)).isEqualTo("FAILED");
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

    assertThat(recovery().resume()).isZero();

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
