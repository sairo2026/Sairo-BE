package com.sairo.be.domain.home.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.ops.service.TaskViewFaultAlertService;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.DeployedRoles;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.RuntimeRoleDataSource;
import com.sairo.be.support.TaskViewCheck;
import com.sairo.be.support.fixture.TestData;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@Import(RuntimeRoleDataSource.Config.class)
class TaskViewRuntimeRoleIntegrationTest extends CustomerIntegrationTestBase {

  private static final int MIGRATION = 182;
  private static final List<String> TABLES =
      List.of("task_view_control", "task_view_count", "task_view_delta", "task_view_fault");
  private static final List<String> OPERATOR_TABLES =
      List.of("task_view_control", "task_view_fault");
  private static final List<String> FUNCTIONS =
      List.of(
          "sairo_task_view_kind(bigint, bigint, bigint, text)",
          "sairo_task_view_failed(text, text)",
          "sairo_task_view_assign()",
          "sairo_task_view_sync(bigint[])",
          "sairo_task_view_backfill(bigint, integer)",
          "sairo_task_view_source_changed()",
          "sairo_task_view_compact(boolean)",
          "sairo_task_view_counted()",
          "sairo_task_view_switch(boolean)",
          "sairo_task_view_clear(bigint, integer)",
          "sairo_task_view_finish()");

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;
  @Autowired private TaskRepository tasks;
  @Autowired private TaskViewFaultAlertService alerts;

  private DeployedRoles roles;

  @BeforeEach
  void applyRoles() throws Exception {
    roles = new DeployedRoles(postgres);
    roles.apply();
  }

  @AfterEach
  void removeRoles() throws Exception {
    roles.remove();
  }

  @Test
  void 검증_SQL은_열과_제약과_색인과_방아쇠와_함수와_권한이_하나라도_다르면_거절한다() throws Exception {
    List<String> changes = new ArrayList<>();
    for (String table : TABLES) {
      for (String change :
          DeployedRoles.privilegeDrift(
              "public." + table,
              List.of("SELECT"),
              OPERATOR_TABLES.contains(table) ? List.of("SELECT") : List.of())) {
        if (!change.contains("(id)") && !change.contains("GRANT OPTION")) {
          changes.add(change);
        }
      }
      changes.add("ALTER TABLE public." + table + " ADD COLUMN extra integer");
    }
    changes.add("ALTER TABLE public.task_view_delta ALTER status DROP NOT NULL");
    changes.add("ALTER TABLE public.task_view_control ALTER state DROP NOT NULL");
    changes.add("UPDATE public.task_view_control SET state = 'EMPTY'");
    changes.add("UPDATE public.task_view_control SET state = 'STALE'");
    changes.add("DELETE FROM public.task_view_control");
    changes.add("ALTER TABLE public.task_view_count DROP CONSTRAINT task_view_count_pkey");
    changes.add("ALTER TABLE public.task ALTER view_kind SET DEFAULT 'PERSONAL'");
    changes.add("ALTER TABLE public.task ALTER view_kind TYPE varchar(20)");
    changes.add("ALTER TABLE public.task DROP CONSTRAINT task_view_kind_check");
    changes.add("DROP INDEX public.ix_task_office_view_due");
    changes.add("DROP INDEX public.ix_task_view_pending");
    for (String function : FUNCTIONS) {
      changes.add("GRANT EXECUTE ON FUNCTION public." + function + " TO " + DeployedRoles.MEMBER);
      changes.add("GRANT EXECUTE ON FUNCTION public." + function + " TO PUBLIC");
      changes.add("ALTER FUNCTION public." + function + " RESET search_path");
      if (!function.startsWith("sairo_task_view_kind")) {
        changes.add("ALTER FUNCTION public." + function + " SECURITY INVOKER");
      }
    }
    for (String trigger :
        List.of(
            "task_view_assign ON public.task",
            "task_view_updated ON public.task",
            "task_view_cleared ON public.task",
            "work_share_task_view_deleted ON public.work_share",
            "work_assignment_event_task_view_inserted ON public.work_assignment_event")) {
      changes.add("DROP TRIGGER " + trigger);
    }
    changes.add("ALTER TABLE public.task DISABLE TRIGGER task_view_inserted");
    roles.assertVerifyRejects(MIGRATION, changes);
  }

  @Test
  void 검증_SQL은_채우지_않은_업무나_어긋난_건수를_거절하고_되돌리기는_끝까지_실행된다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    task(owner);
    assertThat(roles.verified(MIGRATION)).isTrue();
    assertThat(roles.verifiedAfter(MIGRATION, "UPDATE public.task SET view_kind = NULL")).isFalse();
    assertThat(roles.verifiedAfter(MIGRATION, "UPDATE public.task_view_delta SET task_delta = 2"))
        .isFalse();
    roles.rehearseRollback(MIGRATION);
    assertThat(roles.verified(MIGRATION)).isTrue();
  }

  @Test
  void 검사_조건을_확인한_이전의_검증은_조건이_없거나_확인되지_않으면_거절한다() throws Exception {
    roles.assertVerifyRejects(
        183,
        List.of(
            "ALTER TABLE public.task DROP CONSTRAINT task_view_kind_check",
            "ALTER TABLE public.task DROP CONSTRAINT task_view_kind_check,"
                + " ADD CONSTRAINT task_view_kind_check CHECK (view_kind IN ('PERSONAL',"
                + " 'ASSIGNED', 'SHARED', 'SHARED_AUTO')) NOT VALID"));
    roles.rehearseRollback(183);
    assertThat(roles.verified(183)).isTrue();
  }

  @Test
  void 끄고_비우고_다시_켜는_어느_단계에서도_검증_SQL은_어긋난_상태만_거절한다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    for (int i = 0; i < 1_203; i++) {
      task(owner);
    }
    TaskViewCheck.run(postgres, "stop-task-view.sql");
    assertThat(TaskViewCheck.state(jdbcTemplate)).isEqualTo("STALE");
    assertOffVerified();

    roles.admin("SELECT public.sairo_task_view_clear(NULL, NULL)");
    roles.admin("SELECT public.sairo_task_view_clear(NULL, NULL)");
    assertThat(TaskViewCheck.state(jdbcTemplate)).isEqualTo("EMPTY");
    assertOffVerified();
    assertThat(roles.verifiedAfter(MIGRATION, "UPDATE public.task SET view_kind = 'PERSONAL'"))
        .isFalse();
    task(owner);
    TaskViewCheck.assertConsistent(jdbcTemplate);

    assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
    assertThat(roles.verified(MIGRATION)).isTrue();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT sum(task_count)::bigint FROM task_view_count", Long.class))
        .isEqualTo(1_204);
    assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
  }

  private void assertOffVerified() throws Exception {
    roles.assertVerifyRejects(
        MIGRATION,
        List.of(
            "ALTER TABLE public.task ENABLE TRIGGER task_view_inserted",
            "ALTER TABLE public.work_share ENABLE TRIGGER work_share_task_view_deleted",
            "UPDATE public.task_view_control SET state = 'READY'",
            "UPDATE public.task_view_control SET state = 'FILLING'",
            "DELETE FROM public.task_view_control",
            "CREATE INDEX ix_task_view_pending ON public.task (id)"));
  }

  private long task(TestData.Staff staff) {
    return jdbcTemplate.queryForObject(
        "INSERT INTO task (office_id, title, assignee_membership_id, due_date) VALUES (?, '업무', ?,"
            + " current_date) RETURNING id",
        Long.class,
        staff.office().getId(),
        staff.membership().getId());
  }

  @Test
  void 두_서버의_권한으로_업무와_공유와_배정을_바꿔도_구분과_건수가_맞는다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    long ownerId = owner.membership().getId();
    long agentId = agent.membership().getId();
    for (String role : List.of(DeployedRoles.MEMBER, DeployedRoles.OPERATOR)) {
      long shared = task(owner);
      long removed = task(owner);
      RuntimeRoleDataSource.as(
          dataSource,
          role,
          () -> {
            assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class))
                .isEqualTo(role);
            if (role.equals(DeployedRoles.MEMBER)) {
              jdbcTemplate.update(
                  "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
                      + " shared_by_membership_id, created_at) VALUES (?, 'TASK', ?, ?, ?, now())",
                  office,
                  shared,
                  agentId,
                  ownerId);
              jdbcTemplate.update(
                  "UPDATE task SET assignee_membership_id = ? WHERE id = ?", agentId, removed);
              jdbcTemplate.update(
                  "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
                      + " to_membership_id, actor_membership_id, created_at) VALUES (?, 'TASK', ?,"
                      + " 'ASSIGN', ?, ?, now())",
                  office,
                  removed,
                  agentId,
                  ownerId);
              assertThat(kinds(shared, removed)).containsExactly("SHARED", "ASSIGNED");
            }
            jdbcTemplate.update("DELETE FROM work_share WHERE target_id = ?", shared);
            jdbcTemplate.update("DELETE FROM task WHERE id = ?", removed);
          });
      assertThat(kinds(shared, removed)).containsExactly("PERSONAL");
      TaskViewCheck.assertConsistent(jdbcTemplate);
    }
  }

  @Test
  void 보기_구분_저장이_실패해도_회원_권한의_업무와_공유는_저장되고_목록은_이전_조회로_돌아가며_운영자에게_알린다() throws Exception {
    TestData.Staff owner = newStaff(OfficeMembershipRole.OWNER);
    TestData.Staff agent = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    long office = owner.office().getId();
    assertThat(tasks.viewsReady(office)).isTrue();
    roles.admin("ALTER TABLE task_view_delta ADD CONSTRAINT broken CHECK (false) NOT VALID");
    try {
      RuntimeRoleDataSource.as(
          dataSource,
          DeployedRoles.MEMBER,
          () -> {
            long saved = task(owner);
            jdbcTemplate.update(
                "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
                    + " shared_by_membership_id, created_at) VALUES (?, 'TASK', ?, ?, ?, now())",
                office,
                saved,
                agent.membership().getId(),
                owner.membership().getId());
            assertThat(
                    jdbcTemplate.queryForList(
                        "SELECT id FROM task WHERE id = ?", Long.class, saved))
                .hasSize(1);
            assertThat(
                    jdbcTemplate.queryForList(
                        "SELECT place || ' ' || error_code FROM task_view_fault", String.class))
                .containsExactly("COUNT 23514");
            assertThat(tasks.viewsReady(office)).isFalse();
            for (String denied :
                List.of(
                    "INSERT INTO task_view_fault (place, error_code) VALUES ('COUNT', '23514')",
                    "UPDATE task_view_fault SET error_code = '00000'",
                    "DELETE FROM task_view_fault",
                    "TRUNCATE task_view_fault",
                    "SELECT sairo_task_view_failed('COUNT', '23514')",
                    "UPDATE task_view_control SET state = 'READY'")) {
              assertThatThrownBy(() -> jdbcTemplate.execute(denied))
                  .as(denied)
                  .rootCause()
                  .hasMessageContaining("permission denied");
            }
          });
      assertThat(roles.verified(MIGRATION)).isTrue();
      for (int i = 0; i < 2; i++) {
        RuntimeRoleDataSource.as(dataSource, DeployedRoles.OPERATOR, alerts::check);
        assertThat(incidents("DETECTED")).isEqualTo(1);
      }
    } finally {
      roles.admin("ALTER TABLE task_view_delta DROP CONSTRAINT broken");
    }
    TaskViewCheck.run(postgres, "stop-task-view.sql");
    assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
    assertThat(tasks.viewsReady(office)).isTrue();
    TaskViewCheck.assertConsistent(jdbcTemplate);
    RuntimeRoleDataSource.as(dataSource, DeployedRoles.OPERATOR, alerts::check);
    assertThat(incidents("DETECTED")).isZero();
    assertThat(incidents("RECOVERED")).isEqualTo(1);
    jdbcTemplate.update("DELETE FROM incident_log WHERE title LIKE '[업무 목록]%'");
  }

  private long incidents(String status) {
    return jdbcTemplate.queryForObject(
        "SELECT count(*) FROM incident_log WHERE title LIKE '[업무 목록]%' AND status = ?",
        Long.class, status);
  }

  private List<String> kinds(long first, long second) {
    return jdbcTemplate.queryForList(
        "SELECT view_kind FROM task WHERE id IN (?, ?) ORDER BY id", String.class, first, second);
  }
}
