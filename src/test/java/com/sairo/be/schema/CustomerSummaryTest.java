package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class CustomerSummaryTest extends AbstractPostgresSchemaTest {

  private static final String RECOUNT =
      """
      WITH actual AS (
        SELECT office_id,
               count(*) FILTER (WHERE deleted_at IS NULL) AS active,
               count(*) FILTER (WHERE deleted_at IS NULL AND NOT has_role_relation) AS none
        FROM customer WHERE office_id IN (%1$d, %2$d) GROUP BY office_id
      ), summary AS (
        SELECT office_id, sum(active) AS active, sum(none) AS none FROM (
          SELECT office_id, active_count AS active, no_relation_count AS none
          FROM customer_summary_count
          UNION ALL
          SELECT office_id, active_delta, no_relation_delta FROM customer_summary_delta
        ) merged WHERE office_id IN (%1$d, %2$d) GROUP BY office_id
      )
      SELECT count(*) FROM (
        SELECT o.id AS office_id FROM (VALUES (%1$d), (%2$d)) o(id)
      ) o
      LEFT JOIN actual a ON a.office_id = o.office_id
      LEFT JOIN summary s ON s.office_id = o.office_id
      WHERE coalesce(a.active, 0) <> coalesce(s.active, 0)
         OR coalesce(a.none, 0) <> coalesce(s.none, 0)
      """;

  private record Offices(long first, long second, long firstMember, long secondMember) {}

  private Offices createOffices(Connection conn) throws SQLException {
    long firstUser = insertUser(conn, "요약 사용자 1", uniqueKakaoKey("summary-a"));
    long secondUser = insertUser(conn, "요약 사용자 2", uniqueKakaoKey("summary-b"));
    long first = insertOffice(conn, "요약 사무소 1", uniqueBizNo());
    long second = insertOffice(conn, "요약 사무소 2", uniqueBizNo());
    return new Offices(
        first,
        second,
        insertApprovedOwner(conn, firstUser, first),
        insertApprovedOwner(conn, secondUser, second));
  }

  private static void insertCustomers(
      Statement statement, long office, long member, String prefix, int count) throws SQLException {
    statement.execute(
        "INSERT INTO customer (office_id, name, managing_membership_id, data_source, data_purpose,"
            + " retention_until) SELECT "
            + office
            + ", '"
            + prefix
            + " ' || g, "
            + member
            + ", 'test', 'test', current_date + 30 FROM generate_series(1, "
            + count
            + ") g");
  }

  private static long mismatches(Statement statement, Offices offices) throws SQLException {
    try (ResultSet rs = statement.executeQuery(RECOUNT.formatted(offices.first, offices.second))) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @Test
  void 무작위_변경을_거듭해도_요약은_재계산과_같다() throws Exception {
    withRollback(
        conn -> {
          Offices offices = createOffices(conn);
          Random random = new Random(20261219L);
          try (Statement statement = conn.createStatement()) {
            for (int step = 0; step < 120; step++) {
              boolean firstOffice = random.nextBoolean();
              long office = firstOffice ? offices.first : offices.second;
              long member = firstOffice ? offices.firstMember : offices.secondMember;
              long targetOffice = firstOffice ? offices.second : offices.first;
              long targetMember = firstOffice ? offices.secondMember : offices.firstMember;
              String scope =
                  "office_id = " + office + " AND id % " + (2 + random.nextInt(5)) + " = ";
              String hit = scope + random.nextInt(2);
              switch (random.nextInt(8)) {
                case 0 ->
                    insertCustomers(
                        statement, office, member, "무작위" + step, 1 + random.nextInt(40));
                case 1 -> insertCustomers(statement, office, member, "대량" + step, 2100);
                case 2 ->
                    statement.execute("UPDATE customer SET has_role_relation = true WHERE " + hit);
                case 3 ->
                    statement.execute("UPDATE customer SET has_role_relation = false WHERE " + hit);
                case 4 -> statement.execute("UPDATE customer SET deleted_at = now() WHERE " + hit);
                case 5 -> statement.execute("UPDATE customer SET deleted_at = NULL WHERE " + hit);
                case 6 ->
                    statement.execute(
                        "UPDATE customer SET office_id = "
                            + targetOffice
                            + ", managing_membership_id = "
                            + targetMember
                            + " WHERE "
                            + hit);
                default -> statement.execute("DELETE FROM customer WHERE " + hit);
              }
              assertThat(mismatches(statement, offices)).as("step %d", step).isZero();
            }
            statement.execute("SELECT sairo_customer_summary_compact(true)");
            assertThat(mismatches(statement, offices)).isZero();
            try (ResultSet rs =
                statement.executeQuery("SELECT count(*) FROM customer_summary_delta")) {
              rs.next();
              assertThat(rs.getLong(1)).isZero();
            }
          }
        });
  }

  @Test
  void 롤백된_쓰기는_요약과_변동분에_남지_않는다() throws Exception {
    Offices offices;
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      offices = createOffices(conn);
      insertCustomers(statement, offices.first, offices.firstMember, "기준", 5);
      statement.execute("SELECT sairo_customer_summary_compact(true)");
      assertThat(mismatches(statement, offices)).isZero();
    }
    withRollback(
        conn -> {
          try (Statement statement = conn.createStatement()) {
            insertCustomers(statement, offices.first, offices.firstMember, "취소", 3000);
          }
        });
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      assertThat(mismatches(statement, offices)).isZero();
      statement.execute("DELETE FROM customer WHERE office_id = " + offices.first);
    }
  }

  @Test
  void 여러_세션이_같은_사무소에_동시에_써도_요약은_재계산과_같다() throws Exception {
    Offices offices;
    try (Connection setup = connect()) {
      offices = createOffices(setup);
    }
    int sessions = 4;
    ExecutorService pool = Executors.newFixedThreadPool(sessions);
    List<Future<Boolean>> results = new ArrayList<>();
    for (int session = 0; session < sessions; session++) {
      int seed = session;
      Callable<Boolean> work =
          () -> {
            Random random = new Random(seed);
            try (Connection conn = connect();
                Statement statement = conn.createStatement()) {
              for (int round = 0; round < 40; round++) {
                insertCustomers(
                    statement,
                    offices.first,
                    offices.firstMember,
                    "동시" + seed + "-" + round,
                    20 + random.nextInt(60));
                statement.execute(
                    "UPDATE customer SET has_role_relation = true WHERE id = (SELECT id FROM"
                        + " customer WHERE office_id = "
                        + offices.first
                        + " AND NOT has_role_relation ORDER BY random() LIMIT 1)");
                statement.execute(
                    "UPDATE customer SET deleted_at = now() WHERE id = (SELECT id FROM customer"
                        + " WHERE office_id = "
                        + offices.first
                        + " AND deleted_at IS NULL ORDER BY random() LIMIT 1)");
              }
            }
            return true;
          };
      results.add(pool.submit(work));
    }
    for (Future<Boolean> result : results) {
      assertThat(result.get()).isTrue();
    }
    pool.shutdown();
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      assertThat(mismatches(statement, offices)).isZero();
      statement.execute("SELECT sairo_customer_summary_compact(true)");
      assertThat(mismatches(statement, offices)).isZero();
      statement.execute("DELETE FROM customer WHERE office_id = " + offices.first);
    }
  }

  private static final String DEMAND_INSERT =
      "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min, price_max)"
          + " SELECT id, 'SALE', 1, 2 FROM customer WHERE office_id = %d AND name LIKE '%s %%'";

  private static long deltaRows(Statement statement, Offices offices) throws SQLException {
    try (ResultSet rs =
        statement.executeQuery(
            "SELECT count(*) FROM customer_summary_delta WHERE office_id IN ("
                + offices.first
                + ", "
                + offices.second
                + ")")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @Test
  void 관계_행을_대량으로_쌓아_합산이_미뤄져도_요약은_재계산과_같다() throws Exception {
    withRollback(
        conn -> {
          Offices offices = createOffices(conn);
          try (Statement statement = conn.createStatement()) {
            insertCustomers(statement, offices.first, offices.firstMember, "관계", 2500);
            statement.execute("SELECT sairo_customer_summary_compact(true)");
            assertThat(deltaRows(statement, offices)).isZero();
            statement.execute(DEMAND_INSERT.formatted(offices.first, "관계"));
            assertThat(mismatches(statement, offices)).isZero();
            assertThat(deltaRows(statement, offices))
                .as("다른 표 행 트리거가 일으킨 내부 고객 갱신에서는 합산을 미룬다")
                .isEqualTo(2500);
            insertCustomers(statement, offices.second, offices.secondMember, "최상위", 1);
            assertThat(mismatches(statement, offices)).isZero();
            assertThat(deltaRows(statement, offices)).as("다음 최상위 고객 문장이 쌓인 변동분을 합산한다").isZero();
            statement.execute("DELETE FROM customer_demand_condition");
            assertThat(mismatches(statement, offices)).isZero();
            insertCustomers(statement, offices.second, offices.secondMember, "최상위", 1);
            assertThat(mismatches(statement, offices)).isZero();
          }
        });
  }

  @Test
  void 평상시_합산은_한_번에_만_행까지만_소비하고_다음_문장이_나머지를_소비한다() throws Exception {
    withRollback(
        conn -> {
          Offices offices = createOffices(conn);
          try (Statement statement = conn.createStatement()) {
            statement.execute("SELECT sairo_customer_summary_compact(true)");
            insertCustomers(statement, offices.first, offices.firstMember, "배치", 12000);
            assertThat(deltaRows(statement, offices)).isEqualTo(2000);
            assertThat(mismatches(statement, offices)).isZero();
            insertCustomers(statement, offices.second, offices.secondMember, "나머지", 1);
            assertThat(deltaRows(statement, offices)).isZero();
            assertThat(mismatches(statement, offices)).isZero();
          }
        });
  }

  @Test
  void 합산은_최상위_문장에서만_일어나고_트리거_중첩_깊이는_경로별로_1과_2이다() throws Exception {
    withRollback(
        conn -> {
          Offices offices = createOffices(conn);
          try (Statement statement = conn.createStatement()) {
            statement.execute(
                "CREATE TABLE public.summary_depth_log (op text NOT NULL, depth int NOT NULL)");
            statement.execute(
                "CREATE FUNCTION public.summary_depth_probe() RETURNS trigger LANGUAGE plpgsql AS"
                    + " $$ BEGIN INSERT INTO public.summary_depth_log VALUES (TG_OP,"
                    + " pg_trigger_depth()); RETURN NULL; END; $$");
            statement.execute(
                "CREATE TRIGGER summary_depth_probe AFTER INSERT OR UPDATE OR DELETE ON"
                    + " public.customer FOR EACH STATEMENT EXECUTE FUNCTION"
                    + " public.summary_depth_probe()");
            insertCustomers(statement, offices.first, offices.firstMember, "깊이", 3);
            statement.execute(DEMAND_INSERT.formatted(offices.first, "깊이"));
            statement.execute("DELETE FROM customer_demand_condition");
            statement.execute("DELETE FROM customer WHERE office_id = " + offices.first);
            try (ResultSet rs =
                statement.executeQuery(
                    "SELECT DISTINCT op, depth FROM public.summary_depth_log ORDER BY op, depth")) {
              List<String> seen = new ArrayList<>();
              while (rs.next()) {
                seen.add(rs.getString(1) + ":" + rs.getInt(2));
              }
              assertThat(seen).containsExactly("DELETE:1", "INSERT:1", "UPDATE:2");
            }
            assertThat(mismatches(statement, offices)).isZero();
          }
        });
  }

  @Test
  void 관계_행_쓰기와_고객_쓰기를_섞어도_요약은_재계산과_같다() throws Exception {
    withRollback(
        conn -> {
          Offices offices = createOffices(conn);
          Random random = new Random(20261220L);
          try (Statement statement = conn.createStatement()) {
            for (int step = 0; step < 100; step++) {
              boolean firstOffice = random.nextBoolean();
              long office = firstOffice ? offices.first : offices.second;
              long member = firstOffice ? offices.firstMember : offices.secondMember;
              String prefix = "섞기" + step;
              switch (random.nextInt(6)) {
                case 0 ->
                    insertCustomers(statement, office, member, prefix, 1 + random.nextInt(30));
                case 1 -> insertCustomers(statement, office, member, prefix, 2100);
                case 2 ->
                    statement.execute(
                        "INSERT INTO customer_demand_condition (customer_id, deal_type, price_min,"
                            + " price_max) SELECT id, 'SALE', 1, 2 FROM customer WHERE office_id = "
                            + office
                            + " AND id % "
                            + (2 + random.nextInt(4))
                            + " = "
                            + random.nextInt(2));
                case 3 ->
                    statement.execute(
                        "DELETE FROM customer_demand_condition WHERE customer_id % "
                            + (2 + random.nextInt(4))
                            + " = "
                            + random.nextInt(2));
                case 4 ->
                    statement.execute(
                        "UPDATE customer SET deleted_at = CASE WHEN deleted_at IS NULL THEN now()"
                            + " END WHERE office_id = "
                            + office
                            + " AND id % "
                            + (2 + random.nextInt(5))
                            + " = "
                            + random.nextInt(2));
                default ->
                    statement.execute(
                        "DELETE FROM customer WHERE office_id = "
                            + office
                            + " AND id % "
                            + (3 + random.nextInt(4))
                            + " = "
                            + random.nextInt(3)
                            + " AND NOT EXISTS (SELECT FROM customer_demand_condition d WHERE"
                            + " d.customer_id = customer.id)");
              }
              assertThat(mismatches(statement, offices)).as("step %d", step).isZero();
            }
            statement.execute("SELECT sairo_customer_summary_compact(true)");
            assertThat(mismatches(statement, offices)).isZero();
            assertThat(deltaRows(statement, offices)).isZero();
          }
        });
  }

  @Test
  void 여러_세션이_관계_행을_쓰고_일부를_롤백해도_요약은_재계산과_같다() throws Exception {
    Offices offices;
    try (Connection setup = connect()) {
      offices = createOffices(setup);
    }
    int sessions = 4;
    ExecutorService pool = Executors.newFixedThreadPool(sessions);
    List<Future<Boolean>> results = new ArrayList<>();
    for (int session = 0; session < sessions; session++) {
      int seed = session;
      Callable<Boolean> work =
          () -> {
            Random random = new Random(100 + seed);
            try (Connection conn = connect();
                Statement statement = conn.createStatement()) {
              conn.setAutoCommit(false);
              for (int round = 0; round < 25; round++) {
                String prefix = "관계동시" + seed + "-" + round;
                insertCustomers(
                    statement, offices.first, offices.firstMember, prefix, 40 + random.nextInt(80));
                statement.execute(DEMAND_INSERT.formatted(offices.first, prefix));
                if (random.nextInt(3) == 0) {
                  conn.rollback();
                } else {
                  conn.commit();
                }
              }
            }
            return true;
          };
      results.add(pool.submit(work));
    }
    for (Future<Boolean> result : results) {
      assertThat(result.get()).isTrue();
    }
    pool.shutdown();
    try (Connection conn = connect();
        Statement statement = conn.createStatement()) {
      assertThat(mismatches(statement, offices)).isZero();
      statement.execute("SELECT sairo_customer_summary_compact(true)");
      assertThat(mismatches(statement, offices)).isZero();
      statement.execute(
          "DELETE FROM customer_demand_condition WHERE customer_id IN (SELECT id FROM customer"
              + " WHERE office_id = "
              + offices.first
              + ")");
      statement.execute("DELETE FROM customer WHERE office_id = " + offices.first);
    }
  }
}
