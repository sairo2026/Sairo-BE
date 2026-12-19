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
}
