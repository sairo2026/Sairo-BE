package com.sairo.be.domain.home.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class TaskListPageEquivalenceIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private JdbcClient jdbcClient;

  private List<Long> oracle(
      long office,
      Long assignee,
      Set<String> statuses,
      boolean excludeContract,
      int limit,
      long offset) {
    StringBuilder where = new StringBuilder(" WHERE t.office_id = :office");
    if (assignee != null) {
      where.append(" AND t.assignee_membership_id = :assignee");
    }
    if (statuses != null && !statuses.isEmpty()) {
      where.append(" AND t.status IN (:statuses)");
    }
    if (excludeContract) {
      where.append(" AND t.source_type NOT IN ('CONTRACT_BALANCE','CONTRACT_MATURITY')");
    }
    var statement =
        jdbcClient
            .sql(
                "SELECT t.id FROM task t JOIN office_membership m ON m.id = t.assignee_membership_id"
                    + " JOIN app_user u ON u.id = m.user_id LEFT JOIN customer c ON c.id ="
                    + " t.related_customer_id LEFT JOIN property p ON p.id = t.related_property_id"
                    + where
                    + " ORDER BY t.due_date, t.due_time NULLS LAST, t.id LIMIT :limit OFFSET :offset")
            .param("office", office)
            .param("limit", limit)
            .param("offset", offset);
    if (assignee != null) {
      statement = statement.param("assignee", assignee);
    }
    if (statuses != null && !statuses.isEmpty()) {
      statement = statement.param("statuses", statuses);
    }
    return statement.query(Long.class).list();
  }

  @Test
  void 업무_목록은_상태_담당자_계약_제외_쪽_경계에서_재작성_전_질의와_같은_행과_순서를_낸다() {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var other = newStaff(OfficeMembershipRole.OWNER);
    long office = owner.office().getId();
    long manager = owner.membership().getId();
    long otherManager = other.membership().getId();
    var second = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    long secondManager = second.membership().getId();
    long customer = insertCustomer(office, manager, "업무 고객");
    String[] statuses = {"TODO", "DONE", "CANCELLED"};
    String[] sources = {"MANUAL", "VISIT", "CONTRACT_BALANCE", "CONTRACT_MATURITY"};
    for (int i = 0; i < 60; i++) {
      String source = sources[i % sources.length];
      jdbcTemplate.update(
          "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time,"
              + " related_customer_id, status, source_type, source_id) VALUES (?, ?, ?,"
              + " CURRENT_DATE + ?, CASE WHEN ? THEN NULL ELSE TIME '09:00' + make_interval(mins"
              + " => ?) END, ?, ?, ?, ?)",
          office,
          "업무 " + i,
          i % 3 == 0 ? secondManager : manager,
          i % 7,
          i % 4 == 0,
          i % 5,
          i % 2 == 0 ? customer : null,
          statuses[i % 3],
          source,
          source.equals("MANUAL") ? null : (long) (1000 + i));
    }
    for (int i = 0; i < 5; i++) {
      jdbcTemplate.update(
          "INSERT INTO task (office_id, title, assignee_membership_id, due_date, status) VALUES"
              + " (?, ?, ?, CURRENT_DATE, 'TODO')",
          other.office().getId(),
          "다른 사무소 " + i,
          otherManager);
    }

    var repository = new TaskRepository(jdbcClient);
    List<Set<String>> statusSets =
        List.of(
            Set.of(),
            Set.of("TODO"),
            Set.of("DONE", "CANCELLED"),
            Set.of("TODO", "DONE", "CANCELLED"));
    List<Map.Entry<Integer, Long>> windows = new ArrayList<>();
    for (long offset : new long[] {0, 1, 24, 25, 59, 60, 61, 1000}) {
      windows.add(Map.entry(25, offset));
    }
    windows.add(Map.entry(100, 0L));
    windows.add(Map.entry(1, 59L));
    for (Set<String> statusSet : statusSets) {
      for (boolean excludeContract : new boolean[] {false, true}) {
        for (Long assignee : new Long[] {null, manager, secondManager}) {
          for (var window : windows) {
            var filter =
                new TaskRepository.ListFilter(
                    office, assignee, statusSet, excludeContract, secondManager);
            List<Long> expected =
                oracle(
                    office,
                    assignee,
                    statusSet,
                    excludeContract,
                    window.getKey(),
                    window.getValue());
            List<Long> actual =
                repository.list(filter, window.getKey(), window.getValue()).stream()
                    .map(row -> row.task().id())
                    .toList();
            repository
                .list(filter, window.getKey(), window.getValue())
                .forEach(row -> assertThat(row.relatedCustomerName()).isNull());
            assertThat(actual)
                .as("상태=%s 계약제외=%s 담당=%s 쪽=%s", statusSet, excludeContract, assignee, window)
                .isEqualTo(expected);
          }
        }
      }
    }
    assertThat(oracle(office, null, Set.of(), false, 100, 0)).hasSize(60);
  }
}
