package com.sairo.be.domain.customer.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class HiddenRecontactMeasureIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private CustomerReadRepository customers;

  @Test
  void 볼_수_없는_공유_재연락이_오백_건일_때의_시간을_잰다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var outsider = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    var participant = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long member = owner.membership().getId();
    List<Long> page = new ArrayList<>();
    for (int i = 0; i < 25; i++) {
      page.add(insertCustomer(office, member, "측정 고객"));
    }
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, related_customer_id,"
            + " task_kind) SELECT ?, '전화', ?, DATE '2027-01-01' + n, c.id, 'RECONTACT' FROM customer"
            + " c, generate_series(1, 500) n WHERE c.office_id = ?",
        office,
        member,
        office);
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now() FROM"
            + " task WHERE office_id = ?",
        participant.membership().getId(),
        member,
        office);
    jdbcTemplate.update(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " to_membership_id, actor_membership_id, created_at) SELECT office_id, 'TASK', id,"
            + " 'ASSIGN', assignee_membership_id, assignee_membership_id, now() FROM task WHERE"
            + " office_id = ?",
        office);
    for (String table : List.of("task", "work_share", "work_assignment_event", "customer")) {
      jdbcTemplate.execute("VACUUM ANALYZE " + table);
    }
    StringBuilder report = new StringBuilder();
    for (Long viewer : new Long[] {null, outsider.membership().getId()}) {
      for (List<Long> ids : List.of(page.subList(0, 1), page)) {
        List<Double> times = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
          long began = System.nanoTime();
          var dates = customers.findContactDates(office, ids, viewer);
          times.add((System.nanoTime() - began) / 1_000_000.0);
          assertThat(dates.get(page.getFirst()).nextContactOn() == null).isEqualTo(viewer != null);
        }
        double first = times.getFirst();
        times.sort(null);
        report.append(
            ("MEASURE recontact limited=%s customers=%d hidden=500 first=%.1f"
                    + " median=%.1f max=%.1f%n")
                .formatted(viewer != null, ids.size(), first, times.get(5), times.get(10)));
      }
    }
    Files.createDirectories(Path.of("build"));
    Files.writeString(Path.of("build/measure.txt"), report.toString());
  }
}
