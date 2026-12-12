package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
class EnterpriseLeadRetentionNotesMigrationTest {

  @Container
  private final PostgreSQLContainer postgres =
      new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"));

  private Flyway flyway(String target) {
    return Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("filesystem:src/main/resources/db/migration")
        .target(target)
        .load();
  }

  private Connection connect() throws Exception {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private String note(Connection conn, String ruleCode) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT basis_note FROM legal_retention_rule WHERE rule_code = ?")) {
      ps.setString(1, ruleCode);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  private long version(Connection conn, String ruleCode) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT version FROM legal_retention_rule WHERE rule_code = ?")) {
      ps.setString(1, ruleCode);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  @Test
  void V80은_식별정보를_비우는_설명으로_바꾸고_운영자가_고친_설명은_그대로_둔다() throws Exception {
    flyway("79").migrate();
    try (Connection conn = connect()) {
      assertThat(note(conn, "ENTERPRISE_LEAD_CLOSED")).contains("지우지 않는다");
      try (Statement st = conn.createStatement()) {
        st.executeUpdate(
            "UPDATE legal_retention_rule SET basis_note = '운영자가 고친 설명' WHERE rule_code ="
                + " 'ENTERPRISE_LEAD'");
      }
      long closedBefore = version(conn, "ENTERPRISE_LEAD_CLOSED");

      flyway("latest").migrate();

      assertThat(note(conn, "ENTERPRISE_LEAD_CLOSED")).contains("비우며").doesNotContain("지우지 않는다");
      assertThat(version(conn, "ENTERPRISE_LEAD_CLOSED")).isEqualTo(closedBefore + 1);
      assertThat(note(conn, "ENTERPRISE_LEAD")).isEqualTo("운영자가 고친 설명");
    }
  }
}
