package com.sairo.be.domain.visit.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class VisitEventRepository {

  public record VisitEvent(
      long id,
      String toStatus,
      String currentStatus,
      boolean change,
      String reason,
      Long actorMembershipId,
      long officeId,
      long coordinationId,
      Long applicantMembershipId,
      Long managerMembershipId) {}

  public static final String KEY = "visit-request:";
  static final int SCAN = 5000;
  private static final int QUERY_SECONDS = 5;

  private final JdbcClient jdbcClient;

  public VisitEventRepository(DataSource dataSource) {
    JdbcTemplate limited = new JdbcTemplate(dataSource);
    limited.setQueryTimeout(QUERY_SECONDS);
    this.jdbcClient = JdbcClient.create(limited);
  }

  public List<VisitEvent> untold(Instant since, int limit) {
    return jdbcClient
        .sql(
            """
            SELECT h.id, h.to_status, r.status AS current_status, r.request_kind, h.reason,
                   h.actor_membership_id, r.applicant_office_id, r.coordination_id,
                   a.id AS applicant, m.id AS manager
              FROM visit_request_status_history h
              JOIN visit_request r ON r.id = h.request_id
              JOIN visit_coordination c ON c.id = r.coordination_id
              LEFT JOIN office_membership a ON a.id = r.applicant_membership_id
                   AND a.office_id = r.applicant_office_id AND a.status = 'APPROVED'
              LEFT JOIN office_membership m ON m.id = c.manager_membership_id
                   AND m.office_id = r.applicant_office_id AND m.status = 'APPROVED'
             WHERE h.id > (SELECT COALESCE(max(id), 0) - :scan FROM visit_request_status_history)
               AND h.created_at >= :since AND h.to_status <> 'SELECTED'
               AND NOT EXISTS (SELECT FROM notification_event e WHERE e.event_key = :key || h.id)
             ORDER BY h.id LIMIT :limit
            """)
        .param("scan", SCAN)
        .param("since", Timestamp.from(since))
        .param("key", KEY)
        .param("limit", limit)
        .query(
            (rs, i) ->
                new VisitEvent(
                    rs.getLong("id"),
                    rs.getString("to_status"),
                    rs.getString("current_status"),
                    "CHANGE".equals(rs.getString("request_kind")),
                    rs.getString("reason"),
                    rs.getObject("actor_membership_id", Long.class),
                    rs.getLong("applicant_office_id"),
                    rs.getLong("coordination_id"),
                    rs.getObject("applicant", Long.class),
                    rs.getObject("manager", Long.class)))
        .list();
  }
}
