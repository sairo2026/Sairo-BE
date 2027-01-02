package com.sairo.be.domain.legal.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoles;
import com.sairo.be.support.VisitOutcomeTestBase;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class OfficeDataPurgerRuntimeRoleIntegrationTest extends VisitOutcomeTestBase {

  private static final List<String> ADDED =
      List.of(
          "open_task",
          "work_delegation_item",
          "work_delegation",
          "recent_record",
          "view_preference",
          "contract_notice_timing");

  @Autowired private OfficeDataPurger purger;
  @Autowired private PlatformTransactionManager transactions;

  private RuntimeRoles roles;
  private long office;

  @BeforeEach
  void records() throws Exception {
    roles = new RuntimeRoles(jdbcTemplate);
    SelectionFixture visit = confirmed();
    var owner = visit.base().owner();
    office = owner.office().getId();
    long member = owner.membership().getId();
    long agent = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    long customer = visit.base().customer();
    long task =
        id(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?,"
                + " '올린 업무', ?, current_date) RETURNING id",
            office,
            member);
    jdbcTemplate.update(
        "INSERT INTO open_task (task_id, office_id, opened_by_membership_id, opened_at,"
            + " last_event_id) VALUES (?, ?, ?, now(), 0)",
        task,
        office,
        member);
    long event =
        id(
            "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
                + " to_membership_id, actor_membership_id, created_at) VALUES (?, 'CUSTOMER', ?,"
                + " 'ASSIGN', ?, ?, now()) RETURNING id",
            office,
            customer,
            agent,
            member);
    long delegation =
        id(
            "INSERT INTO work_delegation (office_id, from_membership_id, from_role,"
                + " to_membership_id, return_on, total_count, remaining_count,"
                + " created_by_membership_id, created_at) VALUES (?, ?, 'OWNER', ?, current_date +"
                + " 5, 1, 1, ?, now()) RETURNING id",
            office,
            member,
            agent,
            member);
    jdbcTemplate.update(
        "INSERT INTO work_delegation_item (delegation_id, target_type, target_id, event_id)"
            + " VALUES (?, 'CUSTOMER', ?, ?)",
        delegation,
        customer,
        event);
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " VALUES (?, ?, 'CUSTOMER', ?, now())",
        member,
        office,
        customer);
    jdbcTemplate.update(
        "INSERT INTO view_preference (office_id, membership_id, view_key, value, updated_at)"
            + " VALUES (?, ?, 'menu', '{}', now())",
        office,
        member);
    jdbcTemplate.update(
        "INSERT INTO contract_notice_timing (office_id, notice_kind, lead_days, changed_at,"
            + " changed_by_membership_id) VALUES (?, 'BALANCE', '{7}', now(), ?)",
        office, member);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'CUSTOMER', ?, ?, ?, now())",
        office,
        customer,
        agent,
        member);
    jdbcTemplate.update(
        "UPDATE office SET closed_at = now() - interval '60 days' WHERE id = ?", office);
  }

  private long id(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private Map<String, Long> remaining() {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table : ADDED) {
      String where =
          "work_delegation_item".equals(table)
              ? "delegation_id IN (SELECT id FROM work_delegation WHERE office_id = ?)"
              : "office_id = ?";
      counts.put(table, id("SELECT count(*) FROM " + table + " WHERE " + where, office));
    }
    for (String table :
        List.of("work_share", "work_assignment_event", "customer", "property", "task")) {
      counts.put(table, id("SELECT count(*) FROM " + table + " WHERE office_id = ?", office));
    }
    return counts;
  }

  private void purge(String withheld) {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              roles.create();
              roles.applyDeployed(
                  "apply-v52.sql",
                  "apply-v64.sql",
                  "apply-v120.sql",
                  "apply-v127.sql",
                  "apply-v139.sql",
                  "apply-v141.sql",
                  "apply-v142.sql",
                  "apply-v144.sql",
                  "apply-v146.sql",
                  "apply-v150.sql");
              roles.applyWork();
              if (withheld != null) {
                jdbcTemplate.execute(
                    "REVOKE DELETE ON " + withheld + " FROM " + RuntimeRoles.OPERATOR);
              }
              roles.act(RuntimeRoles.OPERATOR);
              assertThat(purger.holdReasons(office, Instant.now())).isEmpty();
              assertThat(purger.execute(office, Instant.now())).isPositive();
              roles.restore();
              assertThat(remaining()).allSatisfy((table, count) -> assertThat(count).isZero());
            });
  }

  @Test
  void 운영자_역할은_배포_권한_목록만으로_사무소_전체를_끝까지_파기한다() {
    assertThat(remaining()).allSatisfy((table, count) -> assertThat(count).isPositive());

    purge(null);
  }

  @Test
  void 더해진_표_가운데_하나라도_삭제_권한이_빠지면_파기가_실패하고_아무것도_지워지지_않는다() {
    Map<String, Long> before = remaining();
    for (String table : ADDED) {
      RuntimeRoles.assertDenied(catchThrowable(() -> purge(table)), table);
    }
    assertThat(remaining()).isEqualTo(before);
  }
}
