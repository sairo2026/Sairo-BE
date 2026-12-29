package com.sairo.be.domain.visit.repository;

import com.sairo.be.domain.visit.entity.CoordinationStatus;
import com.sairo.be.global.security.scope.RecordScopeSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class VisitCoordinationReadRepository {

  public record ListRow(
      long id,
      Long customerId,
      String customerName,
      long managerMembershipId,
      CoordinationStatus status,
      LocalDate periodStartDate,
      LocalDate periodEndDate,
      Instant createdAt,
      Instant updatedAt,
      long version) {}

  public record CandidateRow(long coordinationId, long id, String propertyName) {}

  private final JdbcClient jdbcClient;

  public VisitCoordinationReadRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<ListRow> findPage(
      long officeId,
      Long managerScope,
      List<CoordinationStatus> statuses,
      Long customerId,
      int limit,
      long offset) {
    Map<String, Object> params = new HashMap<>();
    String where = where(officeId, managerScope, statuses, customerId, params);
    params.put("limit", limit);
    params.put("offset", offset);
    return jdbcClient
        .sql(
            "SELECT page.*, coalesce(c.name, '') AS customer_name FROM ("
                + "SELECT id, office_id, customer_id, manager_membership_id, status,"
                + " period_start_date, period_end_date, created_at, updated_at, version"
                + " FROM visit_coordination"
                + where
                + " ORDER BY updated_at DESC, id DESC LIMIT :limit OFFSET :offset) page"
                + " LEFT JOIN customer c ON c.id = page.customer_id AND c.office_id = page.office_id"
                + " ORDER BY page.updated_at DESC, page.id DESC")
        .params(params)
        .query(
            (rs, rowNum) ->
                new ListRow(
                    rs.getLong("id"),
                    rs.getObject("customer_id", Long.class),
                    rs.getString("customer_name"),
                    rs.getLong("manager_membership_id"),
                    CoordinationStatus.valueOf(rs.getString("status")),
                    rs.getObject("period_start_date", LocalDate.class),
                    rs.getObject("period_end_date", LocalDate.class),
                    toInstant(rs.getTimestamp("created_at")),
                    toInstant(rs.getTimestamp("updated_at")),
                    rs.getLong("version")))
        .list();
  }

  public List<CandidateRow> findCandidates(
      long officeId, List<Long> coordinationIds, Long visibleTo) {
    if (coordinationIds.isEmpty()) {
      return List.of();
    }
    Map<String, Object> params = new HashMap<>();
    if (visibleTo != null) {
      RecordScopeSql.bind(params, officeId, visibleTo);
    }
    return jdbcClient
        .sql(
            """
            SELECT v.coordination_id, v.id, %s AS property_name
            FROM visit_candidate_property v
            LEFT JOIN property p ON p.id = v.property_id AND p.office_id = v.property_office_id
            WHERE v.office_id = :officeId AND v.coordination_id IN (:coordinationIds)
            ORDER BY v.sort_order, v.id
            """
                .formatted(RecordScopeSql.propertyName("coalesce(p.name, '')", "p.id", visibleTo)))
        .params(params)
        .param("officeId", officeId)
        .param("coordinationIds", coordinationIds)
        .query(
            (rs, rowNum) ->
                new CandidateRow(
                    rs.getLong("coordination_id"), rs.getLong("id"), rs.getString("property_name")))
        .list();
  }

  public long count(
      long officeId, Long managerScope, List<CoordinationStatus> statuses, Long customerId) {
    Map<String, Object> params = new HashMap<>();
    String where = where(officeId, managerScope, statuses, customerId, params);
    return jdbcClient
        .sql("SELECT count(*) FROM visit_coordination" + where)
        .params(params)
        .query(Long.class)
        .single();
  }

  public Map<CoordinationStatus, Long> statusCounts(long officeId, Long managerScope) {
    Map<CoordinationStatus, Long> counts = new EnumMap<>(CoordinationStatus.class);
    for (CoordinationStatus status : CoordinationStatus.values()) {
      counts.put(status, 0L);
    }
    Map<String, Object> params = new HashMap<>();
    String where = where(officeId, managerScope, List.of(), null, params);
    jdbcClient
        .sql(
            "SELECT status, sum(coordination_count) AS total FROM visit_coordination_status_count"
                + where
                + " GROUP BY status")
        .params(params)
        .query(
            (rs, rowNum) -> {
              counts.put(CoordinationStatus.valueOf(rs.getString("status")), rs.getLong("total"));
              return null;
            })
        .list();
    return counts;
  }

  private static String where(
      long officeId,
      Long managerScope,
      List<CoordinationStatus> statuses,
      Long customerId,
      Map<String, Object> params) {
    StringBuilder where = new StringBuilder(" WHERE office_id = :officeId");
    params.put("officeId", officeId);
    if (managerScope != null) {
      where.append(" AND manager_membership_id = :managerScope");
      params.put("managerScope", managerScope);
    }
    if (customerId != null) {
      where.append(" AND customer_id = :customerId");
      params.put("customerId", customerId);
    }
    if (!statuses.isEmpty()) {
      where.append(" AND status IN (:statuses)");
      params.put("statuses", statuses.stream().map(CoordinationStatus::name).toList());
    }
    return where.toString();
  }

  private static Instant toInstant(Timestamp timestamp) {
    return timestamp.toInstant();
  }
}
