package com.sairo.be.domain.home.repository;

import com.sairo.be.domain.home.repository.TaskRepository.DueRange;
import com.sairo.be.domain.home.repository.TaskRepository.ListFilter;
import com.sairo.be.domain.home.repository.TaskRepository.SliceOrder;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class SliceFilterMeasureIntegrationTest extends CustomerIntegrationTestBase {

  private static final int TASKS = 300_000;
  private static final DueRange ALL = new DueRange(null, null);

  @Autowired private TaskRepository tasks;

  private final StringBuilder report = new StringBuilder();
  private long office;

  private void time(String name, IntSupplier work) {
    List<Double> times = new ArrayList<>();
    int found = 0;
    long started = System.nanoTime();
    while (times.size() < 20 && (times.size() < 5 || System.nanoTime() - started < 12e9)) {
      long began = System.nanoTime();
      found = work.getAsInt();
      times.add((System.nanoTime() - began) / 1e6);
    }
    double first = times.getFirst();
    times.sort(null);
    String line =
        "MEASURE %s found=%d n=%d first=%.1f median=%.1f p95=%.1f max=%.1f%n"
            .formatted(
                name,
                found,
                times.size(),
                first,
                times.get(times.size() / 2),
                times.get((int) Math.ceil(times.size() * 0.95) - 1),
                times.getLast());
    report.append(line);
  }

  private ListFilter filter(
      Long assignee, String source, String view, Long participant, String keyword, Long viewer) {
    return new ListFilter(
        office,
        assignee,
        Set.of("TODO"),
        false,
        null,
        source == null ? null : Set.of(source),
        null,
        null,
        keyword,
        view,
        participant,
        viewer);
  }

  private void slice(String name, ListFilter filter) {
    slice(name, filter, ALL);
  }

  private void slice(String name, ListFilter filter, DueRange due) {
    time(
        name + " importance",
        () -> tasks.slice(filter, due, SliceOrder.IMPORTANCE, null, 26).size());
    time(name + " due", () -> tasks.slice(filter, due, SliceOrder.DUE_ASC, null, 26).size());
  }

  private void staff(String name, String who, Long viewer, long other) {
    String label = name + " " + who;
    slice(label + " office", filter(null, null, null, null, null, viewer));
    slice(label + " SHARED", filter(null, null, "SHARED", null, null, viewer));
    slice(label + " SHARED+member", filter(null, null, "SHARED", other, null, viewer));
    slice(label + " q", filter(null, null, null, null, "없는말", viewer));
  }

  private void shares(String name, long me, long other, long third, int count, String status) {
    Integer had =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM task WHERE status = ?", Integer.class, status);
    if (had < count) {
      insert(me, me, count - had, status);
    }
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now()"
            + " FROM task WHERE status = ? ORDER BY id LIMIT ? ON CONFLICT DO NOTHING",
        other,
        me,
        status,
        count);
    analyze();
    staff(name, "participant", other, other);
    staff(name, "outsider", third, other);
  }

  private void insert(long assignee, long actor, int count, String status) {
    jdbcTemplate.update(
        "INSERT INTO task (office_id, title, memo, assignee_membership_id, due_date, status,"
            + " completed_at) SELECT ?, '업무 ' || n, '손님에게 전화하고 서류를 확인한다', ?, DATE"
            + " '2026-06-01' + n % 400, ?, CASE WHEN ? = 'DONE' THEN now() END FROM"
            + " generate_series(1, ?) n",
        office, assignee, status, status, count);
    jdbcTemplate.update(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " to_membership_id, actor_membership_id, created_at) SELECT office_id, 'TASK', id,"
            + " 'ASSIGN', assignee_membership_id, ?, now() FROM task t WHERE NOT EXISTS (SELECT 1"
            + " FROM work_assignment_event e WHERE e.target_type = 'TASK' AND e.target_id = t.id)",
        actor);
  }

  private void analyze() {
    for (String table : List.of("task", "work_share", "work_assignment_event")) {
      jdbcTemplate.execute("VACUUM ANALYZE " + table);
    }
  }

  @Test
  void 업무가_삼십만_건인_사무소에서_일치하는_업무가_없을_때의_시간을_잰다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    office = owner.office().getId();
    long me = owner.membership().getId();
    long other = agent.membership().getId();
    long third = staffIn(owner.office(), OfficeMembershipRole.AGENT).membership().getId();
    try {
      insert(me, me, TASKS, "TODO");
      insert(other, other, 3, "TODO");
      analyze();
      staff("none", "owner", null, other);
      staff("none", "agent", third, other);
      shares("todo10k", me, other, third, 10_000, "TODO");
      shares("todo100k", me, other, third, 100_000, "TODO");
      shares("todo300k", me, other, third, 300_003, "TODO");
      jdbcTemplate.update("DELETE FROM work_share");
      shares("done300k", me, other, third, 300_000, "DONE");
    } finally {
      Files.createDirectories(Path.of("build"));
      Files.writeString(Path.of("build/measure-slice.txt"), report.toString());
    }
  }
}
