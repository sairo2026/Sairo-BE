package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertFieldError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.ApproverAccountTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ApproverConditionBulkDefaultIntegrationTest extends ApproverAccountTestBase {

  @Test
  void 기본_설정의_일괄_저장은_같은_내용을_다시_보내도_새_버전을_만들고_이어_보내기를_받지_않는다() throws Exception {
    RequestFixture f = requestFixture();
    long second = otherPropertyApproval(f, null);
    Cookie cookie = claim(issueApproverToken(f.cookie(), f.propertyId(), f.approvalId()));
    accept(cookie, second);

    applyBulk(cookie, bulkCondition(), f.approvalId(), second)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appliedCount").value(2))
        .andExpect(jsonPath("$.items[0].versionNo").value(2))
        .andExpect(jsonPath("$.items[1].versionNo").value(1));
    long batch = count("SELECT max(id) FROM approver_condition_bulk_batch");

    applyBulk(cookie, bulkCondition(), f.approvalId(), second)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.appliedCount").value(2))
        .andExpect(jsonPath("$.items[0].versionNo").value(3))
        .andExpect(jsonPath("$.items[1].versionNo").value(2));

    assertFieldError(
        continueBulk(cookie, batch, bulkCondition(), f.approvalId(), second),
        "retryOfBatchId",
        "NOT_ALLOWED");
    assertThat(conditionCount(f.approvalId())).isEqualTo(3);
    assertThat(conditionCount(second)).isEqualTo(2);
    assertThat(
            count(
                "SELECT count(*) FROM approver_condition_bulk_batch WHERE applied_count = 2 AND"
                    + " completed_at IS NOT NULL"))
        .isEqualTo(2);
    assertThat(
            count(
                "SELECT count(*) FROM approver_auth_event WHERE event_type = 'BULK_APPLIED' AND"
                    + " approval_id IS NULL AND reason IS NULL"))
        .isEqualTo(2);
  }
}
