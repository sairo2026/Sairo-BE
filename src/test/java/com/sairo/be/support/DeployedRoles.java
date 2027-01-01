package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.support.IndependentTransactions;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.postgresql.PostgreSQLContainer;

public final class DeployedRoles {

  public static final String MEMBER = "sairo_member_runtime";
  public static final String OPERATOR = "sairo_operator_runtime";

  private static final List<String> TABLE_PRIVILEGES =
      List.of(
          "SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE", "REFERENCES", "TRIGGER", "MAINTAIN");
  private static final Path DEPLOYED = Path.of("deploy/db-runtime");
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");

  @FunctionalInterface
  public interface Work {
    void run() throws Exception;
  }

  private final PostgreSQLContainer postgres;
  private final DataSource dataSource;
  private final HikariDataSource independent;

  public DeployedRoles(
      PostgreSQLContainer postgres, DataSource dataSource, IndependentTransactions independent) {
    this.postgres = postgres;
    this.dataSource = dataSource;
    this.independent = (HikariDataSource) ReflectionTestUtils.getField(independent, "dataSource");
  }

  public void apply() throws Exception {
    for (String role : List.of(MEMBER, OPERATOR)) {
      admin(
          "DO $$ BEGIN IF to_regrole('"
              + role
              + "') IS NULL THEN CREATE ROLE "
              + role
              + " LOGIN NOINHERIT; END IF; END $$");
    }
    admin("REVOKE CREATE, TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " FROM PUBLIC");
    for (Path script : scripts()) {
      admin(Files.readString(script));
    }
  }

  public void remove() throws SQLException {
    admin("DROP OWNED BY " + MEMBER + ", " + OPERATOR);
    admin("DROP ROLE " + MEMBER + ", " + OPERATOR);
    admin("GRANT TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " TO PUBLIC");
  }

  public void admin(String sql) throws SQLException {
    try (Connection connection = connect();
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  public boolean verified(int version) throws Exception {
    return verifiedAfter(version, "SELECT 1");
  }

  public boolean verifiedAfter(int version, String change) throws Exception {
    String[] steps =
        Files.readString(DEPLOYED.resolve("verify-v" + version + ".sql")).split(";\\s*\\n", 2);
    try (Connection connection = connect();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute(change);
        statement.execute(steps[0]);
        try (var result = statement.executeQuery(steps[1])) {
          return result.next() && result.getBoolean(1);
        }
      } finally {
        connection.rollback();
      }
    }
  }

  public void assertVerifyRejects(int version, List<String> changes) throws Exception {
    assertThat(verified(version)).as("V%d", version).isTrue();
    for (String change : changes) {
      assertThat(verifiedAfter(version, change)).as(change).isFalse();
    }
  }

  public static List<String> privilegeDrift(
      String table, List<String> member, List<String> operator) {
    List<String> changes = new ArrayList<>();
    Map<String, List<String>> allowed = Map.of(MEMBER, member, OPERATOR, operator);
    allowed.forEach(
        (role, privileges) -> {
          for (String privilege : TABLE_PRIVILEGES) {
            changes.add(
                privileges.contains(privilege)
                    ? "REVOKE " + privilege + " ON " + table + " FROM " + role
                    : "GRANT " + privilege + " ON " + table + " TO " + role);
          }
          changes.add("GRANT SELECT ON " + table + " TO " + role + " WITH GRANT OPTION");
          changes.add("GRANT UPDATE (id) ON " + table + " TO " + role);
        });
    changes.add("GRANT SELECT ON " + table + " TO PUBLIC");
    return changes;
  }

  public static List<String> sequenceDrift(String sequence) {
    return List.of(
        "REVOKE USAGE ON SEQUENCE " + sequence + " FROM " + MEMBER,
        "GRANT USAGE ON SEQUENCE " + sequence + " TO " + MEMBER + " WITH GRANT OPTION",
        "GRANT SELECT ON SEQUENCE " + sequence + " TO " + MEMBER,
        "GRANT UPDATE ON SEQUENCE " + sequence + " TO " + MEMBER,
        "GRANT USAGE ON SEQUENCE " + sequence + " TO " + OPERATOR,
        "GRANT SELECT ON SEQUENCE " + sequence + " TO " + OPERATOR,
        "GRANT USAGE ON SEQUENCE " + sequence + " TO PUBLIC");
  }

  public void rehearseRollback(int version) throws Exception {
    admin(
        Files.readString(DEPLOYED.resolve("rollback-v" + version + ".sql"))
            .replace("'boundary_test'", "'" + postgres.getDatabaseName() + "'")
            .replace("COMMIT;", "ROLLBACK;"));
  }

  public void as(String role, Work work) throws Exception {
    admin("ALTER ROLE " + postgres.getUsername() + " SET role = '" + role + "'");
    reconnect();
    try {
      assertThat(new JdbcTemplate(dataSource).queryForObject("SELECT current_user", String.class))
          .isEqualTo(role);
      work.run();
    } finally {
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
      reconnect();
    }
  }

  private void reconnect() throws SQLException {
    dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
    if (independent.getHikariPoolMXBean() != null) {
      independent.getHikariPoolMXBean().softEvictConnections();
    }
  }

  private Connection connect() throws SQLException {
    Connection connection =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    try (var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
    }
    return connection;
  }

  private static List<Path> scripts() throws IOException {
    try (var deployed = Files.list(DEPLOYED)) {
      return deployed
          .filter(path -> version(path) > 0)
          .sorted(Comparator.comparingInt(DeployedRoles::version))
          .toList();
    }
  }

  private static int version(Path path) {
    String name = path.getFileName().toString();
    if ("apply-trusted-devices.sql".equals(name)) {
      return 53;
    }
    Matcher matcher = VERSION.matcher(name);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }
}
