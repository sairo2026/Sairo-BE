package com.sairo.be.domain.customer.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class DemandMatchExclusionRepository {

  public record ExclusionRow(
      long conditionId,
      long propertyId,
      String reason,
      Instant excludedAt,
      long excludedByMembershipId,
      Instant restoredAt,
      Long restoredByMembershipId) {}

  public record HistoryRow(ExclusionRow exclusion, String propertyName) {}

  static final String NOT_EXCLUDED =
      " AND NOT EXISTS (SELECT FROM demand_match_exclusion x WHERE x.demand_condition_id = %s"
          + " AND x.property_id = o.property_id AND x.restored_at IS NULL OFFSET 0)";

  private static final String COLUMNS =
      "x.demand_condition_id, x.property_id, x.reason, x.excluded_at,"
          + " x.excluded_by_membership_id, x.restored_at, x.restored_by_membership_id";

  private final JdbcClient jdbcClient;

  public DemandMatchExclusionRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<ExclusionRow> findActive(long conditionId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM demand_match_exclusion x WHERE x.demand_condition_id = :condition"
                + " AND x.property_id = :property AND x.restored_at IS NULL")
        .param("condition", conditionId)
        .param("property", propertyId)
        .query(DemandMatchExclusionRepository::exclusion)
        .optional();
  }

  public List<ExclusionRow> findActiveOfCondition(long conditionId, Collection<Long> propertyIds) {
    return findActive("x.demand_condition_id = :one AND x.property_id", conditionId, propertyIds);
  }

  public List<ExclusionRow> findActiveOfProperty(long propertyId, Collection<Long> conditionIds) {
    return findActive("x.property_id = :one AND x.demand_condition_id", propertyId, conditionIds);
  }

  private List<ExclusionRow> findActive(String pair, long one, Collection<Long> others) {
    if (others.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM demand_match_exclusion x WHERE "
                + pair
                + " IN (:others) AND x.restored_at IS NULL")
        .param("one", one)
        .param("others", others)
        .query(DemandMatchExclusionRepository::exclusion)
        .list();
  }

  public void insert(
      long officeId,
      long conditionId,
      long propertyId,
      String reason,
      long membershipId,
      Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO demand_match_exclusion (office_id, demand_condition_id, property_id,"
                + " reason, excluded_at, excluded_by_membership_id) VALUES (:office, :condition,"
                + " :property, :reason, :now, :member)")
        .param("office", officeId)
        .param("condition", conditionId)
        .param("property", propertyId)
        .param("reason", reason)
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .update();
  }

  public void restore(long conditionId, long propertyId, long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE demand_match_exclusion SET restored_at = :now, restored_by_membership_id ="
                + " :member WHERE demand_condition_id = :condition AND property_id = :property"
                + " AND restored_at IS NULL")
        .param("now", Timestamp.from(now))
        .param("member", membershipId)
        .param("condition", conditionId)
        .param("property", propertyId)
        .update();
  }

  public List<HistoryRow> history(long conditionId, int limit, long offset) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + ", p.name AS property_name FROM demand_match_exclusion x JOIN property p ON p.id"
                + " = x.property_id WHERE x.demand_condition_id = :condition ORDER BY x.id DESC"
                + " LIMIT :limit OFFSET :offset")
        .param("condition", conditionId)
        .param("limit", limit)
        .param("offset", offset)
        .query((rs, rowNum) -> new HistoryRow(exclusion(rs, rowNum), rs.getString("property_name")))
        .list();
  }

  private static ExclusionRow exclusion(ResultSet rs, int rowNum) throws SQLException {
    Timestamp restoredAt = rs.getTimestamp("restored_at");
    return new ExclusionRow(
        rs.getLong("demand_condition_id"),
        rs.getLong("property_id"),
        rs.getString("reason"),
        rs.getTimestamp("excluded_at").toInstant(),
        rs.getLong("excluded_by_membership_id"),
        restoredAt == null ? null : restoredAt.toInstant(),
        rs.getObject("restored_by_membership_id", Long.class));
  }
}
