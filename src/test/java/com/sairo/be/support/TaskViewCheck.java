package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

public final class TaskViewCheck {

  public static final String WRONG_KINDS =
      """
      SELECT t.id || ':' || coalesce(t.view_kind, 'NULL') FROM task t
      LEFT JOIN LATERAL (
        SELECT x.to_membership_id, x.actor_membership_id FROM work_assignment_event x
        WHERE x.office_id = t.office_id AND x.target_type = 'TASK' AND x.target_id = t.id
          AND x.action NOT IN ('SHARE', 'UNSHARE')
        ORDER BY x.id DESC LIMIT 1) e ON true
      LEFT JOIN (
        SELECT DISTINCT s.office_id, s.target_id FROM work_share s WHERE s.target_type = 'TASK'
      ) s ON s.office_id = t.office_id AND s.target_id = t.id
      WHERE t.view_kind IS DISTINCT FROM CASE
        WHEN s.target_id IS NOT NULL AND t.source_type = 'MANUAL' THEN 'SHARED'
        WHEN s.target_id IS NOT NULL THEN 'SHARED_AUTO'
        WHEN e.to_membership_id = t.assignee_membership_id
          AND e.actor_membership_id <> t.assignee_membership_id THEN 'ASSIGNED'
        ELSE 'PERSONAL' END
      ORDER BY 1
      """;

  public static final String WRONG_COUNTS =
      """
      SELECT concat_ws(':', office_id, view_kind, status, source_type, assignee_membership_id,
                       sum(actual), sum(stored))
      FROM (
        SELECT office_id, view_kind, status, source_type, assignee_membership_id,
               1 AS actual, 0 AS stored FROM task WHERE view_kind IS NOT NULL
        UNION ALL
        SELECT office_id, view_kind, status, source_type, assignee_membership_id, 0, task_count
        FROM task_view_count
        UNION ALL
        SELECT office_id, view_kind, status, source_type, assignee_membership_id, 0, task_delta
        FROM task_view_delta
      ) x
      GROUP BY office_id, view_kind, status, source_type, assignee_membership_id
      HAVING sum(actual) <> sum(stored)
      ORDER BY 1
      """;

  private static final Path DEPLOYED = Path.of("deploy/db-runtime");

  private TaskViewCheck() {}

  public static List<String> turnOnSteps() {
    List<String> steps = new ArrayList<>();
    steps.add("SELECT sairo_task_view_clear(NULL, NULL)");
    steps.add("SELECT sairo_task_view_clear(NULL, NULL)");
    steps.add("SELECT sairo_task_view_switch(true)");
    steps.add("SELECT sairo_task_view_backfill(NULL, NULL)");
    try (var lines = Files.lines(DEPLOYED.resolve("start-task-view.sql"))) {
      lines
          .filter(line -> line.startsWith("CREATE INDEX CONCURRENTLY "))
          .map(line -> line.replace("INDEX CONCURRENTLY ", "INDEX "))
          .forEach(steps::add);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
    steps.add("SELECT sairo_task_view_finish()");
    return steps;
  }

  public static void turnOn(JdbcTemplate jdbc) {
    if (!"READY".equals(state(jdbc))) {
      turnOnSteps().forEach(jdbc::execute);
    }
  }

  public static String state(JdbcTemplate jdbc) {
    return jdbc.queryForObject("SELECT state FROM task_view_control", String.class);
  }

  public static List<String> run(PostgreSQLContainer postgres, String script) throws Exception {
    String target = "/tmp/" + script;
    postgres.copyFileToContainer(MountableFile.forHostPath(DEPLOYED.resolve(script)), target);
    var result =
        postgres.execInContainer(
            "psql",
            "-X",
            "-At",
            "-U",
            postgres.getUsername(),
            "-d",
            postgres.getDatabaseName(),
            "-f",
            target);
    assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    return result.getStdout().lines().toList();
  }

  public static void assertConsistent(JdbcTemplate jdbc) {
    if ("STALE".equals(state(jdbc))) {
      return;
    }
    if ("EMPTY".equals(state(jdbc))) {
      assertThat(jdbc.queryForList("SELECT id FROM task WHERE view_kind IS NOT NULL")).isEmpty();
      assertThat(jdbc.queryForList("SELECT * FROM task_view_count")).isEmpty();
      assertThat(jdbc.queryForList("SELECT * FROM task_view_delta")).isEmpty();
      return;
    }
    assertThat(jdbc.queryForList("SELECT * FROM task_view_fault")).isEmpty();
    List<String> kinds = jdbc.queryForList(WRONG_KINDS, String.class);
    List<String> counts = jdbc.queryForList(WRONG_COUNTS, String.class);
    assertThat(kinds).as("업무 보기 구분이 공유와 배정 이력에 맞아야 한다").isEmpty();
    assertThat(counts).as("저장된 업무 건수가 실제 건수와 같아야 한다").isEmpty();
  }
}
