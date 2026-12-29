package com.sairo.be.domain.office.repository;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.entity.OfficeMembershipStatus;
import com.sairo.be.domain.office.entity.OfficeRequestSource;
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
      Instant requestedAt,
      Instant expiresAt,
      Instant nextAttemptAt,
      Instant processedAt,
      Instant cancelledAt,
      OfficeMembershipStatus membershipStatus,
      Instant membershipAcceptedAt,
      Instant membershipExpiresAt) {}

  public record OpenMembership(
      long id,
      long officeId,
      OfficeMembershipRole role,
      OfficeMembershipStatus status,
      OfficeRequestSource source,
      Instant acceptedAt) {}

  private static final String SELECT =
      "SELECT i.id, i.office_id, i.email, i.role, i.generic_staff, i.invited_by_membership_id,"
          + " i.membership_id, i.requested_at, i.expires_at, i.next_attempt_at, i.processed_at,"
          + " i.cancelled_at, m.status AS membership_status, m.invitation_accepted_at,"
          + " m.invitation_expires_at FROM office_membership_invitation i LEFT JOIN"
          + " office_membership m ON m.id = i.membership_id";

  private final JdbcClient jdbcClient;

  public MembershipInvitationRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public long accept(
      long officeId,
      String email,
      OfficeMembershipRole role,
      boolean genericStaff,
      long invitedByMembershipId,
      Instant now,
      Instant expiresAt) {
    return jdbcClient
        .sql(
            "INSERT INTO office_membership_invitation (office_id, email, role, generic_staff,"
                + " invited_by_membership_id, requested_at, expires_at, next_attempt_at) VALUES"
                + " (:office, :email, :role, :generic, :inviter, :now, :expires, :now) ON CONFLICT"
                + " (office_id, email) DO UPDATE SET role = EXCLUDED.role, generic_staff ="
                + " EXCLUDED.generic_staff, invited_by_membership_id ="
                + " EXCLUDED.invited_by_membership_id, membership_id = NULL, requested_at ="
                + " EXCLUDED.requested_at, expires_at = EXCLUDED.expires_at, next_attempt_at ="
                + " EXCLUDED.next_attempt_at, attempts = 0, processed_at = NULL, cancelled_at ="
                + " NULL RETURNING id")
        .param("office", officeId)
        .param("email", email)
        .param("role", role.name())
        .param("generic", genericStaff)
        .param("inviter", invitedByMembershipId)
        .param("now", Timestamp.from(now))
        .param("expires", Timestamp.from(expiresAt))
        .query(Long.class)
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

  public List<Row> page(long officeId, Long beforeId, int limit) {
    return jdbcClient
        .sql(
            SELECT
                + " WHERE i.office_id = :office AND i.id < :before ORDER BY i.id DESC LIMIT :limit")
        .param("office", officeId)
        .param("before", beforeId == null ? Long.MAX_VALUE : beforeId)
        .param("limit", limit)
        .query(MembershipInvitationRepository::map)
        .list();
  }

  public List<Long> due(Instant now, int limit) {
    return jdbcClient
        .sql(
            "SELECT id FROM office_membership_invitation WHERE processed_at IS NULL AND"
                + " cancelled_at IS NULL AND next_attempt_at <= :now AND attempts < :max ORDER BY"
                + " next_attempt_at LIMIT :limit")
        .param("now", Timestamp.from(now))
        .param("max", MAX_ATTEMPTS)
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public void postpone(long id, Instant nextAttemptAt) {
    jdbcClient
        .sql(
            "UPDATE office_membership_invitation SET attempts = attempts + 1, next_attempt_at ="
                + " :next WHERE id = :id AND processed_at IS NULL")
        .param("next", Timestamp.from(nextAttemptAt))
        .param("id", id)
        .update();
  }

  public void settle(long id, Instant now) {
    jdbcClient
        .sql("UPDATE office_membership_invitation SET processed_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void settleDelivered(long id, Instant claimedUntil, Instant now) {
    jdbcClient
        .sql(
            "UPDATE office_membership_invitation SET processed_at = :now WHERE id = :id AND"
                + " next_attempt_at = :claimed")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .param("claimed", Timestamp.from(claimedUntil))
        .update();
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

  public Optional<OpenMembership> openMembership(long userId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT id, office_id, role, status, request_source, invitation_accepted_at FROM"
                + " office_membership WHERE user_id = :user AND status IN"
                + " ('APPROVED','PENDING','SUSPENDED') ORDER BY (office_id = :office) DESC, id"
                + " LIMIT 1")
        .param("user", userId)
        .param("office", officeId)
        .query(
            (rs, i) ->
                new OpenMembership(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    OfficeMembershipRole.valueOf(rs.getString("role")),
                    OfficeMembershipStatus.valueOf(rs.getString("status")),
                    OfficeRequestSource.valueOf(rs.getString("request_source")),
                    instant(rs, "invitation_accepted_at")))
        .optional();
  }

  private static Row map(ResultSet rs, int rowNumber) throws SQLException {
    String membershipStatus = rs.getString("membership_status");
    return new Row(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("email"),
        OfficeMembershipRole.valueOf(rs.getString("role")),
        rs.getBoolean("generic_staff"),
        rs.getLong("invited_by_membership_id"),
        rs.getObject("membership_id", Long.class),
        instant(rs, "requested_at"),
        instant(rs, "expires_at"),
        instant(rs, "next_attempt_at"),
        instant(rs, "processed_at"),
        instant(rs, "cancelled_at"),
        membershipStatus == null ? null : OfficeMembershipStatus.valueOf(membershipStatus),
        instant(rs, "invitation_accepted_at"),
        instant(rs, "invitation_expires_at"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
