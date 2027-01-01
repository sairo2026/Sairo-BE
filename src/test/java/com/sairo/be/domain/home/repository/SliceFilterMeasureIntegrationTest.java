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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class SliceFilterMeasureIntegrationTest extends CustomerIntegrationTestBase {

  private static final int TASKS = 300_000;
  private static final DueRange ALL = new DueRange(null, null);

  @Autowired private TaskRepository tasks;

  private final StringBuilder report = new StringBuilder();
  private long office;

  private void time(String name, ListFilter filter, SliceOrder order, List<String> variants) {
    Map<String, List<Double>> times = new LinkedHashMap<>();
    Map<String, List<Long>> found = new LinkedHashMap<>();
    variants.forEach(variant -> times.put(variant, new ArrayList<>()));
    long started = System.nanoTime();
    int round = 0;
    while (round < 20 && (round < 5 || System.nanoTime() - started < 6e9)) {
      List<String> turn = new ArrayList<>(variants);
      Collections.rotate(turn, round++);
      for (String variant : turn) {
        TaskRepository.variant = variant;
        long began = System.nanoTime();
        var rows = tasks.slice(filter, ALL, order, null, 26);
        times.get(variant).add((System.nanoTime() - began) / 1e6);
        found.put(variant, rows.stream().map(row -> row.task().id()).toList());
      }
    }
    for (String variant : variants) {
      List<Double> taken = times.get(variant);
      double first = taken.getFirst();
      taken.sort(null);
      report.append(
          "MEASURE %s %s %s found=%d same=%s n=%d first=%.1f median=%.1f p95=%.1f%n"
              .formatted(
                  name,
                  order,
                  variant,
                  found.get(variant).size(),
                  found.get(variant).equals(found.get(variants.getFirst())),
                  taken.size(),
                  first,
                  taken.get(taken.size() / 2),
                  taken.get((int) Math.ceil(taken.size() * 0.95) - 1)));
    }
    TaskRepository.variant = "current";
  }

  private void plan(String name, ListFilter filter, String variant) {
    TaskRepository.variant = variant;
    TaskRepository.plans = new StringBuilder();
    tasks.slice(filter, ALL, SliceOrder.DUE_ASC, null, 26);
    report.append("PLANOF ").append(name).append(' ').append(variant).append('\n');
    report.append(TaskRepository.plans);
    TaskRepository.plans = null;
    TaskRepository.variant = "current";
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

  private static final List<String> ALL_VARIANTS = List.of("current", "guard", "after");

  private void cases(String name, Long viewer, Long owner) {
    for (SliceOrder order : List.of(SliceOrder.DUE_ASC, SliceOrder.IMPORTANCE)) {
      time(name + " office", filter(null, null, null, null, null, viewer), order, ALL_VARIANTS);
      time(name + " qnone", filter(null, null, null, null, "없는말", viewer), order, ALL_VARIANTS);
      time(
          name + " qrare", filter(null, null, null, null, "업무 29999", viewer), order, ALL_VARIANTS);
      time(name + " qall", filter(null, null, null, null, "업무", viewer), order, ALL_VARIANTS);
      time(name + " shared", filter(null, null, "SHARED", null, null, viewer), order, ALL_VARIANTS);
      time(
          name + " mine qnone",
          filter(owner, null, null, null, "없는말", viewer),
          order,
          ALL_VARIANTS);
    }
  }

  private void share(long other, long me, int count) {
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now()"
            + " FROM task ORDER BY (id * 7919) % 300007 LIMIT ? ON CONFLICT DO NOTHING",
        other, me, count);
    analyze();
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
      report.append(
          "SETTING parallel="
              + jdbcTemplate.queryForObject(
                  "SELECT current_setting('max_parallel_workers_per_gather')", String.class)
              + "\n");
      time(
          "0 owner qnone",
          filter(null, null, null, null, "없는말", null),
          SliceOrder.DUE_ASC,
          List.of("current"));
      plan("0 owner qnone", filter(null, null, null, null, "없는말", null), "current");
      for (int count : List.of(0, 1, 10_000, 100_000)) {
        share(other, me, count);
        cases(count + " outsider", third, me);
        if (count > 1) {
          cases(count + " participant", other, me);
        }
        for (String variant : ALL_VARIANTS) {
          plan(count + " qnone", filter(null, null, null, null, "없는말", third), variant);
          plan(count + " qall", filter(null, null, null, null, "업무", third), variant);
        }
      }
      jdbcTemplate.execute("ALTER SYSTEM SET max_parallel_workers_per_gather = 0");
      jdbcTemplate.queryForList("SELECT pg_reload_conf()");
      Thread.sleep(1_000);
      time(
          "serial owner qnone",
          filter(null, null, null, null, "없는말", null),
          SliceOrder.DUE_ASC,
          List.of("current"));
      time(
          "serial outsider qnone",
          filter(null, null, null, null, "없는말", third),
          SliceOrder.DUE_ASC,
          ALL_VARIANTS);
    } finally {
      Files.createDirectories(Path.of("build"));
      Files.writeString(Path.of("build/measure-slice.txt"), report.toString());
    }
  }
}
