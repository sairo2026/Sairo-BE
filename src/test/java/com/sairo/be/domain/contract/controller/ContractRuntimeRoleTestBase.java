package com.sairo.be.domain.contract.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.testcontainers.postgresql.PostgreSQLContainer;

abstract class ContractRuntimeRoleTestBase extends ContractIntegrationTestBase {

  protected static final String MEMBER = "sairo_member_runtime";
  protected static final String OPERATOR = "sairo_operator_runtime";
  protected static final Path DEPLOYED = Path.of("deploy/db-runtime");
  private static final Pattern VERSION = Pattern.compile("^apply-v(\\d+)");
  private static final Pattern TEXT_LIST =
      Pattern.compile("\\((\\w+)\\)::text = ANY \\(\\(ARRAY\\[([^\\]]*)\\]\\)::text\\[\\]\\)");

  @FunctionalInterface
  protected interface Work {
    void run() throws Exception;
  }

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  protected void admin(String sql) throws SQLException {
    try (Connection connection = connect();
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      statement.execute(sql);
    }
  }

  @BeforeEach
  void applyRuntimeRoles() throws Exception {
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

  @AfterEach
  void removeRuntimeRoles() throws SQLException {
    admin("DROP OWNED BY " + MEMBER + ", " + OPERATOR);
    admin("DROP ROLE " + MEMBER + ", " + OPERATOR);
    admin("GRANT TEMPORARY ON DATABASE " + postgres.getDatabaseName() + " TO PUBLIC");
  }

  private static List<Path> scripts() throws IOException {
    try (var deployed = Files.list(DEPLOYED)) {
      return deployed
          .filter(path -> version(path) > 0)
          .sorted(Comparator.comparingInt(ContractRuntimeRoleTestBase::version))
          .toList();
    }
  }

  private static int version(Path path) {
    Matcher matcher = VERSION.matcher(path.getFileName().toString());
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : 0;
  }

  protected boolean verified(Path verify, String... changes) throws Exception {
    try (Connection connection = connect();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      statement.execute("SET ROLE NONE");
      for (String change : changes) {
        statement.execute(change);
      }
      String[] steps = Files.readString(verify).split(";\\s*\\n", 2);
      statement.execute(steps[0]);
      try (var result = statement.executeQuery(steps[1])) {
        return result.next() && result.getBoolean(1);
      } finally {
        connection.rollback();
      }
    }
  }

  protected void as(String role, Work work) throws Exception {
    admin("ALTER ROLE " + postgres.getUsername() + " SET role = '" + role + "'");
    reconnect();
    try {
      assertThat(jdbcTemplate.queryForObject("SELECT current_user", String.class)).isEqualTo(role);
      work.run();
    } finally {
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
      reconnect();
    }
  }

  private void reconnect() throws SQLException {
    dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
  }

  private record Constraint(String name, String definition) {}

  private List<Constraint> constraints(String table) {
    return jdbcTemplate.query(
        "SELECT conname, pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid ="
            + " CAST(? AS regclass) AND contype <> 'n' ORDER BY conname",
        (rs, i) ->
            new Constraint(
                rs.getString(1), TEXT_LIST.matcher(rs.getString(2)).replaceAll("$1 IN ($2)")),
        table);
  }

  private static String replacing(String table, String name, String definition) {
    return "ALTER TABLE public."
        + table
        + " DROP CONSTRAINT "
        + name
        + ", ADD CONSTRAINT "
        + name
        + " "
        + definition;
  }

  protected void assertRejectsConstraint(Path verify, String table, String part, String changed)
      throws Exception {
    List<Constraint> matching =
        constraints(table).stream()
            .filter(constraint -> constraint.definition().contains(part))
            .toList();
    assertThat(matching).hasSize(1);
    Constraint original = matching.getFirst();

    assertThat(verified(verify, replacing(table, original.name(), original.definition())))
        .as(original.definition())
        .isTrue();
    assertThat(
            verified(
                verify,
                replacing(table, original.name(), original.definition().replace(part, changed))))
        .isFalse();
  }

  protected void assertRejectsChange(Path verify, String change) throws Exception {
    assertThat(verified(verify)).isTrue();
    assertThat(verified(verify, change)).isFalse();
  }
}
