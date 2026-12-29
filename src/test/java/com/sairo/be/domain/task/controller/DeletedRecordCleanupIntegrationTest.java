package com.sairo.be.domain.task.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@IntegrationTest
class DeletedRecordCleanupIntegrationTest extends CustomerIntegrationTestBase {

  private TestData.Staff owner;
  private Cookie cookie;
  private long office;
  private long member;
  private long colleague;

  @BeforeEach
  void members() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    cookie = cookieOf(owner);
    office = owner.office().getId();
    member = owner.membership().getId();
    colleague = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
  }

  private long id(String sql, Object... args) {
    return jdbcTemplate.queryForObject(sql, Long.class, args);
  }

  private void leaveTraces(String type, long target, long delegation) {
    jdbcTemplate.update(
        "INSERT INTO work_delegation_item (delegation_id, target_type, target_id, event_id) VALUES"
            + " (?, ?, ?, 1)",
        delegation,
        type,
        target);
    if (!"TASK".equals(type)) {
      jdbcTemplate.update(
          "INSERT INTO recent_record (membership_id, office_id, target_type, target_id, viewed_at)"
              + " VALUES (?, ?, ?, ?, now()), (?, ?, ?, ?, now())",
          member,
          office,
          type,
          target,
          colleague,
          office,
          type,
          target);
    }
    if (!"CONTRACT".equals(type) && !"VISIT".equals(type)) {
      jdbcTemplate.update(
          "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
              + " shared_by_membership_id, created_at) VALUES (?, ?, ?, ?, ?, now())",
          office,
          type,
          target,
          colleague,
          member);
    }
    if ("CUSTOMER".equals(type) || "PROPERTY".equals(type)) {
      jdbcTemplate.update(
          "INSERT INTO record_change_event (office_id, target_type, target_id,"
              + " actor_membership_id, changed_fields, changed_at) VALUES (?, ?, ?, ?,"
              + " ARRAY['name'], now())",
          office,
          type,
          target,
          member);
    }
  }

  private long traces(long target) {
    return id(
        "SELECT (SELECT count(*) FROM work_delegation_item WHERE target_id = ?) + (SELECT count(*)"
            + " FROM recent_record WHERE target_id = ?) + (SELECT count(*) FROM work_share WHERE"
            + " target_id = ?) + (SELECT count(*) FROM record_change_event WHERE target_id = ?)",
        target,
        target,
        target,
        target);
  }

  private long customer(String name) {
    return id(
        "INSERT INTO customer (id, office_id, name, managing_membership_id, data_source,"
            + " data_purpose, retention_until) VALUES (700000000 + nextval('customer_id_seq'), ?,"
            + " ?, ?, '직접 입력', '상담', now() + interval '1 year') RETURNING id",
        office,
        name,
        member);
  }

  @Test
  void 옛_서버가_행만_지워도_공유와_최근_기록과_이력과_위임_항목이_남지_않는다() throws Exception {
    long property = createProperty(cookie, "매물", categoryIdOf("APARTMENT"));
    long contractProperty = createProperty(cookie, "계약 매물", categoryIdOf("APARTMENT"));
    long customer = customer("지울 고객");
    long kept = customer("남는 고객");
    long contract =
        id(
            "INSERT INTO contract (id, office_id, property_id, deal_type, managing_membership_id)"
                + " VALUES (800000001, ?, ?, 'SALE', ?) RETURNING id",
            office,
            contractProperty,
            member);
    long visit =
        id(
            "INSERT INTO visit_coordination (id, office_id, customer_id, manager_membership_id,"
                + " status, period_start_date, period_end_date) VALUES (800000002, ?, ?, ?,"
                + " 'COORDINATABLE', '2027-01-01', '2027-01-20') RETURNING id",
            office,
            kept,
            member);
    long task =
        id(
            "INSERT INTO task (id, office_id, title, assignee_membership_id, due_date) VALUES"
                + " (800000003, ?, '업무', ?, '2027-01-05') RETURNING id",
            office,
            member);
    long delegation =
        id(
            "INSERT INTO work_delegation (office_id, from_membership_id, to_membership_id,"
                + " return_on, total_count, remaining_count, created_by_membership_id, created_at)"
                + " VALUES (?, ?, ?, '2027-02-01', 6, 6, ?, now()) RETURNING id",
            office,
            member,
            colleague,
            member);
    Map<String, Long> targets =
        Map.of(
            "CUSTOMER",
            customer,
            "PROPERTY",
            property,
            "CONTRACT",
            contract,
            "VISIT",
            visit,
            "TASK",
            task);
    targets.forEach((type, target) -> leaveTraces(type, target, delegation));
    leaveTraces("CUSTOMER", kept, delegation);

    jdbcTemplate.update("DELETE FROM task WHERE id = ?", task);
    jdbcTemplate.update("DELETE FROM visit_coordination WHERE id = ?", visit);
    jdbcTemplate.update("DELETE FROM contract WHERE id = ?", contract);
    jdbcTemplate.update("DELETE FROM entity_lifecycle_event WHERE property_id = ?", property);
    jdbcTemplate.update("DELETE FROM property WHERE id = ?", property);
    jdbcTemplate.update("DELETE FROM customer WHERE id = ?", customer);

    targets.forEach((type, target) -> assertThat(traces(target)).as(type).isZero());
    assertThat(traces(kept)).isEqualTo(5);
    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT total_count, remaining_count, status FROM work_delegation WHERE id = ?",
                delegation))
        .containsEntry("total_count", 1)
        .containsEntry("remaining_count", 1)
        .containsEntry("status", "ACTIVE");

    jdbcTemplate.update("DELETE FROM customer WHERE id = ?", kept);

    assertThat(
            jdbcTemplate.queryForMap(
                "SELECT total_count, remaining_count, status, closed_at IS NOT NULL AS closed FROM"
                    + " work_delegation WHERE id = ?",
                delegation))
        .containsEntry("total_count", 0)
        .containsEntry("status", "RETURNED")
        .containsEntry("closed", true);
  }

  @Test
  void 지우는_중인_고객을_열면_최근_기록을_남기지_않고_없는_기록으로_답한다() throws Exception {
    long customer = customer("지우는 고객");
    try (var worker = Executors.newSingleThreadExecutor();
        var writer = Objects.requireNonNull(jdbcTemplate.getDataSource()).getConnection()) {
      writer.setAutoCommit(false);
      try (var delete = writer.prepareStatement("DELETE FROM customer WHERE id = ?")) {
        delete.setLong(1, customer);
        assertThat(delete.executeUpdate()).isEqualTo(1);
      }
      var opening =
          worker.submit(
              () ->
                  mockMvc
                      .perform(
                          jsonPostAs(
                              "/api/home/recent",
                              "{\"targetType\":\"CUSTOMER\",\"targetId\":" + customer + "}",
                              cookie))
                      .andReturn()
                      .getResponse()
                      .getStatus());
      boolean blocked = false;
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
      try (var probe = writer.createStatement()) {
        while (!blocked && !opening.isDone() && System.nanoTime() < deadline) {
          try (var rows =
              probe.executeQuery(
                  "SELECT EXISTS (SELECT 1 FROM pg_locks WHERE NOT granted AND pg_backend_pid() ="
                      + " ANY(pg_blocking_pids(pid)))")) {
            blocked = rows.next() && rows.getBoolean(1);
          }
          Thread.sleep(25);
        }
      }
      writer.commit();
      assertThat(opening.get(30, TimeUnit.SECONDS)).isEqualTo(404);
      assertThat(blocked).as("여는 요청이 삭제가 끝나기를 기다려야 한다").isTrue();
    }
    assertThat(id("SELECT count(*) FROM recent_record WHERE target_id = ?", customer)).isZero();
  }
}
