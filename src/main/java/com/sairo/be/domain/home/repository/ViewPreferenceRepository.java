package com.sairo.be.domain.home.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ViewPreferenceRepository {

  public record PreferenceRow(String key, String value, long version, Instant updatedAt) {}

  private final JdbcClient jdbcClient;

  public ViewPreferenceRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<PreferenceRow> list(long membershipId) {
    return jdbcClient
        .sql(
            "SELECT view_key, NULL::text, version, updated_at FROM view_preference WHERE"
                + " membership_id = :member ORDER BY view_key")
        .param("member", membershipId)
        .query(ViewPreferenceRepository::row)
        .list();
  }

  public Optional<PreferenceRow> find(long membershipId, String key) {
    return jdbcClient
        .sql(
            "SELECT view_key, value::text, version, updated_at FROM view_preference WHERE"
                + " membership_id = :member AND view_key = :key")
        .param("member", membershipId)
        .param("key", key)
        .query(ViewPreferenceRepository::row)
        .optional();
  }

  public int count(long membershipId) {
    return jdbcClient
        .sql("SELECT count(*) FROM view_preference WHERE membership_id = :member")
        .param("member", membershipId)
        .query(Integer.class)
        .single();
  }

  public boolean insert(long officeId, long membershipId, String key, String value, Instant now) {
    return jdbcClient
            .sql(
                "INSERT INTO view_preference (office_id, membership_id, view_key, value,"
                    + " updated_at) VALUES (:office, :member, :key, CAST(:value AS jsonb), :now) ON"
                    + " CONFLICT (membership_id, view_key) DO NOTHING")
            .param("office", officeId)
            .param("member", membershipId)
            .param("key", key)
            .param("value", value)
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  public boolean update(
      long membershipId, String key, String value, long expectedVersion, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE view_preference SET value = CAST(:value AS jsonb), updated_at = :now,"
                    + " version = version + 1 WHERE membership_id = :member AND view_key = :key AND"
                    + " version = :version")
            .param("member", membershipId)
            .param("key", key)
            .param("value", value)
            .param("version", expectedVersion)
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  private static PreferenceRow row(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
    return new PreferenceRow(
        rs.getString(1), rs.getString(2), rs.getLong(3), rs.getTimestamp(4).toInstant());
  }
}
