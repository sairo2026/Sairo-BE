package com.sairo.be.demo.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("demo")
@Repository
public class DemoVisitRepository {

  private static final String SHIFT = " + make_interval(days => :days)";

  private final JdbcClient jdbc;

  public DemoVisitRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public record ItemRow(long id, long candidatePropertyId, Instant startAt, String result) {}

  public long coordinationVersion(long coordinationId) {
    return jdbc.sql("SELECT version FROM visit_coordination WHERE id = :id")
        .param("id", coordinationId)
        .query(Long.class)
        .single();
  }

  public long requestVersion(long requestId) {
    return jdbc.sql("SELECT version FROM visit_request WHERE id = :id")
        .param("id", requestId)
        .query(Long.class)
        .single();
  }

  public List<ItemRow> items(long coordinationId) {
    return jdbc.sql(
            "SELECT id, candidate_property_id, scheduled_start_at, result FROM visit_schedule_item"
                + " WHERE coordination_id = :id ORDER BY sort_order, id")
        .param("id", coordinationId)
        .query(
            (rs, row) ->
                new ItemRow(
                    rs.getLong("id"),
                    rs.getLong("candidate_property_id"),
                    rs.getTimestamp("scheduled_start_at").toInstant(),
                    rs.getString("result")))
        .list();
  }

  public void shiftSchedule(long coordinationId, int days) {
    if (days == 0) {
      return;
    }
    update(
        "UPDATE visit_coordination SET period_start_date = period_start_date + CAST(:days AS integer),"
            + " period_end_date = period_end_date + CAST(:days AS integer) WHERE id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_customer_time_slot s SET starts_at = s.starts_at"
            + SHIFT
            + ", ends_at = s.ends_at"
            + SHIFT
            + " FROM visit_customer_link l WHERE l.id = s.customer_link_id"
            + " AND l.coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_candidate_property SET suggested_start_at = suggested_start_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_request SET requested_start_at = requested_start_at"
            + SHIFT
            + ", requested_end_at = requested_end_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_schedule_item SET scheduled_start_at = scheduled_start_at"
            + SHIFT
            + ", scheduled_end_at = scheduled_end_at"
            + SHIFT
            + ", travel_starts_at = travel_starts_at"
            + SHIFT
            + ", travel_ends_at = travel_ends_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
  }

  public void shiftHistory(long coordinationId, int days) {
    if (days == 0) {
      return;
    }
    update(
        "UPDATE visit_coordination SET created_at = created_at"
            + SHIFT
            + ", updated_at = updated_at"
            + SHIFT
            + " WHERE id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_coordination_status_history SET effective_at = effective_at"
            + SHIFT
            + ", created_at = created_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_request SET submitted_at = submitted_at"
            + SHIFT
            + ", closed_at = closed_at"
            + SHIFT
            + ", updated_at = updated_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_request_status_history h SET effective_at = h.effective_at"
            + SHIFT
            + ", created_at = h.created_at"
            + SHIFT
            + " FROM visit_request r WHERE r.id = h.request_id AND r.coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_request_selection s SET selected_at = s.selected_at"
            + SHIFT
            + " FROM visit_request r WHERE r.id = s.request_id AND r.coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_customer_link SET issued_at = issued_at"
            + SHIFT
            + ", responded_at = responded_at"
            + SHIFT
            + ", expires_at = expires_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_customer_time_slot s SET created_at = s.created_at"
            + SHIFT
            + " FROM visit_customer_link l WHERE l.id = s.customer_link_id"
            + " AND l.coordination_id = :id",
        coordinationId,
        days);
    update(
        "UPDATE visit_schedule_item SET created_at = created_at"
            + SHIFT
            + " WHERE coordination_id = :id",
        coordinationId,
        days);
  }

  public void settleRecordedTimes(long coordinationId) {
    jdbc.sql(
            """
            UPDATE visit_schedule_item_result_history h
               SET effective_at = COALESCE(h.actual_visited_at, si.scheduled_end_at + interval '1 hour'),
                   recorded_at = COALESCE(h.actual_visited_at, si.scheduled_end_at) + interval '1 hour'
              FROM visit_schedule_item si
             WHERE si.id = h.schedule_item_id AND si.coordination_id = :id
            """)
        .param("id", coordinationId)
        .update();
    jdbc.sql(
            """
            UPDATE visit_schedule_item
               SET result_recorded_at = COALESCE(actual_visited_at, scheduled_end_at) + interval '1 hour'
             WHERE coordination_id = :id AND result IN ('COMPLETED', 'NO_SHOW')
            """)
        .param("id", coordinationId)
        .update();
    jdbc.sql(
            """
            WITH done AS (
              SELECT max(COALESCE(actual_visited_at, scheduled_end_at)) + interval '1 hour' AS at
                FROM visit_schedule_item
               WHERE coordination_id = :id AND result IN ('COMPLETED', 'NO_SHOW'))
            UPDATE visit_coordination_status_history h
               SET effective_at = done.at, created_at = done.at
              FROM done
             WHERE h.coordination_id = :id AND done.at IS NOT NULL
               AND h.to_status IN ('VISIT_COMPLETED', 'VISIT_INCOMPLETE')
            """)
        .param("id", coordinationId)
        .update();
    jdbc.sql(
            """
            UPDATE visit_coordination vc
               SET updated_at = sub.at
              FROM (SELECT max(effective_at) AS at FROM visit_coordination_status_history
                     WHERE coordination_id = :id) sub
             WHERE vc.id = :id AND sub.at IS NOT NULL
            """)
        .param("id", coordinationId)
        .update();
    jdbc.sql(
            """
            UPDATE task t
               SET status = 'DONE',
                   completed_at = COALESCE(si.actual_visited_at, si.scheduled_end_at) + interval '1 hour',
                   updated_at = COALESCE(si.actual_visited_at, si.scheduled_end_at) + interval '1 hour',
                   version = t.version + 1
              FROM visit_schedule_item si
             WHERE t.source_type = 'VISIT' AND t.source_id = si.id AND si.coordination_id = :id
               AND si.result IN ('COMPLETED', 'NO_SHOW') AND t.status = 'TODO'
            """)
        .param("id", coordinationId)
        .update();
  }

  public void extendCustomerLink(long coordinationId, Instant expiresAt) {
    jdbc.sql(
            "UPDATE visit_customer_link SET expires_at = :at WHERE coordination_id = :id"
                + " AND revoked_at IS NULL AND expires_at < :at")
        .param("at", Timestamp.from(expiresAt))
        .param("id", coordinationId)
        .update();
  }

  private void update(String sql, long coordinationId, int days) {
    jdbc.sql(sql).param("id", coordinationId).param("days", days).update();
  }
}
