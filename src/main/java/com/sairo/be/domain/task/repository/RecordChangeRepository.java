package com.sairo.be.domain.task.repository;

import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class RecordChangeRepository {

  public record ChangeRow(long id, List<String> fields, long actor, Instant at) {}

  private final JdbcClient jdbcClient;

  public RecordChangeRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean exists(long officeId, String type, long targetId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM "
                + WorkAssignmentEvents.targetTable(type)
                + " WHERE id = :id AND office_id = :office)")
        .param("id", targetId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public List<ChangeRow> changes(
      long officeId, String type, Collection<Long> targetIds, Long beforeId, int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    params.put("type", type);
    params.put("targets", targetIds);
    params.put("limit", limit);
    if (beforeId != null) {
      params.put("before", beforeId);
    }
    return jdbcClient
        .sql(
            "SELECT id, array_to_string(changed_fields, ',') AS fields, actor_membership_id,"
                + " changed_at FROM record_change_event WHERE office_id = :office AND target_type"
                + " = :type AND target_id IN (:targets)"
                + (beforeId == null ? "" : " AND id < :before")
                + " ORDER BY id DESC LIMIT :limit")
        .params(params)
        .query(
            (rs, i) ->
                new ChangeRow(
                    rs.getLong("id"),
                    List.of(rs.getString("fields").split(",")),
                    rs.getLong("actor_membership_id"),
                    rs.getTimestamp("changed_at").toInstant()))
        .list();
  }
}
