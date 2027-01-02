package com.sairo.be.domain.home.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.domain.home.repository.TaskRepository.DuePosition;
import com.sairo.be.domain.home.repository.TaskRepository.DueRange;
import com.sairo.be.domain.home.repository.TaskRepository.ListFilter;
import com.sairo.be.domain.home.repository.TaskRepository.SliceOrder;
import com.sairo.be.domain.home.repository.TaskRepository.TaskListRow;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.TaskViewCheck;
import com.sairo.be.support.fixture.TestData;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class TaskViewEquivalenceIntegrationTest extends CustomerIntegrationTestBase {

  private static final int TASKS = 360;
  private static final List<Set<String>> STATUSES =
      List.of(Set.of("TODO"), Set.of("DONE", "CANCELLED"), Set.of("TODO", "DONE", "CANCELLED"));
  private static final String SHARED =
      "EXISTS (SELECT FROM work_share s WHERE s.office_id = t.office_id AND s.target_type = 'TASK'"
          + " AND s.target_id = t.id)";
  private static final String LATEST =
      " FROM work_assignment_event e WHERE e.office_id = t.office_id AND e.target_type = 'TASK'"
          + " AND e.target_id = t.id AND e.action IN ('ASSIGN','HANDOVER','RECALL','CLAIM')"
          + " ORDER BY e.id DESC LIMIT 1) IS TRUE";
  private static final String GIVEN =
      "(SELECT e.to_membership_id = t.assignee_membership_id AND e.actor_membership_id <>"
          + " t.assignee_membership_id"
          + LATEST;

  @Autowired private JdbcClient jdbcClient;
  @Autowired private PlatformTransactionManager transactions;

  private TestData.Staff owner;
  private TestData.Staff first;
  private TestData.Staff second;
  private TestData.Staff deputy;
  private TestData.Staff outsider;
  private long office;

  private record Viewer(String name, Long assignee, boolean deputy, Long viewer) {}

  @BeforeEach
  void seed() {
    owner = newStaff(OfficeMembershipRole.OWNER);
    first = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    second = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    deputy = staffIn(owner.office(), OfficeMembershipRole.DEPUTY);
    outsider = newStaff(OfficeMembershipRole.OWNER);
    office = owner.office().getId();
    Random random = new Random(20270102);
    List<Long> members = List.of(id(owner), id(first), id(second), id(deputy));
    for (int i = 0; i < TASKS; i++) {
      String source = random.nextInt(5) == 0 ? "VISIT" : "MANUAL";
      long task = task(office, members.get(random.nextInt(4)), source, random);
      if (random.nextInt(10) < 4) {
        for (long member : members) {
          if (random.nextInt(3) == 0) {
            share(office, task, member, members.get(random.nextInt(3)));
          }
        }
      }
      for (int event = random.nextInt(3); event > 0; event--) {
        assign(
            office,
            task,
            members.get(random.nextInt(4)),
            members.get(random.nextInt(4)),
            members.get(random.nextInt(4)),
            List.of("ASSIGN", "HANDOVER", "RECALL", "CLAIM", "SHARE").get(random.nextInt(5)));
      }
      if (random.nextInt(4) == 0) {
        jdbcTemplate.update(
            "UPDATE task SET assignee_membership_id = ? WHERE id = ?",
            members.get(random.nextInt(4)),
            task);
      }
    }
    for (int i = 0; i < 20; i++) {
      long task = task(outsider.office().getId(), id(outsider), "MANUAL", random);
      if (i % 2 == 0) {
        share(outsider.office().getId(), task, id(outsider), id(outsider));
      }
    }
    jdbcTemplate.execute("ANALYZE task, work_share, work_assignment_event");
  }

  private static long id(TestData.Staff staff) {
    return staff.membership().getId();
  }

  private long task(long officeId, long assignee, String source, Random random) {
    String status = List.of("TODO", "DONE", "CANCELLED").get(random.nextInt(3));
    return jdbcTemplate.queryForObject(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time, status,"
            + " source_type, source_id, completed_at) VALUES (?, '업무', ?, DATE '2027-01-01' + ?,"
            + " CASE WHEN ? THEN NULL ELSE TIME '09:00' + make_interval(mins => ?) END, ?, ?, ?,"
            + " CASE WHEN ? = 'DONE' THEN now() END) RETURNING id",
        Long.class,
        officeId,
        assignee,
        random.nextInt(6),
        random.nextInt(3) == 0,
        random.nextInt(3),
        status,
        source,
        source.equals("MANUAL") ? null : 1000L + random.nextInt(1_000_000),
        status);
  }

  private void share(long officeId, long task, long member, long by) {
    jdbcTemplate.update(
        "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
            + " shared_by_membership_id, created_at) VALUES (?, 'TASK', ?, ?, ?, now())",
        officeId,
        task,
        member,
        by);
  }

  private void assign(long officeId, long task, long to, long origin, long actor, String action) {
    jdbcTemplate.update(
        "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
            + " to_membership_id, origin_membership_id, actor_membership_id, created_at) VALUES"
            + " (?, 'TASK', ?, ?, ?, ?, ?, now())",
        officeId,
        task,
        action,
        to,
        origin,
        actor);
  }

  private List<Viewer> viewers() {
    return List.of(
        new Viewer("대표", null, false, null),
        new Viewer("대표가 고른 담당자", id(first), false, null),
        new Viewer("직원", null, false, id(first)),
        new Viewer("다른 직원", null, false, id(second)),
        new Viewer("직원이 고른 담당자", id(second), false, id(first)),
        new Viewer("보조원", id(deputy), true, null));
  }

  private ListFilter filter(Viewer viewer, Set<String> statuses, String view, Set<String> sources) {
    return new ListFilter(
        office,
        viewer.assignee(),
        statuses,
        viewer.deputy(),
        viewer.deputy() ? viewer.assignee() : null,
        sources,
        null,
        null,
        null,
        view,
        null,
        viewer.viewer());
  }

  private List<Long> expected(
      Viewer viewer, Set<String> statuses, String view, Set<String> sources, DueRange due) {
    StringBuilder sql = new StringBuilder("SELECT t.id FROM task t WHERE t.office_id = " + office);
    sql.append(" AND t.status IN ('").append(String.join("','", statuses)).append("')");
    if (viewer.assignee() != null) {
      sql.append(" AND t.assignee_membership_id = ").append(viewer.assignee());
    }
    if (viewer.deputy()) {
      sql.append(" AND t.source_type NOT LIKE 'CONTRACT%'");
    }
    if (sources != null) {
      sql.append(" AND t.source_type IN ('").append(String.join("','", sources)).append("')");
    }
    if (due.from() != null) {
      sql.append(" AND t.due_date >= DATE '").append(due.from()).append("'");
    }
    if (due.to() != null) {
      sql.append(" AND t.due_date <= DATE '").append(due.to()).append("'");
    }
    if (viewer.viewer() != null) {
      sql.append(
          """
           AND (t.source_type <> 'MANUAL' OR t.assignee_membership_id = :v OR NOT %s
             OR EXISTS (SELECT FROM work_share s WHERE s.office_id = t.office_id
               AND s.target_type = 'TASK' AND s.target_id = t.id
               AND :v IN (s.membership_id, s.shared_by_membership_id))
             OR (SELECT e.to_membership_id = t.assignee_membership_id
               AND (e.origin_membership_id = :v
                 OR (e.action IN ('ASSIGN','HANDOVER') AND e.actor_membership_id = :v)) %s)
          """
              .formatted(SHARED, LATEST)
              .replace(":v", viewer.viewer().toString()));
    }
    if (view != null) {
      sql.append(
          switch (view) {
            case "SHARED" -> " AND " + SHARED;
            case "ASSIGNED" -> " AND NOT " + SHARED + " AND " + GIVEN;
            default -> " AND NOT " + SHARED + " AND NOT (" + GIVEN + ")";
          });
    }
    return jdbcTemplate.queryForList(
        sql + " ORDER BY t.due_date, t.due_time NULLS LAST, t.id", Long.class);
  }

  private static List<Long> ids(List<TaskListRow> rows) {
    return rows.stream().map(row -> row.task().id()).toList();
  }

  @Test
  void 저장된_구분으로_읽어도_건수와_순서와_쪽과_열람_범위가_원래_조건과_같다() {
    var repository = new TaskRepository(jdbcClient);
    assertThat(repository.viewsReady(office)).isTrue();
    DueRange all = new DueRange(null, null);
    int compared = 0;
    for (Viewer viewer : viewers()) {
      for (String view : Arrays.asList(null, "SHARED", "ASSIGNED", "PERSONAL")) {
        for (Set<String> statuses : STATUSES) {
          for (Set<String> sources : Arrays.asList(null, Set.of("VISIT"), Set.of("MANUAL"))) {
            ListFilter filter = filter(viewer, statuses, view, sources);
            List<Long> expected = expected(viewer, statuses, view, sources, all);
            String label = viewer + " " + view + " " + statuses + " " + sources;
            compared += expected.size();

            assertThat(repository.count(filter, true)).as(label).isEqualTo(expected.size());
            assertThat(repository.count(filter)).as(label).isEqualTo(expected.size());
            for (int offset : new int[] {0, 1, 24, 25, expected.size() - 1, expected.size()}) {
              int from = Math.min(Math.max(offset, 0), expected.size());
              assertThat(ids(repository.list(filter, 25, from, true)))
                  .as(label + " " + from)
                  .isEqualTo(expected.subList(from, Math.min(from + 25, expected.size())));
            }
          }
        }
      }
    }
    assertThat(compared).isGreaterThan(5_000);
  }

  @Test
  void 이어보기도_앞뒤_순서와_기한_범위에서_원래_조건과_같은_업무를_한_번씩_낸다() {
    var repository = new TaskRepository(jdbcClient);
    List<DueRange> ranges =
        List.of(
            new DueRange(null, null),
            new DueRange(LocalDate.of(2027, 1, 2), LocalDate.of(2027, 1, 4)));
    for (Viewer viewer : viewers()) {
      for (String view : Arrays.asList(null, "SHARED", "ASSIGNED", "PERSONAL")) {
        for (Set<String> statuses : STATUSES) {
          for (DueRange due : ranges) {
            List<Long> expected = expected(viewer, statuses, view, null, due);
            ListFilter filter = filter(viewer, statuses, view, null);
            String label = viewer + " " + view + " " + statuses + " " + due;
            assertThat(traverse(repository, filter, due, SliceOrder.DUE_ASC))
                .as(label)
                .isEqualTo(expected);
            assertThat(traverse(repository, filter, due, SliceOrder.DUE_DESC))
                .as(label)
                .isEqualTo(expected.reversed());
          }
        }
      }
    }
  }

  private static List<Long> traverse(
      TaskRepository repository, ListFilter filter, DueRange due, SliceOrder order) {
    List<Long> found = new ArrayList<>();
    DuePosition after = null;
    while (true) {
      List<TaskListRow> rows = repository.slice(filter, due, order, after, 23, true);
      if (rows.isEmpty()) {
        return found;
      }
      found.addAll(ids(rows));
      var last = rows.getLast().task();
      int second = last.dueTime() == null ? TaskRepository.NO_TIME : last.dueTime().toSecondOfDay();
      after = new DuePosition(0, last.dueDate(), second, last.id());
    }
  }

  @Test
  void 저장된_구분이_낡아도_볼_수_없는_업무는_나오지_않는다() {
    var repository = new TaskRepository(jdbcClient);
    DueRange all = new DueRange(null, null);
    for (String stale : List.of("PERSONAL", "ASSIGNED", "SHARED_AUTO", "SHARED")) {
      new TransactionTemplate(transactions)
          .executeWithoutResult(
              status -> {
                status.setRollbackOnly();
                jdbcTemplate.execute("SET LOCAL session_replication_role = replica");
                jdbcTemplate.update("UPDATE task SET view_kind = ?", stale);
                for (Viewer viewer : viewers()) {
                  Set<Long> visible =
                      Set.copyOf(expected(viewer, STATUSES.getLast(), null, null, all));
                  for (String view : Arrays.asList(null, "SHARED", "ASSIGNED", "PERSONAL")) {
                    ListFilter filter = filter(viewer, STATUSES.getLast(), view, null);
                    assertThat(visible)
                        .as(stale + " " + viewer + " " + view)
                        .containsAll(ids(repository.list(filter, TASKS, 0, true)))
                        .containsAll(traverse(repository, filter, all, SliceOrder.DUE_ASC));
                  }
                }
              });
    }
  }

  @Test
  void 채우지_않은_업무가_남은_사무소는_원래_조건으로_읽는다() throws Exception {
    var repository = new TaskRepository(jdbcClient);
    Viewer agent = viewers().get(2);
    List<Long> expected = expected(agent, STATUSES.getLast(), null, null, new DueRange(null, null));
    long pending = expected.stream().min(Comparator.naturalOrder()).orElseThrow();
    jdbcTemplate.update("UPDATE task SET view_kind = NULL WHERE id = ?", pending);

    assertThat(repository.viewsReady(office)).isFalse();
    assertThat(repository.viewsReady(outsider.office().getId())).isTrue();
    assertShown(expected);

    jdbcTemplate.queryForList("SELECT sairo_task_view_backfill(NULL, 500)");
    assertThat(repository.viewsReady(office)).isTrue();
  }

  private void assertShown(List<Long> expected) throws Exception {
    var body =
        AuthFlowSupport.json(
            mockMvc.perform(authedGet("/api/tasks?size=100", cookieOf(first))).andReturn());
    List<Long> shown = new ArrayList<>();
    body.get("items").forEach(item -> shown.add(item.get("taskId").longValue()));
    assertThat(shown).isEqualTo(expected.subList(0, Math.min(100, expected.size())));
    assertThat(body.get("totalElements").intValue()).isEqualTo(expected.size());
  }

  @Test
  void 끄면_모두_채워져_있어도_원래_조건으로_읽고_다시_켜야_저장된_구분을_쓴다() throws Exception {
    var repository = new TaskRepository(jdbcClient);
    DueRange all = new DueRange(null, null);
    Viewer agent = viewers().get(2);
    assertThat(repository.viewsReady(office)).isTrue();

    jdbcTemplate.queryForList("SELECT sairo_task_view_switch(false)");
    assertThat(repository.viewsReady(office)).isFalse();
    jdbcTemplate.update("DELETE FROM work_share WHERE office_id = ?", office);
    List<Long> expected = expected(agent, STATUSES.getLast(), null, null, all);
    assertShown(expected);

    TaskViewCheck.turnOn(jdbcTemplate);
    assertThat(repository.viewsReady(office)).isTrue();
    assertThat(ids(repository.list(filter(agent, STATUSES.getLast(), null, null), TASKS, 0, true)))
        .isEqualTo(expected);
    assertShown(expected);
  }
}
