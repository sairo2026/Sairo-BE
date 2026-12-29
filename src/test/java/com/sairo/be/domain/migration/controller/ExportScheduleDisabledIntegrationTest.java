package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.migration.service.ExportScheduleRunner;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ExportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ExportScheduleDisabledIntegrationTest extends ExportIntegrationTestBase {

  @Autowired private ExportScheduleRunner runner;

  @Test
  void 스위치가_꺼져_있으면_예약을_보거나_시작하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    jdbcTemplate.update(
        "INSERT INTO export_schedule (office_id, enabled, frequency, table_codes,"
            + " scheduled_by_membership_id, next_run_at, version, created_at, updated_at)"
            + " VALUES (?, true, 'MONTHLY', '[\"CUSTOMER\"]'::jsonb, ?, now(), 1, now(), now())",
        owner.office().getId(),
        owner.membership().getId());

    assertError(
        mockMvc.perform(authedGet("/api/exports/schedule", cookieOf(owner))),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(runner.startDue()).isZero();
    assertThat(count("export_job")).isZero();
  }
}
