package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;

public final class RuntimeRoles {

  public static final String MEMBER = "sairo_member_runtime";
  public static final String OPERATOR = "sairo_operator_runtime";
  private static final List<String> WORK = List.of("apply-v151.sql", "apply-v189.sql");
  private static final Path DEPLOYED = Path.of("deploy/db-runtime");

  private final JdbcTemplate jdbcTemplate;

  public RuntimeRoles(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public void create() {
    for (String role : List.of(MEMBER, OPERATOR)) {
      jdbcTemplate.execute("CREATE ROLE " + role + " LOGIN NOINHERIT");
    }
    jdbcTemplate.execute(
        "DO $$ BEGIN EXECUTE format('REVOKE CREATE, TEMP ON DATABASE %I FROM PUBLIC',"
            + " current_database()); END $$");
  }

  public void applyDeployed(String... files) {
    for (String file : files) {
      apply(DEPLOYED.resolve(file));
    }
  }

  public void allowEverythingExceptWork(String role) {
    jdbcTemplate.execute("GRANT USAGE ON SCHEMA public TO " + role);
    jdbcTemplate.execute("GRANT ALL ON ALL TABLES IN SCHEMA public TO " + role);
    jdbcTemplate.execute("GRANT ALL ON ALL SEQUENCES IN SCHEMA public TO " + role);
    applyWork();
  }

  public void applyWork() {
    WORK.forEach(file -> apply(DEPLOYED.resolve(file)));
  }

  public void validateChecks(String file) {
    try (var lines = Files.lines(DEPLOYED.resolve(file))) {
      lines.filter(line -> line.contains(" VALIDATE CONSTRAINT ")).forEach(jdbcTemplate::execute);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private void apply(Path file) {
    try {
      jdbcTemplate.execute(
          Files.readString(file).replace("\r\n", "\n").replaceAll("(?m)^(BEGIN|COMMIT);\\s*$", ""));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  public void act(String role) {
    jdbcTemplate.execute("SET LOCAL ROLE " + role);
  }

  public void restore() {
    jdbcTemplate.execute("RESET ROLE");
  }

  public static void assertDenied(Throwable failure, String table) {
    assertThat(failure).as(table).isNotNull();
    Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
    assertThat(cause).as(table).isInstanceOf(SQLException.class);
    assertThat(((SQLException) cause).getSQLState()).as(table).isEqualTo("42501");
    assertThat(cause.getMessage()).contains(table);
  }
}
