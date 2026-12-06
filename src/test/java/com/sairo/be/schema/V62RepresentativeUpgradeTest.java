package com.sairo.be.schema;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/** V62 대표 권한: 기존 승인 기록은 그대로 두고, 아무에게도 자동으로 대표 권한을 주지 않으며, DB 가드가 대표만 본인 결정을 허용한다. */
@Testcontainers
class V62RepresentativeUpgradeTest {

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

  private Connection connect() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  @Test
  void existingApprovalsArePreservedNoOneIsAutoGrantedAndOnlyTheRepresentativeMaySelfDecide()
      throws Exception {
    flyway("60").migrate();
    long rep;
    long other;
    long revision;
    long rolesBefore;
    try (Connection conn = connect()) {
      long[] ids = new long[8];
      for (int i = 0; i < ids.length; i++) {
        ids[i] = operator(conn, "kakao-" + i);
        role(conn, ids[i], "SECURITY_ADMIN");
        role(conn, ids[i], "OPS");
        role(conn, ids[i], "BILLING");
      }
      rep = ids[6];
      other = ids[7];
      revision = propose(conn, rep, "PRE-V62-INDEPENDENT");
      execute(
          conn,
          "UPDATE billing_launch_promotion_policy_revision SET approved_by_operator_id = "
              + other
              + " WHERE id = "
              + revision);
      rolesBefore = count(conn, "SELECT count(*) FROM operator_role_assignment");
    }

    flyway("latest").migrate();

    try (Connection conn = connect()) {
      assertThat(
              count(
                  conn,
                  "SELECT count(*) FROM operator_role_assignment WHERE role = 'REPRESENTATIVE'"))
          .as("마이그레이션은 누구에게도 대표 권한을 주지 않는다")
          .isZero();
      assertThat(
              count(
                  conn,
                  "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE id = "
                      + revision
                      + " AND proposed_by_operator_id = "
                      + rep
                      + " AND approved_by_operator_id = "
                      + other
                      + " AND approved_at IS NOT NULL"))
          .isEqualTo(1);
      assertThat(count(conn, "SELECT count(*) FROM operator_role_assignment"))
          .isEqualTo(rolesBefore);

      long ordinary = propose(conn, other, "ORDINARY-SELF");
      assertRejected(
          conn,
          "UPDATE billing_launch_promotion_policy_revision SET approved_by_operator_id = "
              + other
              + " WHERE id = "
              + ordinary);
      long campaign = draftCampaign(conn, other);
      assertRejected(
          conn,
          "UPDATE promotion_campaign SET status = 'ACTIVE', activated_by_operator_id = "
              + other
              + " WHERE id = "
              + campaign);

      assertRejected(conn, assign(rep, "0".repeat(64), "대표 최초 지정"));
      assertRejected(conn, assign(rep, sha256("kakao-6"), ""));
      assertRejected(conn, assign(rep, sha256("kakao-7"), "다른 운영자 식별값"));
      assertThat(count(conn, assign(rep, sha256("kakao-6"), "대표 최초 지정"))).isPositive();
      assertRejected(conn, assign(rep, sha256("kakao-6"), "중복 지정 시도"));
      assertThat(
              count(
                  conn,
                  "SELECT count(*) FROM ops_audit_log WHERE operator_account_id = "
                      + rep
                      + " AND action_type = 'OPERATOR_REPRESENTATIVE_ASSIGNED_BY_MIGRATOR'"))
          .isEqualTo(1);

      long representativeOwn = propose(conn, rep, "REPRESENTATIVE-SELF");
      execute(
          conn,
          "UPDATE billing_launch_promotion_policy_revision SET approved_by_operator_id = "
              + rep
              + " WHERE id = "
              + representativeOwn);
      long representativeCampaign = draftCampaign(conn, rep);
      execute(
          conn,
          "UPDATE promotion_campaign SET status = 'ACTIVE', activated_by_operator_id = "
              + rep
              + " WHERE id = "
              + representativeCampaign);
      assertRejected(
          conn,
          "UPDATE billing_launch_promotion_policy_revision SET free_months = 4 WHERE id = "
              + representativeOwn);

      String repRole =
          " FROM operator_role_assignment WHERE operator_account_id = "
              + rep
              + " AND role = 'REPRESENTATIVE'";
      assertRejected(conn, "DELETE" + repRole);
      assertRejected(conn, "UPDATE operator_account SET status = 'DISABLED' WHERE id = " + rep);
      assertRejected(
          conn,
          "UPDATE operator_role_assignment SET role = 'EXEC_VIEW' WHERE operator_account_id = "
              + rep
              + " AND role = 'REPRESENTATIVE'");

      count(conn, assign(other, sha256("kakao-7"), "복구 시험 지정"));
      execute(conn, "DELETE" + repRole);
      long afterRevocation = propose(conn, rep, "AFTER-REVOCATION");
      assertRejected(
          conn,
          "UPDATE billing_launch_promotion_policy_revision SET approved_by_operator_id = "
              + rep
              + " WHERE id = "
              + afterRevocation);
      assertThat(
              count(
                  conn,
                  "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE id = "
                      + representativeOwn
                      + " AND approved_by_operator_id = "
                      + rep))
          .as("대표 자격이 끝나도 그 시점의 대표 결정은 그대로 남는다")
          .isEqualTo(1);
    }
  }

  private static String assign(long operatorId, String hash, String reason) {
    return "SELECT ops_assign_representative(" + operatorId + ", '" + hash + "', '" + reason + "')";
  }

  private static long operator(Connection conn, String key) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO operator_account (kakao_provider_key, name, status, mfa_enabled,"
                + " totp_secret_encrypted) VALUES (?, '운영자', 'ACTIVE', true, 'enc') RETURNING id")) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void role(Connection conn, long id, String role) throws SQLException {
    execute(
        conn,
        "INSERT INTO operator_role_assignment (operator_account_id, role) VALUES ("
            + id
            + ", '"
            + role
            + "')");
  }

  private static long propose(Connection conn, long proposer, String evidence) throws SQLException {
    return count(
        conn,
        "INSERT INTO billing_launch_promotion_policy_revision (action, effective_at, joined_from,"
            + " joined_through, free_months, evidence_reference, proposed_by_operator_id)"
            + " VALUES ('EXTEND', now() + interval '7 days', '2026-12-07', '2027-04-30', 3, '"
            + evidence
            + "', "
            + proposer
            + ") RETURNING id");
  }

  private static long draftCampaign(Connection conn, long creator) throws SQLException {
    return count(
        conn,
        "INSERT INTO promotion_campaign (name, application_starts_at, application_ends_at,"
            + " status, created_by_operator_id) VALUES ('캠페인', now(), now() + interval '30 days',"
            + " 'DRAFT', "
            + creator
            + ") RETURNING id");
  }

  private static void assertRejected(Connection conn, String sql) {
    assertThatThrownBy(() -> execute(conn, sql)).isInstanceOf(SQLException.class);
  }

  private static void execute(Connection conn, String sql) throws SQLException {
    try (Statement statement = conn.createStatement()) {
      statement.execute(sql);
    }
  }

  private static long count(Connection conn, String sql) throws SQLException {
    try (Statement statement = conn.createStatement();
        ResultSet rs = statement.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static String sha256(String value) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }
}
