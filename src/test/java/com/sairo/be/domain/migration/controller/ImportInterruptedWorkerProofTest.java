package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.ImportJobExecutor;
import com.sairo.be.domain.migration.service.ImportRunTransactions;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

@IntegrationTest
class ImportInterruptedWorkerProofTest extends ImportIntegrationTestBase {
  @MockitoBean private ImportJobExecutor executor;
  @MockitoSpyBean private ImportRunTransactions transactions;

  private static final class WorkerStopped extends Error {}

  @Test
  void committedRowSurvivesInjectedWorkerLossAndAControlledScopedRetryDoesNotDuplicate()
      throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    var anotherOffice = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long batchId =
        readyCustomerBatch(cookie, "FIRST,Synthetic First,,,", "SECOND,Synthetic Second,,,");
    String route = "/api/import-batches/" + batchId;
    var tasks = ArgumentCaptor.forClass(Runnable.class);
    var writes = new AtomicInteger();
    doAnswer(
            invocation -> {
              if (writes.incrementAndGet() == 2) {
                throw new WorkerStopped();
              }
              return invocation.callRealMethod();
            })
        .when(transactions)
        .writeRow(any(), any(), anyString(), any(), anyInt());

    mockMvc.perform(jsonPostAs(route + "/execute", "", cookie)).andExpect(status().isOk());
    verify(executor).submit(tasks.capture());
    assertThat(batchStatus(batchId)).isEqualTo("EXECUTING");
    assertThat(count("customer")).isZero();

    assertThatThrownBy(tasks.getValue()::run).isInstanceOf(WorkerStopped.class);
    assertThat(batchStatus(batchId)).isEqualTo("EXECUTING");
    assertThat(count("customer")).isEqualTo(1);
    assertThat(count("import_record_link")).isEqualTo(1);
    Long preserved =
        jdbcTemplate.queryForObject(
            "SELECT target_entity_id FROM import_record_link WHERE batch_id = ? AND source_id = 'FIRST'",
            Long.class, batchId);
    assertError(
        mockMvc.perform(jsonPostAs(route + "/retry-failed", "", cookie)),
        ErrorCode.INVALID_TRANSITION);
    assertError(
        mockMvc.perform(jsonPostAs(route + "/retry-failed", "", anotherOffice)),
        ErrorCode.RESOURCE_NOT_FOUND);

    // Only this in-process synthetic worker is known to be stopped.
    transactions.markFailed(batchId);
    mockMvc.perform(jsonPostAs(route + "/retry-failed", "", cookie)).andExpect(status().isOk());
    verify(executor, times(2)).submit(tasks.capture());
    tasks.getValue().run();

    assertThat(batchStatus(batchId)).isEqualTo("COMPLETED");
    assertThat(count("customer")).isEqualTo(2);
    assertThat(count("import_record_link")).isEqualTo(2);
    assertThat(count("import_row_result")).isEqualTo(2);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT target_entity_id FROM import_record_link WHERE batch_id = ? AND source_id = 'FIRST'",
                Long.class, batchId))
        .isEqualTo(preserved);
  }
}
