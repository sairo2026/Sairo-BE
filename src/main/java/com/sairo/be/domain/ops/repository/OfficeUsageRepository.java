package com.sairo.be.domain.ops.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class OfficeUsageRepository {

  public record StoredCounts(
      long customers,
      long archivedCustomers,
      long properties,
      long archivedProperties,
      long tasks,
      long contracts) {}

  public record OfficeName(long id, String name, boolean internalTest) {}

  private static final String OFFICE_NAME =
      "SELECT o.id, o.name, (o.internal_test_id IS NOT NULL OR billing_internal_test_office(o.id))"
          + " AS internal_test FROM office o WHERE ";

  private final JdbcClient jdbcClient;

  public OfficeUsageRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void limitTime(Duration timeout) {
    jdbcClient
        .sql("SELECT set_config('statement_timeout', :timeout, true)")
        .param("timeout", Long.toString(timeout.toMillis()))
        .query(String.class)
        .single();
  }

  public List<Long> officeIds() {
    return jdbcClient.sql("SELECT id FROM office ORDER BY id").query(Long.class).list();
  }

  public StoredCounts count(long officeId) {
    return jdbcClient
        .sql(
            """
            SELECT
              (SELECT count(*) FROM customer WHERE office_id = :office AND deleted_at IS NULL),
              (SELECT count(*) FROM customer WHERE office_id = :office AND deleted_at IS NOT NULL),
              (SELECT count(*) FROM property WHERE office_id = :office AND deleted_at IS NULL),
              (SELECT count(*) FROM property WHERE office_id = :office AND deleted_at IS NOT NULL),
              (SELECT count(*) FROM task WHERE office_id = :office),
              (SELECT count(*) FROM contract
                WHERE office_id = :office AND duplicate_excluded_at IS NULL)
            """)
        .param("office", officeId)
        .query(
            (rs, i) ->
                new StoredCounts(
                    rs.getLong(1),
                    rs.getLong(2),
                    rs.getLong(3),
                    rs.getLong(4),
                    rs.getLong(5),
                    rs.getLong(6)))
        .single();
  }

  public Optional<OfficeName> office(long officeId) {
    return jdbcClient
        .sql(OFFICE_NAME + "o.id = :id")
        .param("id", officeId)
        .query(OfficeUsageRepository::mapName)
        .optional();
  }

  public List<OfficeName> offices(Collection<Long> officeIds) {
    if (officeIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(OFFICE_NAME + "o.id IN (:ids)")
        .param("ids", officeIds)
        .query(OfficeUsageRepository::mapName)
        .list();
  }

  public List<Long> officesWithMembers(long atLeast, int limit) {
    return jdbcClient
        .sql(
            "SELECT office_id FROM office_membership WHERE status = 'APPROVED' GROUP BY office_id"
                + " HAVING count(*) >= :atLeast ORDER BY count(*) DESC, office_id LIMIT :limit")
        .param("atLeast", atLeast)
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public List<Long> approvedUserIds(long officeId) {
    return jdbcClient
        .sql(
            "SELECT user_id FROM office_membership WHERE office_id = :office AND status ="
                + " 'APPROVED' ORDER BY id")
        .param("office", officeId)
        .query(Long.class)
        .list();
  }

  private static OfficeName mapName(ResultSet rs, int row) throws SQLException {
    return new OfficeName(rs.getLong("id"), rs.getString("name"), rs.getBoolean("internal_test"));
  }
}
