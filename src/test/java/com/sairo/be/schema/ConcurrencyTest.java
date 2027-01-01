package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ConcurrencyTest extends AbstractPostgresSchemaTest {

  private final ExecutorService executor = Executors.newSingleThreadExecutor();
  private Long createdUserId;
  private Long createdOfficeId;

  @AfterEach
  void cleanup() throws Exception {
    try (Connection conn = connect()) {
      if (createdOfficeId != null) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM office WHERE id = ?")) {
          ps.setLong(1, createdOfficeId);
          ps.executeUpdate();
        }
      }
      if (createdUserId != null) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM app_user WHERE id = ?")) {
          ps.setLong(1, createdUserId);
          ps.executeUpdate();
        }
      }
    }
    executor.shutdownNow();
  }

  @Test
  void 사용자_행을_두_트랜잭션이_동시에_FOR_UPDATE로_잡으면_직렬화된다() throws Exception {
    try (Connection setup = connect()) {
      createdUserId = insertUser(setup, "사용자", uniqueKakaoKey("concurrency"));
    }

    assertSecondBlocksUntilFirstCommits(
        "SELECT id FROM app_user WHERE id = ? FOR UPDATE", createdUserId);
  }

  @Test
  void 사무소_행을_두_트랜잭션이_동시에_FOR_UPDATE로_잡으면_직렬화된다() throws Exception {
    try (Connection setup = connect()) {
      createdOfficeId = insertOffice(setup, "동시성테스트사무소", uniqueBizNo());
    }

    assertSecondBlocksUntilFirstCommits(
        "SELECT id FROM office WHERE id = ? FOR UPDATE", createdOfficeId);
  }

  @ParameterizedTest
  @CsvSource({
    "contract_status_history,task",
    "task,contract_status_history",
    "office_membership,task",
    "task,office"
  })
  void V150은_이전_서버가_두_표를_어느_순서로_써도_교착하지_않고_기다렸다가_잠근다(String first, String second) throws Exception {
    String migration =
        Files.readString(
            Path.of(
                "src/main/resources/db/migration",
                "V150__add_contract_schedule_work_and_notice_timing.sql"));
    String locks = migration.substring(0, migration.indexOf("ALTER TABLE"));
    assertThat(locks).contains("LOCK TABLE").doesNotContain("CREATE");

    try (Connection previous = connect();
        Connection next = connect()) {
      previous.setAutoCommit(false);
      next.setAutoCommit(false);
      try (var statement = previous.createStatement()) {
        statement.execute("SET LOCAL statement_timeout = '2s'");
        statement.execute("LOCK TABLE " + first + " IN ROW EXCLUSIVE MODE");
        Future<Boolean> locked =
            executor.submit(
                () -> {
                  try (var migrating = next.createStatement()) {
                    migrating.execute(locks);
                    return true;
                  }
                });
        awaitWaiting(first);
        statement.execute("LOCK TABLE " + second + " IN ROW EXCLUSIVE MODE");
        previous.commit();
        assertThat(locked.get(20, TimeUnit.SECONDS)).isTrue();
      }
      try (var held = next.createStatement();
          ResultSet rows =
              held.executeQuery(
                  "SELECT count(DISTINCT relation) FROM pg_locks WHERE pid = pg_backend_pid() AND"
                      + " granted AND (mode = 'AccessExclusiveLock' AND relation IN"
                      + " ('task'::regclass, 'contract_status_history'::regclass) OR mode ="
                      + " 'ShareRowExclusiveLock' AND relation IN ('office'::regclass,"
                      + " 'office_membership'::regclass))")) {
        rows.next();
        assertThat(rows.getInt(1)).isEqualTo(4);
      }
      next.rollback();
    }
  }

  private void awaitWaiting(String table) throws Exception {
    try (Connection observer = connect();
        PreparedStatement waiting =
            observer.prepareStatement(
                "SELECT count(*) FROM pg_locks WHERE NOT granted AND relation = ?::regclass")) {
      waiting.setString(1, table);
      for (int i = 0; i < 200; i++) {
        try (ResultSet rows = waiting.executeQuery()) {
          rows.next();
          if (rows.getInt(1) > 0) {
            return;
          }
        }
        Thread.sleep(20);
      }
    }
    throw new AssertionError("마이그레이션이 " + table + " 잠금을 기다리지 않는다");
  }

  private void assertSecondBlocksUntilFirstCommits(String forUpdateSql, long id) throws Exception {
    Connection first = connect();
    first.setAutoCommit(false);
    try (PreparedStatement ps = first.prepareStatement(forUpdateSql)) {
      ps.setLong(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        assertThat(rs.next()).isTrue();
      }
    }

    Callable<Boolean> secondAttempt =
        () -> {
          try (Connection second = connect()) {
            second.setAutoCommit(false);
            try (PreparedStatement ps = second.prepareStatement(forUpdateSql)) {
              ps.setLong(1, id);
              try (ResultSet rs = ps.executeQuery()) {
                rs.next();
              }
            }
            second.commit();
            return true;
          }
        };
    Future<Boolean> future = executor.submit(secondAttempt);

    assertThat(isDoneWithin(future, 400)).isFalse();

    first.commit();
    first.close();

    assertThat(future.get(5, TimeUnit.SECONDS)).isTrue();
  }

  private boolean isDoneWithin(Future<?> future, long millis) throws Exception {
    try {
      future.get(millis, TimeUnit.MILLISECONDS);
      return true;
    } catch (java.util.concurrent.TimeoutException e) {
      return false;
    }
  }
}
