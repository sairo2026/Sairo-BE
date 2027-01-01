package com.sairo.be.domain.task.repository;

import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class OpenTaskRepository {

  public record State(long openedBy, Long claimedBy) {}

  public record Row(
      long id,
      String title,
      LocalDate dueDate,
      LocalTime dueTime,
      Long customerId,
      String customerName,
      Long propertyId,
      String propertyName,
      long openedBy,
      Instant openedAt,
      long version) {}

  private final JdbcClient jdbcClient;

  public OpenTaskRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<State> find(long officeId, long taskId) {
    return jdbcClient
        .sql(
            "SELECT opened_by_membership_id, claimed_by_membership_id FROM open_task WHERE task_id"
                + " = :task AND office_id = :office")
        .param("task", taskId)
        .param("office", officeId)
        .query((rs, i) -> new State(rs.getLong(1), rs.getObject(2, Long.class)))
        .optional();
  }

  public List<Row> waiting(long officeId, Long beforeId, int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    params.put("limit", limit);
    if (beforeId != null) {
      params.put("before", beforeId);
    }
    return jdbcClient
        .sql(
            "SELECT t.id, t.title, t.due_date, t.due_time, t.related_customer_id, c.name AS"
                + " customer_name, t.related_property_id, p.name AS property_name,"
                + " o.opened_by_membership_id, o.opened_at, t.version FROM open_task o JOIN task t"
                + " ON t.id = o.task_id AND t.office_id = o.office_id AND t.status = 'TODO' AND"
                + " t.assignee_membership_id = o.opened_by_membership_id LEFT JOIN customer c ON"
                + " c.id = t.related_customer_id AND c.office_id = o.office_id LEFT JOIN property p"
                + " ON p.id = t.related_property_id AND p.office_id = o.office_id WHERE o.office_id"
                + " = :office AND o.claimed_by_membership_id IS NULL AND NOT EXISTS (SELECT 1 FROM"
                + " work_share s WHERE s.office_id = o.office_id AND s.target_type = 'TASK' AND"
                + " s.target_id = o.task_id)"
                + (beforeId == null ? "" : " AND o.task_id < :before")
                + " ORDER BY o.task_id DESC LIMIT :limit")
        .params(params)
        .query(
            (rs, i) -> {
              Time time = rs.getTime("due_time");
              return new Row(
                  rs.getLong("id"),
                  rs.getString("title"),
                  rs.getDate("due_date").toLocalDate(),
                  time == null ? null : time.toLocalTime(),
                  rs.getObject("related_customer_id", Long.class),
                  rs.getString("customer_name"),
                  rs.getObject("related_property_id", Long.class),
                  rs.getString("property_name"),
                  rs.getLong("opened_by_membership_id"),
                  rs.getTimestamp("opened_at").toInstant(),
                  rs.getLong("version"));
            })
        .list();
  }

  public void open(long officeId, long taskId, long openedBy, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO open_task (task_id, office_id, opened_by_membership_id, opened_at) VALUES"
                + " (:task, :office, :by, :now) ON CONFLICT (task_id) DO UPDATE SET"
                + " opened_by_membership_id = excluded.opened_by_membership_id, opened_at ="
                + " excluded.opened_at, claimed_by_membership_id = NULL, claimed_at = NULL")
        .param("task", taskId)
        .param("office", officeId)
        .param("by", openedBy)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void claim(long taskId, long membershipId, Instant now) {
    jdbcClient
        .sql(
            "UPDATE open_task SET claimed_by_membership_id = :member, claimed_at = :now WHERE"
                + " task_id = :task")
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .param("task", taskId)
        .update();
  }

  public void close(long taskId) {
    jdbcClient.sql("DELETE FROM open_task WHERE task_id = :task").param("task", taskId).update();
  }
}
