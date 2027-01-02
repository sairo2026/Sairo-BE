package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.support.TaskViewCheck;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntPredicate;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Timeout(value = 5, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class TaskViewMigrationTest {

  private static final String EVENT =
      "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
          + " to_membership_id, origin_membership_id, actor_membership_id, created_at)"
          + " SELECT t.office_id, 'TASK', t.id, '%s', t.assignee_membership_id, %d, %d, now()"
          + " FROM task t WHERE %s";
  private static final String SHARE =
      "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
          + " shared_by_membership_id, created_at) SELECT t.office_id, 'TASK', t.id, %d, %d, now()"
          + " FROM task t WHERE %s ON CONFLICT DO NOTHING";
  private static final String TASK =
      "INSERT INTO task (office_id, title, assignee_membership_id, due_date, status,"
          + " completed_at) SELECT %d, '업무', %d, current_date, CASE WHEN g %% 4 = 0 THEN 'DONE'"
          + " ELSE 'TODO' END, CASE WHEN g %% 4 = 0 THEN now() END"
          + " FROM generate_series(1, %d) g";

  private final PostgreSQLContainer postgres =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

  private long office;
  private long owner;
  private long agent;
  private long other;

  @BeforeEach
  void start() throws Exception {
    postgres.start();
    migrate("169", "off");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      office =
          number(
              statement,
              "INSERT INTO office (name, entity_type, registration_authority,"
                  + " real_estate_license_number, business_registration_number,"
                  + " representative_name, representative_phone, address) VALUES ('사무소',"
                  + " 'INDIVIDUAL', '등록관청', 'LIC-1', '1234567890', '대표', '010-0000-0000',"
                  + " '주소') RETURNING id");
      owner = member(statement, "OWNER");
      agent = member(statement, "AGENT");
      other = member(statement, "AGENT");
      statement.execute(TASK.formatted(office, agent, 60));
      statement.execute(EVENT.formatted("ASSIGN", owner, owner, "t.id % 3 = 0"));
      statement.execute(EVENT.formatted("CLAIM", owner, agent, "t.id % 6 = 0"));
      statement.execute(SHARE.formatted(other, agent, "t.id % 5 = 0"));
    }
  }

  @AfterEach
  void stop() {
    postgres.stop();
  }

  private long member(Statement statement, String role) throws SQLException {
    return number(
        statement,
        "WITH u AS (INSERT INTO app_user (kakao_provider_key, name) VALUES (gen_random_uuid()::text,"
            + " '구성원') RETURNING id) INSERT INTO office_membership (office_id, user_id, role,"
            + " status, approved_at) SELECT "
            + office
            + ", id, '"
            + role
            + "', 'APPROVED', now() FROM u RETURNING id");
  }

  private void migrate(String target, String deferred) {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .initSql("SET sairo.defer_customer_phone_pair_backfill = '" + deferred + "'")
        .locations("filesystem:src/main/resources/db/migration")
        .target(target)
        .load()
        .migrate();
  }

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private static long number(Statement statement, String sql) throws SQLException {
    try (ResultSet rs = statement.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static List<String> texts(Statement statement, String sql) throws SQLException {
    List<String> found = new ArrayList<>();
    try (ResultSet rs = statement.executeQuery(sql)) {
      while (rs.next()) {
        found.add(rs.getString(1));
      }
    }
    return found;
  }

  private static void assertConsistent(Statement statement) throws SQLException {
    assertThat(texts(statement, "SELECT place || error_code FROM task_view_fault")).isEmpty();
    assertThat(texts(statement, TaskViewCheck.WRONG_KINDS)).isEmpty();
    assertThat(texts(statement, TaskViewCheck.WRONG_COUNTS)).isEmpty();
  }

  @Test
  void 기존_업무는_나눠_채우고_중간에_멈춘_사이_예전_서버가_쓴_업무도_맞는다() throws Exception {
    migrate("latest", "on");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      assertThat(number(statement, "SELECT count(*) FROM task WHERE view_kind IS NULL"))
          .isEqualTo(60);
      statement.execute("SELECT sairo_task_view_switch(true)");
      long last = number(statement, "SELECT sairo_task_view_backfill(NULL, 20)");
      assertThat(number(statement, "SELECT count(*) FROM task WHERE view_kind IS NULL"))
          .isEqualTo(40);
      assertThat(texts(statement, TaskViewCheck.WRONG_COUNTS)).isEmpty();

      statement.execute(TASK.formatted(office, owner, 5));
      statement.execute("UPDATE task SET assignee_membership_id = " + other + " WHERE id % 7 = 0");
      statement.execute(EVENT.formatted("HANDOVER", agent, owner, "t.id % 7 = 0"));
      statement.execute("UPDATE task SET status = 'CANCELLED' WHERE id % 11 = 0");
      statement.execute(SHARE.formatted(owner, agent, "t.id % 13 = 0"));
      statement.execute("DELETE FROM work_share WHERE target_id % 10 = 0");
      statement.execute("DELETE FROM task WHERE id % 17 = 0");
      assertThat(texts(statement, TaskViewCheck.WRONG_COUNTS)).isEmpty();
      assertThat(number(statement, "SELECT count(*) FROM task WHERE view_kind IS NULL"))
          .isPositive();

      int batches = 0;
      for (String next = String.valueOf(last); next != null; batches++) {
        next =
            texts(statement, "SELECT sairo_task_view_backfill(" + next + ", 7)::text").getFirst();
      }
      assertThat(batches).isGreaterThan(3);
      assertConsistent(statement);
      assertThat(texts(statement, "SELECT DISTINCT view_kind FROM task ORDER BY 1"))
          .containsExactly("ASSIGNED", "PERSONAL", "SHARED");

      statement.execute("SELECT sairo_task_view_compact(true)");
      assertThat(number(statement, "SELECT count(*) FROM task_view_delta")).isZero();
      assertConsistent(statement);
    }
  }

  private static String state(Statement statement) throws SQLException {
    return texts(statement, "SELECT state FROM task_view_control").getFirst();
  }

  private static String kind(Statement statement, long task) throws SQLException {
    return texts(statement, "SELECT view_kind FROM task WHERE id = " + task).getFirst();
  }

  @Test
  void 배포한_직후에는_꺼져_있어_업무와_공유와_배정을_바꿔도_아무것도_더_쓰지_않는다() throws Exception {
    migrate("latest", "off");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      assertThat(state(statement)).isEqualTo("EMPTY");
      assertThat(
              texts(
                  statement,
                  "SELECT tgenabled::text FROM pg_trigger WHERE tgname LIKE '%task\\_view\\_%'"))
          .hasSize(11)
          .containsOnly("D");
      statement.execute(TASK.formatted(office, owner, 5));
      statement.execute("UPDATE task SET assignee_membership_id = " + other + " WHERE id % 7 = 0");
      statement.execute(SHARE.formatted(owner, agent, "t.id % 13 = 0"));
      statement.execute(EVENT.formatted("HANDOVER", agent, owner, "t.id % 7 = 0"));
      statement.execute("DELETE FROM work_share WHERE target_id % 10 = 0");
      statement.execute("DELETE FROM task WHERE id % 17 = 0");
      assertThat(number(statement, "SELECT count(*) FROM task WHERE view_kind IS NOT NULL"))
          .isZero();
      assertThat(number(statement, "SELECT count(*) FROM task_view_count")).isZero();
      assertThat(number(statement, "SELECT count(*) FROM task_view_delta")).isZero();
      assertThatThrownBy(() -> statement.execute("SELECT sairo_task_view_backfill(NULL, 10)"))
          .hasMessageContaining("switched off");
      assertThatThrownBy(() -> statement.execute("SELECT sairo_task_view_finish()"))
          .hasMessageContaining("switched off");

      assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
      assertConsistent(statement);
    }
  }

  @Test
  void 켜기_전에_시작해_아직_끝나지_않은_공유를_기다린_뒤_켜서_빠뜨리지_않는다() throws Exception {
    migrate("latest", "off");
    try (Connection sharing = connect();
        Connection switching = connect();
        Statement share = sharing.createStatement();
        Statement change = switching.createStatement()) {
      for (String unfinished :
          List.of(
              SHARE.formatted(other, agent, "t.id = 1"),
              EVENT.formatted("ASSIGN", owner, owner, "t.id = 2"),
              TASK.formatted(office, agent, 1))) {
        sharing.setAutoCommit(false);
        share.execute(unfinished);
        var pool = Executors.newSingleThreadExecutor();
        try {
          Future<Boolean> switched =
              pool.submit(() -> change.execute("SELECT sairo_task_view_switch(true)"));
          Thread.sleep(2_500);
          assertThat(switched.isDone()).as(unfinished).isFalse();
          sharing.commit();
          assertThat(switched.get(20, TimeUnit.SECONDS)).isTrue();
        } finally {
          pool.shutdownNow();
        }
        assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
        assertConsistent(change);
        TaskViewCheck.run(postgres, "stop-task-view.sql");
        change.execute("SELECT sairo_task_view_clear(NULL, NULL)");
        change.execute("SELECT sairo_task_view_clear(NULL, NULL)");
        assertThat(state(change)).isEqualTo("EMPTY");
      }
    }
  }

  @Test
  void 켜기_전에_읽기를_시작한_트랜잭션이_켠_뒤에_더한_공유도_바로_반영한다() throws Exception {
    migrate("latest", "off");
    try (Connection earlier = connect();
        Connection conn = connect();
        Statement share = earlier.createStatement();
        Statement statement = conn.createStatement()) {
      int task = 1;
      for (int isolation :
          List.of(Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ)) {
        earlier.setTransactionIsolation(isolation);
        earlier.setAutoCommit(false);
        assertThat(state(share)).isEqualTo("EMPTY");
        assertThat(kind(share, task)).isNull();
        statement.execute("SELECT sairo_task_view_switch(true)");
        share.execute(SHARE.formatted(other, agent, "t.id = " + task));
        earlier.commit();
        earlier.setAutoCommit(true);
        assertThat(kind(statement, task)).isEqualTo("SHARED");
        statement.execute("SELECT sairo_task_view_backfill(NULL, NULL)");
        assertConsistent(statement);
        statement.execute("SELECT sairo_task_view_switch(false)");
        statement.execute("SELECT sairo_task_view_clear(NULL, NULL)");
        statement.execute("SELECT sairo_task_view_clear(NULL, NULL)");
        task++;
      }
    }
  }

  @Test
  void 쓰기가_이어지는_동안_켜고_끄고_다시_켜도_빠진_변경이_없다() throws Exception {
    migrate("latest", "off");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      statement.execute(TASK.formatted(office, agent, 4_000));
      AtomicBoolean writing = new AtomicBoolean(true);
      var pool = Executors.newFixedThreadPool(7);
      try {
        List<Future<Integer>> writers = new ArrayList<>();
        for (int writer = 0; writer < 6; writer++) {
          long seed = writer;
          writers.add(pool.submit(() -> write(seed, 4_060, written -> writing.get())));
        }
        writers.add(pool.submit(() -> addAndRemove(writing)));
        for (int round = 0; round < 3; round++) {
          Thread.sleep(300);
          assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast())
              .isEqualTo("READY");
          assertConsistent(statement);
          Thread.sleep(300);
          assertConsistent(statement);
          if (round < 2) {
            TaskViewCheck.run(postgres, "stop-task-view.sql");
            assertThat(state(statement)).isEqualTo("STALE");
          }
        }
        writing.set(false);
        for (Future<Integer> writer : writers) {
          assertThat(writer.get(60, TimeUnit.SECONDS)).isGreaterThan(50);
        }
      } finally {
        writing.set(false);
        pool.shutdownNow();
      }
      assertConsistent(statement);
      assertThat(texts(statement, "SELECT DISTINCT view_kind FROM task ORDER BY 1"))
          .containsExactly("ASSIGNED", "PERSONAL", "SHARED");
    }
  }

  private int addAndRemove(AtomicBoolean writing) throws SQLException {
    int written = 0;
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      for (; writing.get(); written++) {
        statement.execute(TASK.formatted(office, other, 3));
        statement.execute("DELETE FROM task WHERE id = (SELECT max(id) - 1 FROM task)");
      }
    }
    return written;
  }

  @Test
  void 끈_사이의_변경은_구분을_건드리지_않고_비우기_전에는_다시_켜지지_않는다() throws Exception {
    migrate("latest", "off");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      TaskViewCheck.run(postgres, "start-task-view.sql");
      assertThat(kind(statement, 1)).isEqualTo("PERSONAL");

      TaskViewCheck.run(postgres, "stop-task-view.sql");
      statement.execute(SHARE.formatted(other, agent, "t.id = 1"));
      statement.execute(TASK.formatted(office, agent, 3));
      assertThat(kind(statement, 1)).isEqualTo("PERSONAL");
      assertThat(number(statement, "SELECT count(*) FROM task WHERE view_kind IS NULL"))
          .isEqualTo(3);
      assertThatThrownBy(() -> statement.execute("SELECT sairo_task_view_switch(true)"))
          .hasMessageContaining("must be cleared");
      assertThatThrownBy(() -> statement.execute("SELECT sairo_task_view_backfill(NULL, 10)"))
          .hasMessageContaining("switched off");
      assertThat(state(statement)).isEqualTo("STALE");

      assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
      assertThat(kind(statement, 1)).isEqualTo("SHARED");
      assertConsistent(statement);
    }
  }

  @Test
  void 구분이나_건수가_하나라도_틀리면_조회를_열지_않는다() throws Exception {
    migrate("latest", "off");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      List<String> steps = TaskViewCheck.turnOnSteps();
      for (String step : steps.subList(0, steps.size() - 1)) {
        statement.execute(step);
      }
      conn.setAutoCommit(false);
      for (String wrong :
          List.of(
              "UPDATE task SET view_kind = 'SHARED' WHERE id = 1",
              "UPDATE task SET view_kind = NULL WHERE id = 1",
              "UPDATE task_view_delta SET task_delta = task_delta + 1",
              "DROP INDEX ix_task_view_pending")) {
        statement.execute(wrong);
        assertThatThrownBy(() -> statement.execute(steps.getLast())).as(wrong).isNotNull();
        conn.rollback();
        assertThat(state(statement)).isEqualTo("FILLING");
      }
      statement.execute(steps.getLast());
      conn.commit();
      assertThat(state(statement)).isEqualTo("READY");
    }
  }

  @Test
  void 보기_구분_저장이_어디서_실패해도_원래_쓰기는_남고_끄고_다시_켜야_조회가_열린다() throws Exception {
    migrate("latest", "off");
    String kindFails = "ALTER FUNCTION sairo_task_view_kind(%s) RENAME TO %s";
    String arguments = "bigint, bigint, bigint, text";
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      List<List<String>> cases =
          List.of(
              List.of(
                  "ASSIGN42883",
                  kindFails.formatted(arguments, "moved_kind"),
                  TASK.formatted(office, agent, 1),
                  "SELECT count(*) FROM task",
                  "ALTER FUNCTION moved_kind(" + arguments + ") RENAME TO sairo_task_view_kind"),
              List.of(
                  "SOURCE42883",
                  kindFails.formatted(arguments, "moved_kind"),
                  SHARE.formatted(other, agent, "t.id = 1"),
                  "SELECT count(*) FROM work_share",
                  "ALTER FUNCTION moved_kind(" + arguments + ") RENAME TO sairo_task_view_kind"),
              List.of(
                  "COUNT23514",
                  "ALTER TABLE task_view_delta ADD CONSTRAINT broken CHECK (false) NOT VALID",
                  "DELETE FROM task WHERE id = 60",
                  "SELECT 1000 - count(*) FROM task",
                  "ALTER TABLE task_view_delta DROP CONSTRAINT broken"));
      for (List<String> failing : cases) {
        assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
        assertConsistent(statement);
        long before = number(statement, failing.get(3));
        statement.execute(failing.get(1));
        statement.execute(failing.get(2));
        statement.execute(failing.get(4));
        assertThat(number(statement, failing.get(3))).isEqualTo(before + 1);
        assertThat(texts(statement, "SELECT place || error_code FROM task_view_fault"))
            .containsExactly(failing.getFirst());
        assertThatThrownBy(() -> statement.execute("SELECT sairo_task_view_finish()"))
            .hasMessageContaining("switched off and on again");
        TaskViewCheck.run(postgres, "stop-task-view.sql");
      }
      assertThat(TaskViewCheck.run(postgres, "start-task-view.sql").getLast()).isEqualTo("READY");
      assertConsistent(statement);
    }
  }

  @Test
  void 되돌린_쓰기의_실패는_남지_않고_여러_연결이_함께_실패해도_서로_기다리지_않는다() throws Exception {
    migrate("latest", "off");
    try (Connection first = connect();
        Connection second = connect();
        Statement one = first.createStatement();
        Statement two = second.createStatement()) {
      TaskViewCheck.run(postgres, "start-task-view.sql");
      one.execute("ALTER TABLE task_view_delta ADD CONSTRAINT broken CHECK (false) NOT VALID");
      two.execute("SET statement_timeout = '5s'");
      first.setAutoCommit(false);
      one.execute(TASK.formatted(office, agent, 1));
      two.execute(TASK.formatted(office, agent, 1));
      first.rollback();
      first.setAutoCommit(true);
      two.execute(TASK.formatted(office, agent, 1));
      assertThat(number(one, "SELECT count(*) FROM task_view_fault")).isOne();
      assertThat(number(one, "SELECT count(*) FROM task")).isEqualTo(62);
    }
  }

  @Test
  void 한_트랜잭션에서_예순네_줄을_훨씬_넘게_한_줄씩_써도_실패_없이_맞는다() throws Exception {
    migrate("latest", "off");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      TaskViewCheck.run(postgres, "start-task-view.sql");
      conn.setAutoCommit(false);
      for (int i = 0; i < 300; i++) {
        statement.execute(TASK.formatted(office, agent, 1));
        statement.execute(SHARE.formatted(other, agent, "t.id = (SELECT max(id) FROM task)"));
      }
      statement.execute("UPDATE task SET assignee_membership_id = " + other);
      statement.execute(EVENT.formatted("HANDOVER", agent, owner, "true"));
      conn.commit();
      assertConsistent(statement);
      assertThat(number(statement, "SELECT count(*) FROM task WHERE view_kind = 'SHARED'"))
          .isGreaterThanOrEqualTo(300);
    }
  }

  @Test
  void 변동분이_쌓이면_쓰기_끝에서_합치고_건수는_그대로다() throws Exception {
    migrate("latest", "on");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      statement.execute("SELECT sairo_task_view_switch(true)");
      for (int i = 0; i < 620; i++) {
        statement.execute(TASK.formatted(office, i % 2 == 0 ? agent : other, 1));
      }
      assertThat(number(statement, "SELECT count(*) FROM task_view_delta")).isLessThan(500);
      assertThat(texts(statement, TaskViewCheck.WRONG_COUNTS)).isEmpty();
      statement.execute("DELETE FROM task");
      statement.execute("SELECT sairo_task_view_compact(true)");
      assertThat(number(statement, "SELECT count(*) FROM task_view_count")).isZero();
    }
  }

  @Test
  void 공유와_배정과_담당_변경이_동시에_와도_구분과_건수가_어긋나지_않는다() throws Exception {
    migrate("latest", "on");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      statement.execute("SELECT sairo_task_view_switch(true)");
      statement.execute("SELECT sairo_task_view_backfill(NULL, NULL)");
      List<Callable<Integer>> writers = new ArrayList<>();
      for (int writer = 0; writer < 6; writer++) {
        long seed = writer;
        writers.add(() -> write(seed, 8, written -> written < 100));
      }
      var pool = Executors.newFixedThreadPool(writers.size());
      try {
        int written = 0;
        for (Future<Integer> future : pool.invokeAll(writers, 120, TimeUnit.SECONDS)) {
          written += future.get();
        }
        assertThat(written).isEqualTo(600);
      } finally {
        pool.shutdownNow();
      }
      assertConsistent(statement);
    }
  }

  private int write(long seed, int tasks, IntPredicate more) throws SQLException {
    Random random = new Random(seed);
    long[] members = {owner, agent, other};
    int written = 0;
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      conn.setAutoCommit(false);
      for (int i = 0; more.test(i); i++) {
        String target = "t.id = " + (1 + random.nextInt(tasks));
        long member = members[random.nextInt(3)];
        long actor = members[random.nextInt(3)];
        statement.execute("SELECT FROM task t WHERE " + target + " FOR NO KEY UPDATE");
        switch (random.nextInt(4)) {
          case 0 -> statement.execute(SHARE.formatted(member, actor, target));
          case 1 ->
              statement.execute(
                  "DELETE FROM work_share t WHERE "
                      + target.replace("t.id", "t.target_id")
                      + " AND t.membership_id = "
                      + member);
          case 2 -> {
            statement.execute(
                "UPDATE task t SET assignee_membership_id = " + member + " WHERE " + target);
            statement.execute(EVENT.formatted("ASSIGN", actor, actor, target));
          }
          default ->
              statement.execute(
                  "UPDATE task t SET status = CASE WHEN status = 'TODO' THEN 'CANCELLED' ELSE"
                      + " 'TODO' END WHERE "
                      + target);
        }
        conn.commit();
        written++;
      }
    }
    return written;
  }

  @Test
  void 다른_트랜잭션이_공유를_더하는_동안_담당을_바꾸면_기다린_뒤_공유로_남는다() throws Exception {
    migrate("latest", "on");
    try (Connection sharing = connect();
        Connection assigning = connect();
        Statement share = sharing.createStatement();
        Statement assign = assigning.createStatement()) {
      share.execute("SELECT sairo_task_view_switch(true)");
      share.execute("SELECT sairo_task_view_backfill(NULL, NULL)");
      sharing.setAutoCommit(false);
      share.execute(SHARE.formatted(other, agent, "t.id = 1"));
      var pool = Executors.newSingleThreadExecutor();
      try {
        Future<Integer> blocked =
            pool.submit(
                () ->
                    assign.executeUpdate(
                        "UPDATE task SET assignee_membership_id = " + owner + " WHERE id = 1"));
        Thread.sleep(500);
        assertThat(blocked.isDone()).isFalse();
        sharing.commit();
        assertThat(blocked.get(10, TimeUnit.SECONDS)).isOne();
      } finally {
        pool.shutdownNow();
      }
      assertThat(texts(assign, "SELECT view_kind FROM task WHERE id = 1"))
          .containsExactly("SHARED");
      assertConsistent(assign);
    }
  }
}
