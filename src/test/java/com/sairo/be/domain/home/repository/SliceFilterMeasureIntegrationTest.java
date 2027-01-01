package com.sairo.be.domain.home.repository;

import com.sairo.be.domain.home.repository.TaskRepository.DueRange;
import com.sairo.be.domain.home.repository.TaskRepository.ListFilter;
import com.sairo.be.domain.home.repository.TaskRepository.SliceOrder;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TableReads;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class SliceFilterMeasureIntegrationTest extends CustomerIntegrationTestBase {

  private static final int TASKS = 300_000;
  private static final DueRange ALL = new DueRange(null, null);

  @Autowired private TaskRepository tasks;
  @Autowired private PlatformTransactionManager transactions;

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

  private void raw(String name, String condition) {
    time(
        name,
        () -> {
          int found = 0;
          for (int level = 1; level <= 3 && found < 26; level++) {
            found +=
                jdbcTemplate
                    .queryForList(
                        "SELECT t.id FROM task t WHERE t.office_id = ? AND t.status IN ('TODO') AND"
                            + " t.status = 'TODO' AND t.importance = "
                            + level
                            + condition
                            + " ORDER BY t.due_date, t.due_time NULLS LAST, t.id LIMIT 26",
                        Long.class,
                        office)
                    .size();
          }
          return found;
        });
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
    try {
      insert(me, me, TASKS, "TODO");
      insert(other, other, 3, "TODO");
      analyze();
      for (Long who : new Long[] {null, me, other}) {
        String scope = who == null ? "office" : who == me ? "assignee300k" : "assignee3";
        slice(scope + " none", filter(who, null, null, null, null, null));
        slice(scope + " source", filter(who, "CONTRACT_BALANCE", null, null, null, null));
        slice(scope + " view=ASSIGNED", filter(who, null, "ASSIGNED", null, null, null));
        slice(scope + " view=SHARED", filter(who, null, "SHARED", null, null, null));
        slice(scope + " view=SHARED+member", filter(who, null, "SHARED", other, null, null));
        slice(
            scope + " source+ASSIGNED",
            filter(who, "CONTRACT_BALANCE", "ASSIGNED", null, null, null));
        slice(scope + " q", filter(who, null, null, null, "없는말", null));
        slice(
            scope + " due",
            filter(who, null, null, null, null, null),
            new DueRange(LocalDate.of(2030, 1, 1), null));
        slice(
            scope + " q+due",
            filter(who, null, null, null, "없는말", null),
            new DueRange(LocalDate.of(2026, 1, 1), LocalDate.of(2029, 1, 1)));
        slice(
            scope + " source=MANUAL+ASSIGNED", filter(who, "MANUAL", "ASSIGNED", null, null, null));
      }
      for (String view : List.of("ASSIGNED", "SHARED")) {
        ListFilter filter = filter(null, null, view, null, null, null);
        time("existing list count view=" + view, () -> (int) tasks.count(filter));
      }
      ListFilter sourceOnly = filter(null, "CONTRACT_BALANCE", null, null, null, null);
      time("existing list count source", () -> (int) tasks.count(sourceOnly));

      jdbcTemplate.execute(
          "CREATE INDEX ix_measure_source ON task (office_id, source_type, importance, due_date,"
              + " due_time, id) WHERE status = 'TODO'");
      analyze();
      report.append("MEASURE index source MB=%s%n".formatted(size("ix_measure_source")));
      for (Long who : new Long[] {null, me, other}) {
        String scope = who == null ? "office" : who == me ? "assignee300k" : "assignee3";
        slice(
            "indexed " + scope + " source",
            filter(who, "CONTRACT_BALANCE", null, null, null, null));
        slice(
            "indexed " + scope + " source+ASSIGNED",
            filter(who, "CONTRACT_BALANCE", "ASSIGNED", null, null, null));
        slice(
            "indexed " + scope + " source+SHARED",
            filter(who, "CONTRACT_BALANCE", "SHARED", null, null, null));
        slice(
            "indexed " + scope + " source+due",
            filter(who, "CONTRACT_BALANCE", null, null, null, null),
            new DueRange(LocalDate.of(2026, 1, 1), LocalDate.of(2029, 1, 1)));
        slice("indexed " + scope + " none", filter(who, null, null, null, null, null));
      }

      insert(me, other, 30_000, "DONE");
      jdbcTemplate.update(
          "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
              + " shared_by_membership_id, created_at) SELECT office_id, 'TASK', id, ?, ?, now()"
              + " FROM task WHERE status = 'DONE' ORDER BY id LIMIT 10000",
          other,
          me);
      analyze();
      slice("done10k office view=SHARED", filter(null, null, "SHARED", null, null, null));
      slice("done10k office view=SHARED+member", filter(null, null, "SHARED", other, null, null));
      slice("done30k office view=ASSIGNED", filter(null, null, "ASSIGNED", null, null, null));
      raw(
          "candidate done10k view=SHARED",
          " AND t.id = ANY (ARRAY(SELECT DISTINCT s.target_id FROM work_share s WHERE s.office_id ="
              + office
              + " AND s.target_type = 'TASK'))");
      jdbcTemplate.execute(
          "CREATE INDEX ix_measure_event ON work_assignment_event (office_id, target_id) WHERE"
              + " target_type = 'TASK' AND action IN ('ASSIGN','HANDOVER','RECALL','CLAIM') AND"
              + " to_membership_id <> actor_membership_id");
      analyze();
      String assignedByOther =
          "(SELECT (x.to_membership_id = t.assignee_membership_id AND x.actor_membership_id <>"
              + " t.assignee_membership_id) FROM work_assignment_event x WHERE x.office_id ="
              + " t.office_id AND x.target_type = 'TASK' AND x.target_id = t.id AND x.action IN"
              + " ('ASSIGN','HANDOVER','RECALL','CLAIM') ORDER BY x.id DESC LIMIT 1) IS TRUE";
      raw(
          "candidate done30k view=ASSIGNED",
          " AND t.id = ANY (ARRAY(SELECT DISTINCT e.target_id FROM work_assignment_event e WHERE"
              + " e.office_id = "
              + office
              + " AND e.target_type = 'TASK' AND e.action IN"
              + " ('ASSIGN','HANDOVER','RECALL','CLAIM') AND e.to_membership_id <>"
              + " e.actor_membership_id)) AND "
              + assignedByOther);

      jdbcTemplate.update(
          "UPDATE work_assignment_event SET actor_membership_id = CASE WHEN to_membership_id = ?"
              + " THEN ? ELSE ? END",
          me,
          other,
          me);
      analyze();
      slice("office view=PERSONAL", filter(null, null, "PERSONAL", null, null, null));
      slice("assignee300k view=PERSONAL", filter(me, null, "PERSONAL", null, null, null));
      ListFilter personal = filter(null, null, "PERSONAL", null, null, null);
      time("existing list count view=PERSONAL", () -> (int) tasks.count(personal));
    } finally {
      jdbcTemplate.execute("DROP INDEX IF EXISTS ix_measure_source");
      jdbcTemplate.execute("DROP INDEX IF EXISTS ix_measure_event");
      Files.createDirectories(Path.of("build"));
      Files.writeString(Path.of("build/measure.txt"), report.toString());
    }
  }

  @Test
  void 매물을_지정했을_때_단계별로_읽은_수를_적는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    office = owner.office().getId();
    long property = createProperty(cookieOf(owner), "업무 매물", categoryIdOf("APARTMENT"));
    insert(owner.membership().getId(), owner.membership().getId(), 20_000, "TODO");
    jdbcTemplate.update(
        "UPDATE task SET related_property_id = ? WHERE id IN (SELECT id FROM task ORDER BY id DESC"
            + " LIMIT 5)",
        property);
    ListFilter filter =
        new ListFilter(
            office,
            null,
            Set.of("TODO"),
            false,
            null,
            null,
            null,
            property,
            null,
            null,
            null,
            null);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              status.setRollbackOnly();
              jdbcTemplate.execute(
                  "CREATE INDEX IF NOT EXISTS ix_task_related_property ON task"
                      + " (related_property_id) WHERE related_property_id IS NOT NULL");
              jdbcTemplate.execute("ANALYZE task");
              for (SliceOrder order : SliceOrder.values()) {
                List<Long> ids = new ArrayList<>();
                var slice =
                    TableReads.of(
                        jdbcTemplate,
                        () ->
                            tasks.slice(filter, ALL, order, null, 26).stream()
                                .map(row -> row.task().id())
                                .forEach(ids::add));
                var more = TableReads.of(jdbcTemplate, () -> tasks.attributions(office, ids));
                report.append(
                    "MEASURE property %s found=%d slice=%d attributions=%d scans=%d%n"
                        .formatted(
                            order,
                            ids.size(),
                            slice.rows().get("task"),
                            more.rows().get("task"),
                            slice.scans().get("task") + more.scans().get("task")));
              }
              for (int level = 1; level <= 3; level++) {
                String sql =
                    "SELECT t.id FROM task t WHERE t.office_id = "
                        + office
                        + " AND t.status IN ('TODO') AND t.related_property_id = "
                        + property
                        + " AND t.status = 'TODO' AND t.importance = "
                        + level
                        + " ORDER BY t.due_date, t.due_time NULLS LAST, t.id LIMIT 26";
                report.append("MEASURE plan level ").append(level).append('\n');
                jdbcTemplate
                    .queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, String.class)
                    .forEach(line -> report.append("MEASURE   ").append(line).append('\n'));
                var inner =
                    TableReads.of(jdbcTemplate, () -> jdbcTemplate.queryForList(sql, Long.class));
                var planned =
                    TableReads.of(
                        jdbcTemplate,
                        () ->
                            jdbcTemplate.queryForList(
                                "EXPLAIN SELECT t.id FROM ("
                                    + sql
                                    + ") page JOIN task t ON t.id ="
                                    + " page.id",
                                String.class));
                report.append(
                    "MEASURE property level=%d inner=%d planning=%d%n"
                        .formatted(level, inner.rows().get("task"), planned.rows().get("task")));
              }
            });
    Files.createDirectories(Path.of("build"));
    Files.writeString(Path.of("build/measure-property.txt"), report.toString());
  }

  private String size(String index) {
    return jdbcTemplate.queryForObject(
        "SELECT (pg_relation_size(?::regclass) / 1048576)::text", String.class, index);
  }
}
