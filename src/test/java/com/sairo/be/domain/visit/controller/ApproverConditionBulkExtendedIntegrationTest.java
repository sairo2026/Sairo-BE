package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.ApproverAccountTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.LockProbe;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

@IntegrationTest
@TestPropertySource(properties = "sairo.visit.bulk-condition.extended-enabled=true")
class ApproverConditionBulkExtendedIntegrationTest extends ApproverAccountTestBase {

  @Autowired private PlatformTransactionManager transactionManager;

  @Test
  void 일괄_저장은_겹친_항목만_실패로_알리고_다시_보내면_남은_항목만_저장한다() throws Exception {
    RequestFixture f = requestFixture();
    long second = otherPropertyApproval(f, null);
    Cookie cookie = claim(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()));
    accept(cookie, second);
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);

    probe
        .holding(
            () -> probe.lockRowReferable("property_access_approval", second),
            () -> applyBulk(cookie, bulkCondition(), f.approvalId(), second))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appliedCount").value(1))
        .andExpect(jsonPath("$.failedCount").value(1))
        .andExpect(jsonPath("$.items[0].result").value("APPLIED"))
        .andExpect(jsonPath("$.items[0].versionNo").value(2))
        .andExpect(jsonPath("$.items[1].result").value("FAILED"))
        .andExpect(jsonPath("$.items[1].failureCode").value("TEMPORARY_CONFLICT"));
    assertThat(
            count(
                "SELECT count(*) FROM approver_condition_bulk_batch WHERE applied_count = 1 AND"
                    + " failed_count = 1 AND completed_at IS NOT NULL"))
        .isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM approver_auth_event e JOIN approver_condition_bulk_batch b ON"
                    + " b.id = e.batch_id WHERE e.event_type = 'BULK_APPLIED' AND e.reason ="
                    + " 'TEMPORARY_CONFLICT' AND e.approval_id = ? AND b.failed_count = 1",
                second))
        .isEqualTo(1);
    long saved = activeConditionId(f.approvalId());

    applyBulk(cookie, bulkCondition(), f.approvalId(), second)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appliedCount").value(2))
        .andExpect(jsonPath("$.items[0].conditionId").value(saved))
        .andExpect(jsonPath("$.items[0].versionNo").value(2))
        .andExpect(jsonPath("$.items[1].versionNo").value(1));
    assertThat(conditionCount(f.approvalId())).isEqualTo(2);

    applyBulk(cookie, bulkCondition(earlyWindows()), f.approvalId(), second)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items[0].versionNo").value(3))
        .andExpect(jsonPath("$.items[1].versionNo").value(2));
  }

  @Test
  void 일괄_저장을_이어서_보내면_그사이_따로_고친_조건을_덮어쓰지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long second = otherPropertyApproval(f, null);
    Cookie cookie = claim(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()));
    accept(cookie, second);
    LockProbe probe = new LockProbe(jdbcTemplate, transactionManager);
    probe
        .holding(
            () -> probe.lockRowReferable("property_access_approval", second),
            () -> applyBulk(cookie, bulkCondition(), f.approvalId(), second))
        .andExpect(jsonPath("$.appliedCount").value(1))
        .andExpect(jsonPath("$.failedCount").value(1));
    long batch =
        jdbcTemplate.queryForObject(
            "SELECT max(id) FROM approver_condition_bulk_batch", Long.class);
    long applied = activeConditionId(f.approvalId());
    applyBulk(cookie, bulkCondition(earlyWindows()), f.approvalId())
        .andExpect(jsonPath("$.items[0].versionNo").value(3));
    long edited = activeConditionId(f.approvalId());

    assertFieldError(
        continueBulk(cookie, batch, bulkCondition(earlyWindows()), f.approvalId(), second),
        "retryOfBatchId",
        "INVALID_VALUE");
    assertFieldError(
        continueBulk(cookie, batch + 1_000, bulkCondition(), f.approvalId(), second),
        "retryOfBatchId",
        "INVALID_VALUE");
    continueBulk(cookie, batch, bulkCondition(), f.approvalId(), second)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appliedCount").value(2))
        .andExpect(jsonPath("$.items[0].conditionId").value(applied))
        .andExpect(jsonPath("$.items[0].versionNo").value(2))
        .andExpect(jsonPath("$.items[1].versionNo").value(1));

    assertThat(activeConditionId(f.approvalId())).isEqualTo(edited);
    assertThat(conditionCount(f.approvalId())).isEqualTo(3);
  }
}
