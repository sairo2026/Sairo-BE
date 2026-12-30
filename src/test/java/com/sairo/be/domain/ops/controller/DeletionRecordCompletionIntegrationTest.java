package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.legal.service.DeletionTargetService;
import com.sairo.be.domain.legal.service.DeletionTargetService.Outcome;
import com.sairo.be.domain.ops.service.OpsDeletionRecordService;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@IntegrationTest
class DeletionRecordCompletionIntegrationTest extends DeletionRecordLossTestBase {

  private static final String VERIFY =
      "{\"storageResult\":\"SUCCESS\",\"searchIndexResult\":\"SUCCESS\",\"fileResult\":\"SUCCESS\","
          + "\"temporaryExportResult\":\"%s\",\"evidence\":\"대조 기록\"}";
  private static final String TITLE = "[파기기록] 결과 기록 누락";

  @Autowired private OpsDeletionRecordService records;
  @Autowired private TransactionTemplate transaction;
  @MockitoSpyBean private DeletionTargetService targets;

  private Map<String, Object> queue() {
    return jdbcTemplate.queryForMap("SELECT * FROM deletion_queue WHERE id = ?", queueId);
  }

  private long executedAudits() {
    return count(
        "SELECT count(*) FROM ops_audit_log WHERE action_type = 'DELETION_QUEUE_EXECUTED' AND"
            + " target_id = ? AND operator_account_id = ?",
        queueId,
        operator.id());
  }

  private long incidents(String status) {
    return count("SELECT count(*) FROM incident_log WHERE title = ? AND status = ?", TITLE, status);
  }

  private void verifyExport(String result) throws Exception {
    Cookie verifier = sessionOf(operator("검증담당", OperatorRole.PRIVACY));
    stepUp(verifier);
    post(QUEUE + queueId + "/verify", VERIFY.formatted(result), verifier)
        .andExpect(status().isOk());
  }

  @Test
  void 정기_작업은_파기를_다시_하지_않고_빠진_결과와_감사만_한_번_채운다() throws Exception {
    executeAndLoseRecordConnection();
    reset(storage);
    jdbcTemplate.update("UPDATE app_user SET name = '그대로' WHERE id = ?", userId);
    assertThat(queue().get("executed_at")).isNull();

    assertThat(records.completeMissing()).isEqualTo(1);
    assertThat(records.completeMissing()).isZero();

    Map<String, Object> row = queue();
    assertThat(row)
        .containsEntry("executed_by_operator_id", operator.id())
        .containsEntry("result", null)
        .containsEntry("storage_result", "SUCCESS")
        .containsEntry("search_index_result", "SUCCESS")
        .containsEntry("file_result", "SUCCESS")
        .containsEntry("temporary_export_result", "FAILED")
        .containsEntry("target_count", 2L)
        .containsEntry("retry_count", 0);
    assertThat(
            count(
                "SELECT count(*) FROM deletion_queue q JOIN ops_audit_log l ON l.target_id = q.id"
                    + " AND l.action_type = 'DELETION_QUEUE_PURGED' AND l.created_at ="
                    + " q.executed_at WHERE q.id = ?",
                queueId))
        .isEqualTo(1);
    assertThat(executedAudits()).isEqualTo(1);
    assertThat(count("SELECT count(*) FROM app_user WHERE id = ? AND name = '그대로'", userId))
        .isEqualTo(1);
    verify(storage, never()).delete(anyString());
    assertThat(incidents("DETECTED")).isZero();
  }

  @Test
  void 채운_기록은_다른_담당자가_검증하고_남은_파일만_다시_실행해_끝낸다() throws Exception {
    executeAndLoseRecordConnection();
    reset(storage);
    records.completeMissing();

    verifyExport("FAILED");
    JsonNode retried =
        json(
            post(QUEUE + queueId + "/execute", "", cookie)
                .andExpect(status().isAccepted())
                .andReturn());
    assertThat(retried.get("temporaryExportResult").asString()).isEqualTo("SUCCESS");
    assertThat(retried.get("retryCount").intValue()).isEqualTo(1);
    verifyExport("SUCCESS");

    assertThat(queue()).containsEntry("result", "SUCCESS");
    assertThat(records.completeMissing()).isZero();
    assertThat(executedAudits()).isEqualTo(2);
  }

  @Test
  void 재시도에서_기록이_빠져도_재시도_횟수까지_채운다() throws Exception {
    doThrow(new IllegalStateException("S3_DOWN")).when(storage).delete(anyString());
    post(QUEUE + queueId + "/execute", "", cookie).andExpect(status().isAccepted());
    verifyExport("FAILED");
    reset(storage);
    executeAndLoseRecordConnection();
    assertThat(queue()).containsEntry("result", "FAILED").containsEntry("retry_count", 0);

    assertThat(records.completeMissing()).isEqualTo(1);

    assertThat(queue()).containsEntry("result", null).containsEntry("retry_count", 1);
    assertThat(executedAudits()).isEqualTo(2);
  }

  @Test
  void 파기는_커밋됐는데_응답을_받지_못했으면_실패로_적지_않는다() throws Exception {
    doAnswer(
            call -> {
              call.callRealMethod();
              return new Outcome("FAILED", "SUCCESS", "SUCCESS", "SUCCESS");
            })
        .when(targets)
        .execute(anyString(), anyLong(), any(), any());

    post(QUEUE + queueId + "/execute", "", cookie).andExpect(status().isAccepted());

    assertThat(queue())
        .containsEntry("storage_result", "SUCCESS")
        .containsEntry("temporary_export_result", "SUCCESS");
    assertThat(records.completeMissing()).isZero();
  }

  @Test
  void 정상으로_기록된_파기와_아직_실행_중인_파기는_건드리지_않는다() throws Exception {
    executeAndLoseRecordConnection();

    transaction.executeWithoutResult(
        status -> {
          jdbcTemplate.queryForList(
              "SELECT id FROM deletion_queue WHERE id = ? FOR UPDATE", queueId);
          assertThat(CompletableFuture.supplyAsync(records::completeMissing).join()).isZero();
        });
    assertThat(queue().get("executed_at")).isNull();

    assertThat(records.completeMissing()).isEqualTo(1);
    assertThat(records.completeMissing()).isZero();
  }

  @Test
  void 결과_기록이_빠진_동안의_미리보기는_파기한_건수를_덮어쓰지_않는다() throws Exception {
    executeAndLoseRecordConnection();
    long before = ((Number) queue().get("target_count")).longValue();

    mockMvc.perform(get(QUEUE + queueId + "/preview").cookie(cookie)).andExpect(status().isOk());

    assertThat(queue()).containsEntry("target_count", before);
    assertThat(records.completeMissing()).isEqualTo(1);
    assertThat(queue()).containsEntry("target_count", 2L);
  }

  @Test
  void 채울_수_없는_기록이_오래_남으면_장애로_알리고_채워지면_닫는다() throws Exception {
    executeAndLoseRecordConnection();
    jdbcTemplate.update(
        "UPDATE deletion_queue SET cancelled_at = now(), cancelled_by_operator_id = ?,"
            + " cancel_reason = '시험' WHERE id = ?",
        operator.id(),
        queueId);
    assertThat(records.completeMissing()).isZero();
    assertThat(incidents("DETECTED")).isZero();

    jdbcTemplate.update(
        "UPDATE ops_audit_log SET created_at = created_at - interval '2 hours' WHERE target_id = ?"
            + " AND action_type = 'DELETION_QUEUE_PURGED'",
        queueId);
    assertThat(records.completeMissing()).isZero();
    assertThat(records.completeMissing()).isZero();
    assertThat(incidents("DETECTED")).isEqualTo(1);

    jdbcTemplate.update(
        "UPDATE deletion_queue SET cancelled_at = NULL, cancelled_by_operator_id = NULL,"
            + " cancel_reason = NULL WHERE id = ?",
        queueId);
    assertThat(records.completeMissing()).isEqualTo(1);
    assertThat(incidents("DETECTED")).isZero();
    assertThat(incidents("RECOVERED")).isEqualTo(1);
  }
}
