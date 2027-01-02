package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PropertyMigrationLockTest extends AbstractPostgresSchemaTest {

  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  @AfterEach
  void shutdown() {
    executor.shutdownNow();
  }

  @ParameterizedTest
  @CsvSource({
    "import_upload,deletion_pending_object,ACCESS SHARE",
    "deletion_pending_object,import_upload,ACCESS SHARE",
    "import_upload,deletion_pending_object,ROW EXCLUSIVE",
    "deletion_pending_object,import_upload,ROW EXCLUSIVE"
  })
  void V166은_다른_서버가_두_표를_어느_순서로_써도_교착하지_않고_기다렸다가_잠근다(String first, String second, String mode)
      throws Exception {
    assertWaitsWithoutDeadlock(
        "V166__allow_property_photo_part_upload.sql",
        "ALTER TABLE",
        first,
        second,
        mode,
        "AccessExclusiveLock",
        "import_upload",
        "deletion_pending_object");
  }

  @ParameterizedTest
  @CsvSource({
    "customer_demand_condition,property",
    "customer_demand_condition,office_membership",
    "property,customer_demand_condition",
    "property,office_membership",
    "office_membership,customer_demand_condition",
    "office_membership,property"
  })
  void V167은_다른_서버가_두_표를_어느_순서로_써도_교착하지_않고_기다렸다가_잠근다(String first, String second) throws Exception {
    assertWaitsWithoutDeadlock(
        "V167__add_demand_match_exclusion.sql",
        "CREATE TABLE",
        first,
        second,
        "ROW EXCLUSIVE",
        "ShareRowExclusiveLock",
        "customer_demand_condition",
        "property",
        "office_membership");
  }

  @ParameterizedTest
  @CsvSource({
    "visit_coordination,visit_candidate_property",
    "visit_candidate_property,visit_coordination",
    "visit_contact_record,visit_customer_link",
    "visit_customer_link,visit_coordination",
    "customer,visit_coordination",
    "office_membership,visit_contact_record",
    "visit_request,visit_coordination"
  })
  void V187은_다른_서버가_방문_표를_어느_순서로_써도_교착하지_않고_기다렸다가_잠근다(String first, String second)
      throws Exception {
    assertWaitsWithoutDeadlock(
        "V187__add_staff_visit_coordination_and_direct_record.sql",
        "ALTER TABLE",
        first,
        second,
        "ROW EXCLUSIVE",
        "AccessExclusiveLock",
        "visit_coordination",
        "visit_candidate_property",
        "visit_contact_record",
        "visit_customer_link");
  }

  private void assertWaitsWithoutDeadlock(
      String file,
      String firstChange,
      String first,
      String second,
      String mode,
      String lockMode,
      String... tables)
      throws Exception {
    String migration = Files.readString(Path.of("src/main/resources/db/migration", file));
    String locks = migration.substring(0, migration.indexOf(firstChange));
    assertThat(locks).contains("LOCK TABLE").doesNotContain("CREATE", "ALTER");

    try (Connection previous = connect();
        Connection next = connect()) {
      previous.setAutoCommit(false);
      next.setAutoCommit(false);
      try (var statement = previous.createStatement()) {
        statement.execute("SET LOCAL statement_timeout = '2s'");
        statement.execute("LOCK TABLE " + first + " IN " + mode + " MODE");
        Future<Boolean> locked =
            executor.submit(
                () -> {
                  try (var migrating = next.createStatement()) {
                    migrating.execute(locks);
                    return true;
                  }
                });
        awaitWaiting(first);
        statement.execute("LOCK TABLE " + second + " IN " + mode + " MODE");
        previous.commit();
        assertThat(locked.get(20, TimeUnit.SECONDS)).isTrue();
      }
      try (PreparedStatement held =
          next.prepareStatement(
              "SELECT relation::regclass::text FROM pg_locks WHERE pid = pg_backend_pid() AND"
                  + " granted AND mode = ? AND relation = ANY (?::regclass[])")) {
        held.setString(1, lockMode);
        held.setArray(2, next.createArrayOf("text", tables));
        try (ResultSet rows = held.executeQuery()) {
          var names = new ArrayList<String>();
          while (rows.next()) {
            names.add(rows.getString(1));
          }
          assertThat(names).containsExactlyInAnyOrder(tables);
        }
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
}
