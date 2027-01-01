package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class MemberPersonalRecordPurgeIntegrationTest extends CustomerIntegrationTestBase {

  private static final List<String> TABLES =
      List.of("recent_record", "view_preference", "office_record_scope_member");

  @Autowired private DeletionTargetService deletionTargets;
  @Autowired private PlatformTransactionManager transactions;

  private void personalRecords(TestData.Staff staff) {
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " VALUES (?, ?, 'CUSTOMER', 1, now())",
        staff.membership().getId(),
        staff.office().getId());
    jdbcTemplate.update(
        "INSERT INTO view_preference (office_id, membership_id, view_key, value, updated_at)"
            + " VALUES (?, ?, 'calendar', '{}', now())",
        staff.office().getId(),
        staff.membership().getId());
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_member (membership_id, office_id, staff_scope) VALUES"
            + " (?, ?, 'ALL')",
        staff.membership().getId(),
        staff.office().getId());
  }

  private long rows(String table, TestData.Staff staff) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE membership_id = ?",
        Long.class,
        staff.membership().getId());
  }

  private DeletionTargetService.Outcome purge(TestData.Staff staff) {
    long user = staff.user().getId();
    var plan = deletionTargets.plan(DeletionQueueService.MEMBER_TARGET, user, Instant.now());
    assertThat(plan.holdReasons()).isEmpty();
    assertThat(plan.storageTargets()).hasSize(1);
    var outcome =
        new TransactionTemplate(transactions)
            .execute(
                status -> deletionTargets.purge(DeletionQueueService.MEMBER_TARGET, user, plan));
    assertThat(
            deletionTargets
                .plan(DeletionQueueService.MEMBER_TARGET, user, Instant.now())
                .storageTargets())
        .isEmpty();
    return outcome;
  }

  @Test
  void 탈퇴한_회원을_파기하면_최근_기록과_화면_설정도_지우고_다른_직원의_것은_남긴다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    personalRecords(owner);
    personalRecords(agent);
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        agent.user().getId());

    assertThat(purge(agent).storageResult()).isEqualTo(DeletionTargetService.RESULT_SUCCESS);

    for (String table : TABLES) {
      assertThat(rows(table, agent)).as(table).isZero();
      assertThat(rows(table, owner)).as(table).isEqualTo(1);
    }
  }

  @Test
  void 식별_정보를_이미_지운_회원도_개인_기록이_남아_있으면_다시_대상이_된다() {
    var agent = staffIn(newStaff(OfficeMembershipRole.OWNER).office(), OfficeMembershipRole.AGENT);
    jdbcTemplate.update(
        "UPDATE app_user SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?",
        agent.user().getId());
    purge(agent);
    personalRecords(agent);

    assertThat(purge(agent).storageResult()).isEqualTo(DeletionTargetService.RESULT_SUCCESS);

    for (String table : TABLES) {
      assertThat(rows(table, agent)).as(table).isZero();
    }
  }
}
