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
          "office_record_scope_member",
          "office_record_scope_history",
          "office_record_scope",
          "work_delegation_item",
          "work_delegation",
          "customer_inquiry_event",
          "customer_inquiry",
          "customer_contact_hours",
          "quick_record",
          "recent_record",
          "record_change_event",
          "view_preference",
          "office_customer_intake_default");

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
    long property = visit.base().propertyId();
    long task =
        id(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?,"
                + " '올린 업무', ?, current_date) RETURNING id",
            office,
            member);
    jdbcTemplate.update(
        "INSERT INTO open_task (task_id, office_id, opened_by_membership_id, opened_at) VALUES (?,"
            + " ?, ?, now())",
        task,
        office,
        member);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
            + " changed_at) VALUES (?, 'ALL', ?, now())",
        office,
        member);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_member (membership_id, office_id, staff_scope) VALUES (?,"
            + " ?, 'ALL')",
        agent,
        office);
    jdbcTemplate.update(
        "INSERT INTO office_record_scope_history (office_id, changed_by_membership_id, changed_at,"
            + " version, before_value, after_value) VALUES (?, ?, now(), 1, '{}', '{}')",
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
            "INSERT INTO work_delegation (office_id, from_membership_id, to_membership_id,"
                + " return_on, total_count, remaining_count, created_by_membership_id, created_at)"
                + " VALUES (?, ?, ?, current_date + 5, 1, 1, ?, now()) RETURNING id",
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
    long inquiry =
        id(
            "INSERT INTO customer_inquiry (office_id, customer_id, role, property_id, status,"
                + " status_changed_at, created_by_membership_id, created_at, updated_at) VALUES (?,"
                + " ?, 'OWNER', ?, 'INQUIRY', now(), ?, now(), now()) RETURNING id",
            office,
            customer,
            property,
            member);
    jdbcTemplate.update(
        "INSERT INTO customer_inquiry_event (inquiry_id, from_status, to_status,"
            + " actor_membership_id, created_at) VALUES (?, 'INQUIRY', 'CONTACTED', ?, now())",
        inquiry,
        member);
    jdbcTemplate.update(
        "INSERT INTO customer_contact_hours (customer_id, office_id, windows, updated_at) VALUES"
            + " (?, ?, '[]', now())",
        customer,
        office);
    jdbcTemplate.update(
        "INSERT INTO quick_record (office_id, customer_id, created_by_membership_id, created_at)"
            + " VALUES (?, ?, ?, now())",
        office,
        customer,
        member);
    jdbcTemplate.update(
        "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
            + " VALUES (?, ?, 'CUSTOMER', ?, now())",
        member,
        office,
        customer);
    jdbcTemplate.update(
        "INSERT INTO record_change_event (office_id, target_type, target_id, actor_membership_id,"
            + " changed_fields, changed_at) VALUES (?, 'CUSTOMER', ?, ?, '{name}', now())",
        office,
        customer,
        member);
    jdbcTemplate.update(
        "INSERT INTO view_preference (office_id, membership_id, view_key, value, updated_at)"
            + " VALUES (?, ?, 'menu', '{}', now())",
        office,
        member);
    jdbcTemplate.update(
        "INSERT INTO office_customer_intake_default (office_id, data_source, processing_basis,"
            + " data_purpose, retention_months, updated_by_membership_id, updated_at) VALUES (?,"
            + " '방문', 'CONSENT', '상담', 12, ?, now())",
        office,
        member);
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
          switch (table) {
            case "work_delegation_item" ->
                "delegation_id IN (SELECT id FROM work_delegation WHERE office_id = ?)";
            case "customer_inquiry_event" ->
                "inquiry_id IN (SELECT id FROM customer_inquiry WHERE office_id = ?)";
            default -> "office_id = ?";
          };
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
                  "apply-v52.sql", "apply-v64.sql", "apply-v120.sql", "apply-v127.sql");
              roles.apply(RuntimeRoles.WORK_GRANTS);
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
