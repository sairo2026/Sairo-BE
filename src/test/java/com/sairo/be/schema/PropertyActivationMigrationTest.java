package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.support.DeployedRoles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

class PropertyActivationMigrationTest {

  private static final String SCRIPT = "add_property_activation";
  private static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))
          .withDatabaseName("boundary_test");

  private static DeployedRoles roles;
  private static int version;
  private static String migration;

  private static Flyway flyway() {
    return Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("filesystem:src/main/resources/db/migration")
        .load();
  }

  private static String deployed(String step) throws Exception {
    return Files.readString(Path.of("deploy/db-runtime", step + "-v" + version + ".sql"));
  }

  private static String value(String sql) throws SQLException {
    try (var connection =
            DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        var statement = connection.createStatement();
        var rows = statement.executeQuery(sql)) {
      rows.next();
      return rows.getString(1);
    }
  }

  private static List<String> broken() throws Exception {
    String sql = deployed("verify");
    String checks = sql.substring(sql.indexOf("SELECT EXISTS") + "SELECT ".length());
    List<String> failed = new ArrayList<>();
    for (String check : checks.replaceAll(";\\s*$", "").split("\nAND ")) {
      if (!"t".equals(value("SELECT (" + check + ")"))) {
        failed.add(check);
      }
    }
    return failed;
  }

  private static void migrateAgain() throws Exception {
    roles.admin("BEGIN; " + migration + " COMMIT;");
  }

  @BeforeAll
  static void start() throws Exception {
    try (Stream<Path> files = Files.list(Path.of("src/main/resources/db/migration"))) {
      Path file =
          files.filter(path -> path.toString().endsWith("__" + SCRIPT + ".sql")).findFirst().get();
      String name = file.getFileName().toString();
      version = Integer.parseInt(name.substring(1, name.indexOf("__")));
      migration = Files.readString(file);
    }
    POSTGRES.start();
    roles = new DeployedRoles(POSTGRES);
    assertThat(flyway().migrate().migrationsExecuted).isPositive();
    roles.apply();
  }

  @AfterAll
  static void stop() {
    POSTGRES.stop();
  }

  @Test
  void 두_번_적용해도_같고_되돌린_뒤_다시_적용해도_원래_일괄_작업을_지킨다() throws Exception {
    assertThat(flyway().migrate().migrationsExecuted).isZero();
    assertThat(broken()).isEmpty();
    roles.admin(deployed("apply"));
    assertThat(roles.verified(version)).isTrue();
    assertThatThrownBy(PropertyActivationMigrationTest::migrateAgain)
        .isInstanceOf(SQLException.class)
        .extracting(e -> ((SQLException) e).getSQLState())
        .isEqualTo("42P07");
    assertThat(roles.verified(version)).isTrue();

    roles.admin(
        "SET session_replication_role = replica;"
            + " INSERT INTO bulk_job (office_id, kind, status, created_by_membership_id,"
            + " run_by_membership_id, run_by_role, total_count, succeeded_count, created_at,"
            + " finished_at, updated_at) VALUES (1, 'PROPERTY_ACTIVATE', 'COMPLETED', 1, 1,"
            + " 'OWNER', 1, 1, now(), now(), now());"
            + " INSERT INTO bulk_job_item (job_id, item_no, target_id, target_version, result)"
            + " SELECT id, 1, 1, 0, 'SUCCEEDED' FROM bulk_job;"
            + " INSERT INTO property_activation (office_id, kind, status, scope,"
            + " created_by_membership_id, created_at, updated_at)"
            + " VALUES (1, 'ACTIVATE', 'RUNNING', 'FILTER', 1, now(), now());");
    String jobs =
        "SELECT string_agg(concat_ws(' ', j.id, j.kind, j.status, i.target_id, i.result), ',')"
            + " FROM bulk_job j JOIN bulk_job_item i ON i.job_id = j.id";
    String before = value(jobs);
    assertThatThrownBy(() -> roles.admin(deployed("rollback")))
        .hasMessageContaining("preserve the schema");
    assertThat(roles.verified(version)).isTrue();

    roles.admin("DELETE FROM property_activation");
    roles.admin(deployed("rollback"));
    assertThat(value("SELECT to_regclass('public.property_activation')")).isNull();
    assertThat(
            value(
                "SELECT count(*) FROM information_schema.columns WHERE table_name IN ('bulk_job',"
                    + " 'bulk_job_item') AND column_name IN ('activation_id', 'reason_counts',"
                    + " 'address', 'duplicate_override_reason', 'import_link_id', 'undo_result',"
                    + " 'undo_reason')"))
        .isEqualTo("0");
    assertThat(value(jobs)).isEqualTo(before);
    assertThat(roles.verified(version)).isFalse();

    migrateAgain();
    assertThat(roles.verified(version)).isFalse();
    roles.admin(deployed("apply"));
    assertThat(roles.verified(version)).isTrue();
    assertThat(value(jobs)).isEqualTo(before);
  }

  @Test
  void 확인_SQL은_권한이나_구조가_조금이라도_다르면_거부한다() throws Exception {
    String run = "ALTER TABLE property_activation ";
    String part = "ALTER TABLE property_activation_file ";
    String job = "ALTER TABLE bulk_job ";
    roles.assertVerifyRejects(
        version,
        List.of(
            "REVOKE UPDATE ON property_activation FROM sairo_member_runtime",
            "GRANT DELETE ON property_activation TO sairo_member_runtime",
            "GRANT MAINTAIN ON property_activation_file TO sairo_member_runtime",
            "GRANT UPDATE ON property_activation TO sairo_operator_runtime",
            "GRANT UPDATE (status) ON property_activation TO sairo_operator_runtime",
            "GRANT SELECT ON property_activation_file TO sairo_operator_runtime",
            "GRANT SELECT ON property_activation TO sairo_member_runtime WITH GRANT OPTION",
            "GRANT SELECT ON property_activation TO PUBLIC",
            "GRANT SELECT (filter) ON property_activation TO PUBLIC",
            "REVOKE DELETE ON property_activation FROM sairo_operator_runtime",
            "GRANT SELECT ON SEQUENCE property_activation_id_seq TO sairo_member_runtime",
            "REVOKE USAGE ON SEQUENCE property_activation_id_seq FROM sairo_member_runtime",
            run + "ALTER COLUMN files_listed SET DEFAULT true",
            run + "ALTER COLUMN after_import SET DEFAULT true",
            run + "ALTER COLUMN after_target_id SET DEFAULT 1",
            run + "ALTER COLUMN succeeded_count SET DEFAULT 1",
            run + "ALTER COLUMN unchanged_count SET DEFAULT 1",
            run + "ALTER COLUMN failed_count SET DEFAULT 1",
            run + "ALTER COLUMN reason_counts SET DEFAULT '[]'",
            part + "ALTER COLUMN total_count SET DEFAULT 1",
            part + "ALTER COLUMN after_target_id SET DEFAULT 1",
            part + "ALTER COLUMN succeeded_count SET DEFAULT 1",
            part + "ALTER COLUMN unchanged_count SET DEFAULT 1",
            part + "ALTER COLUMN failed_count SET DEFAULT 1",
            part + "ALTER COLUMN reason_counts SET DEFAULT '[]'",
            run + "ALTER COLUMN files_listed DROP DEFAULT",
            run + "ALTER COLUMN updated_at SET DEFAULT now()",
            run + "ALTER COLUMN stop_reason TYPE varchar(60)",
            run + "ALTER COLUMN created_at DROP NOT NULL",
            run + "ALTER COLUMN id SET GENERATED BY DEFAULT",
            run + "ADD COLUMN extra text",
            run + "DROP CONSTRAINT property_activation_kind_check",
            run + "ADD CHECK (total_count < 10) NOT VALID",
            run + "DROP CONSTRAINT property_activation_session_id_fkey",
            "ALTER TABLE property_activation_file DROP CONSTRAINT"
                + " property_activation_file_batch_id_fkey",
            "ALTER TABLE property_activation_file DROP CONSTRAINT property_activation_file_pkey",
            "DROP INDEX uq_property_activation_session",
            "DROP INDEX ix_property_activation_active",
            "DROP INDEX ix_bulk_job_activation",
            "CREATE INDEX extra_activation ON property_activation (kind)",
            job + "DROP CONSTRAINT bulk_job_activation_id_fkey",
            job + "ALTER COLUMN reason_counts SET DEFAULT '{}'",
            "ALTER TABLE bulk_job_item ALTER COLUMN import_link_id TYPE integer",
            "ALTER TABLE bulk_job_item DROP COLUMN undo_reason"));
  }
}
