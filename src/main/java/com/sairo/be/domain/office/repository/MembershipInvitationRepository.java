package com.sairo.be.domain.office.repository;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class MembershipInvitationRepository {

  public static final int MAX_ATTEMPTS = 5;

  public record Row(
      long id,
      long officeId,
      String email,
      OfficeMembershipRole role,
      boolean genericStaff,
      long invitedByMembershipId,
      Long membershipId,
      int generation,
      Instant requestedAt,
      Instant expiresAt,
      Instant nextAttemptAt,
      Instant processedAt,
      Instant cancelledAt,
      Instant membershipAcceptedAt) {}

  public record Ref(long id, int generation) {}

  private static final String SELECT =
      "SELECT i.id, i.office_id, i.email, i.role, i.generic_staff, i.invited_by_membership_id,"
          + " i.membership_id, i.generation, i.requested_at, i.expires_at, i.next_attempt_at,"
          + " i.processed_at, i.cancelled_at, m.invitation_accepted_at FROM"
          + " office_membership_invitation i LEFT JOIN office_membership m ON m.id ="
          + " i.membership_id";

  private final JdbcClient jdbcClient;

  public MembershipInvitationRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Ref accept(
      long officeId,
      String email,
      OfficeMembershipRole role,
      boolean genericStaff,
      long invitedByMembershipId,
      Instant now,
      Instant expiresAt) {
    return jdbcClient
        .sql(
            "INSERT INTO office_membership_invitation AS i (office_id, email, role, generic_staff,"
                + " invited_by_membership_id, requested_at, expires_at, next_attempt_at) VALUES"
                + " (:office, :email, :role, :generic, :inviter, :now, :expires, :now) ON CONFLICT"
                + " (office_id, email) DO UPDATE SET role = EXCLUDED.role, generic_staff ="
                + " EXCLUDED.generic_staff, invited_by_membership_id ="
                + " EXCLUDED.invited_by_membership_id, membership_id = (SELECT m.id FROM"
                + " office_membership m WHERE m.id = i.membership_id AND m.status IN"
                + " ('APPROVED','PENDING','SUSPENDED')), generation = i.generation + 1,"
                + " requested_at = EXCLUDED.requested_at, expires_at = EXCLUDED.expires_at,"
                + " next_attempt_at = EXCLUDED.next_attempt_at, attempts = 0, processed_at ="
                + " NULL, cancelled_at = NULL RETURNING i.id, i.generation")
        .param("office", officeId)
        .param("email", email)
        .param("role", role.name())
        .param("generic", genericStaff)
        .param("inviter", invitedByMembershipId)
        .param("now", Timestamp.from(now))
        .param("expires", Timestamp.from(expiresAt))
        .query((rs, i) -> new Ref(rs.getLong("id"), rs.getInt("generation")))
        .single();
  }

  public Optional<Long> officeOf(long id) {
    return jdbcClient
        .sql("SELECT office_id FROM office_membership_invitation WHERE id = :id")
        .param("id", id)
        .query(Long.class)
        .optional();
  }

  public Optional<Row> lock(long id) {
    return jdbcClient
        .sql(SELECT + " WHERE i.id = :id FOR UPDATE OF i")
        .param("id", id)
        .query(MembershipInvitationRepository::map)
        .optional();
  }

  public List<Row> page(long officeId, Instant beforeRequestedAt, long beforeId, int limit) {
    return jdbcClient
        .sql(
            SELECT
                + " WHERE i.office_id = :office AND (i.requested_at, i.id) < (:beforeAt, :before)"
                + " ORDER BY i.requested_at DESC, i.id DESC LIMIT :limit")
        .param("office", officeId)
        .param("beforeAt", Timestamp.from(beforeRequestedAt))
        .param("before", beforeId)
        .param("limit", limit)
        .query(MembershipInvitationRepository::map)
        .list();
  }

  public List<Ref> due(Instant now, int limit) {
    return jdbcClient
        .sql(
            "SELECT id, generation FROM office_membership_invitation WHERE processed_at IS NULL AND"
                + " cancelled_at IS NULL AND next_attempt_at <= :now AND attempts < :max ORDER BY"
                + " next_attempt_at LIMIT :limit")
        .param("now", Timestamp.from(now))
        .param("max", MAX_ATTEMPTS)
        .param("limit", limit)
        .query((rs, i) -> new Ref(rs.getLong("id"), rs.getInt("generation")))
        .list();
  }

  public void postpone(Ref ref, Instant nextAttemptAt) {
    jdbcClient
        .sql(
            "UPDATE office_membership_invitation SET attempts = attempts + 1, next_attempt_at ="
                + " :next WHERE id = :id AND generation = :generation AND processed_at IS NULL")
        .param("next", Timestamp.from(nextAttemptAt))
        .param("id", ref.id())
        .param("generation", ref.generation())
        .update();
  }

  public void settle(Ref ref, Instant now) {
    jdbcClient
        .sql(
            "UPDATE office_membership_invitation SET processed_at = :now WHERE id = :id AND"
                + " generation = :generation AND processed_at IS NULL")
        .param("now", Timestamp.from(now))
        .param("id", ref.id())
        .param("generation", ref.generation())
        .update();
  }

  public List<Ref> abandonExhausted(Instant now) {
    List<Ref> abandoned =
        jdbcClient
            .sql(
                "UPDATE office_membership_invitation SET processed_at = :now WHERE processed_at IS"
                    + " NULL AND cancelled_at IS NULL AND attempts >= :max AND next_attempt_at <="
                    + " :now RETURNING id, generation")
            .param("now", Timestamp.from(now))
            .param("max", MAX_ATTEMPTS)
            .query((rs, i) -> new Ref(rs.getLong("id"), rs.getInt("generation")))
            .list();
    for (Ref ref : abandoned) {
      jdbcClient
          .sql(
              "INSERT INTO system_job_run (job_name, idempotency_key, status, scheduled_at,"
                  + " started_at, finished_at, error_code) VALUES ('membership-invitation', :key,"
                  + " 'FAILED', :now, :now, :now, 'INVITATION_ABANDONED') ON CONFLICT"
                  + " (idempotency_key) DO NOTHING")
          .param("key", "membership-invitation:" + ref.id() + ":" + ref.generation())
          .param("now", Timestamp.from(now))
          .update();
    }
    return abandoned;
  }

  public void link(long id, long membershipId) {
    jdbcClient
        .sql("UPDATE office_membership_invitation SET membership_id = :membership WHERE id = :id")
        .param("membership", membershipId)
        .param("id", id)
        .update();
  }

  public void cancel(long id, Instant now) {
    jdbcClient
        .sql("UPDATE office_membership_invitation SET cancelled_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public int purgeExpiredBefore(Instant cutoff, int limit) {
    return jdbcClient
        .sql(
            "DELETE FROM office_membership_invitation WHERE id IN (SELECT id FROM"
                + " office_membership_invitation WHERE expires_at < :cutoff ORDER BY id LIMIT"
                + " :limit)")
        .param("cutoff", Timestamp.from(cutoff))
        .param("limit", limit)
        .update();
  }

  public Optional<Long> verifiedUser(String email) {
    return jdbcClient
        .sql(
            "SELECT id FROM app_user WHERE lower(email) = :email AND account_status = 'ACTIVE' AND"
                + " email_verified_at IS NOT NULL")
        .param("email", email)
        .query(Long.class)
        .optional();
  }

  public Optional<Long> lockOpenMembership(long userId) {
    return jdbcClient
        .sql(
            "SELECT id FROM office_membership WHERE user_id = :user AND status IN"
                + " ('APPROVED','PENDING','SUSPENDED') ORDER BY id LIMIT 1 FOR UPDATE")
        .param("user", userId)
        .query(Long.class)
        .optional();
  }

  public Optional<Long> openInvitedMembership(long officeId, String email) {
    return jdbcClient
        .sql(
            "SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id WHERE"
                + " m.office_id = :office AND m.status = 'PENDING' AND m.request_source = 'INVITE'"
                + " AND lower(u.email) = :email ORDER BY m.id DESC LIMIT 1")
        .param("office", officeId)
        .param("email", email)
        .query(Long.class)
        .optional();
  }

  private static Row map(ResultSet rs, int rowNumber) throws SQLException {
    return new Row(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("email"),
        OfficeMembershipRole.valueOf(rs.getString("role")),
        rs.getBoolean("generic_staff"),
        rs.getLong("invited_by_membership_id"),
        rs.getObject("membership_id", Long.class),
        rs.getInt("generation"),
        instant(rs, "requested_at"),
        instant(rs, "expires_at"),
        instant(rs, "next_attempt_at"),
        instant(rs, "processed_at"),
        instant(rs, "cancelled_at"),
        instant(rs, "invitation_accepted_at"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
