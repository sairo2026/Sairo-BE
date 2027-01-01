package com.sairo.be.domain.office.repository;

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
public class OfficeCoOwnerRepository {

  public record Row(
      long membershipId,
      String name,
      boolean suspended,
      boolean staff,
      boolean consent,
      Instant grantedAt,
      Instant suspendedAt,
      long version) {}

  private static final String SELECT_LIVE =
      "SELECT c.membership_id, u.name, c.status, c.can_manage_staff, c.can_manage_consent,"
          + " c.granted_at, c.suspended_at, c.version FROM office_co_owner c JOIN"
          + " office_membership m ON m.id = c.membership_id JOIN app_user u ON u.id = m.user_id"
          + " WHERE c.office_id = :office AND c.status <> 'ENDED' AND m.status = 'APPROVED' AND"
          + " m.role = 'AGENT' AND office_co_owner_uninterrupted(c.membership_id, c.granted_at)";

  private final JdbcClient jdbcClient;

  public OfficeCoOwnerRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<Row> list(long officeId, int limit) {
    return jdbcClient
        .sql(SELECT_LIVE + " ORDER BY c.id LIMIT :limit")
        .param("office", officeId)
        .param("limit", limit)
        .query(OfficeCoOwnerRepository::map)
        .list();
  }

  public Optional<Row> find(long officeId, long membershipId) {
    return jdbcClient
        .sql(SELECT_LIVE + " AND c.membership_id = :membership")
        .param("office", officeId)
        .param("membership", membershipId)
        .query(OfficeCoOwnerRepository::map)
        .optional();
  }

  public void insert(
      long officeId,
      long membershipId,
      boolean staff,
      boolean consent,
      long grantedByMembershipId,
      Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO office_co_owner (office_id, membership_id, status, can_manage_staff,"
                + " can_manage_consent, granted_by_membership_id, granted_at, updated_at, version)"
                + " VALUES (:office, :membership, 'ACTIVE', :staff, :consent, :grantedBy, :now, :now,"
                + " (SELECT COALESCE(max(version), 0) + 1 FROM office_co_owner WHERE membership_id ="
                + " :membership))")
        .param("office", officeId)
        .param("membership", membershipId)
        .param("staff", staff)
        .param("consent", consent)
        .param("grantedBy", grantedByMembershipId)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void changePermissions(long membershipId, boolean staff, boolean consent, Instant now) {
    jdbcClient
        .sql(
            "UPDATE office_co_owner SET can_manage_staff = :staff, can_manage_consent = :consent,"
                + " updated_at = :now, version = version + 1 WHERE membership_id = :membership AND"
                + " status <> 'ENDED'")
        .param("staff", staff)
        .param("consent", consent)
        .param("now", Timestamp.from(now))
        .param("membership", membershipId)
        .update();
  }

  public void suspend(long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE office_co_owner SET status = 'SUSPENDED', suspended_at = :now, updated_at ="
                + " :now, version = version + 1 WHERE membership_id = :membership AND status ="
                + " 'ACTIVE'")
        .param("now", Timestamp.from(now))
        .param("membership", membershipId)
        .update();
  }

  public void resume(long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE office_co_owner SET status = 'ACTIVE', suspended_at = NULL, updated_at = :now,"
                + " version = version + 1 WHERE membership_id = :membership AND status ="
                + " 'SUSPENDED'")
        .param("now", Timestamp.from(now))
        .param("membership", membershipId)
        .update();
  }

  public int end(long membershipId, Instant now) {
    return jdbcClient
        .sql(
            "UPDATE office_co_owner SET status = 'ENDED', ended_at = :now, updated_at = :now,"
                + " version = version + 1 WHERE membership_id = :membership AND status <> 'ENDED'")
        .param("now", Timestamp.from(now))
        .param("membership", membershipId)
        .update();
  }

  public void endOfUser(long userId, Instant now) {
    endWhere(
        "membership_id IN (SELECT id FROM office_membership WHERE user_id = :target)", userId, now);
  }

  public void endInOffice(long officeId, Instant now) {
    endWhere("office_id = :target", officeId, now);
  }

  private void endWhere(String condition, long target, Instant now) {
    jdbcClient
        .sql(
            "UPDATE office_co_owner SET status = 'ENDED', ended_at = :now, updated_at = :now,"
                + " version = version + 1 WHERE status <> 'ENDED' AND "
                + condition)
        .param("now", Timestamp.from(now))
        .param("target", target)
        .update();
  }

  private static Row map(ResultSet rs, int rowNum) throws SQLException {
    Timestamp suspendedAt = rs.getTimestamp("suspended_at");
    return new Row(
        rs.getLong("membership_id"),
        rs.getString("name"),
        "SUSPENDED".equals(rs.getString("status")),
        rs.getBoolean("can_manage_staff"),
        rs.getBoolean("can_manage_consent"),
        rs.getTimestamp("granted_at").toInstant(),
        suspendedAt == null ? null : suspendedAt.toInstant(),
        rs.getLong("version"));
  }
}
