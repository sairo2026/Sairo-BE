package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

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

  @Test
  void 변동분이_쌓이면_쓰기_끝에서_합치고_건수는_그대로다() throws Exception {
    migrate("latest", "on");
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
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
      statement.execute("SELECT sairo_task_view_backfill(NULL, NULL)");
      List<Callable<Integer>> writers = new ArrayList<>();
      for (int writer = 0; writer < 6; writer++) {
        long seed = writer;
        writers.add(() -> write(seed));
      }
      var pool = Executors.newFixedThreadPool(writers.size());
      try {
        int written = 0;
        for (Future<Integer> future : pool.invokeAll(writers, 120, TimeUnit.SECONDS)) {
          written += future.get();
        }
        assertThat(written).isGreaterThan(400);
      } finally {
        pool.shutdownNow();
      }
      assertConsistent(statement);
    }
  }

  private int write(long seed) throws SQLException {
    Random random = new Random(seed);
    long[] members = {owner, agent, other};
    int written = 0;
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      conn.setAutoCommit(false);
      for (int i = 0; i < 100; i++) {
        String target = "t.id = " + (1 + random.nextInt(8));
        long member = members[random.nextInt(3)];
        long actor = members[random.nextInt(3)];
        try {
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
        } catch (SQLException e) {
          conn.rollback();
          if (!"40P01".equals(e.getSQLState())) {
            throw e;
          }
        }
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
