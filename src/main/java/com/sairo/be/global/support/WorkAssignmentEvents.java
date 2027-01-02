package com.sairo.be.global.support;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class WorkAssignmentEvents {

  public static final String ASSIGNMENT_ACTIONS = "('ASSIGN','HANDOVER','RECALL','CLAIM')";

  public static final String OPEN_TASK_CURRENT =
      "t.assignee_membership_id = COALESCE(o.claimed_by_membership_id, o.opened_by_membership_id)"
          + " AND o.last_event_id = COALESCE((SELECT max(e.id) FROM work_assignment_event e WHERE"
          + " e.office_id = o.office_id AND e.target_type = 'TASK' AND e.target_id = o.task_id), 0)";

  public record Attribution(
      String action,
      Long fromMembershipId,
      Long toMembershipId,
      Long originMembershipId,
      Long actorMembershipId,
      Instant createdAt) {}

  private final JdbcClient jdbcClient;

  public WorkAssignmentEvents(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public static String targetTable(String targetType) {
    return switch (targetType) {
      case "CUSTOMER" -> "customer";
      case "PROPERTY" -> "property";
      case "TASK" -> "task";
      case "CONTRACT" -> "contract";
      case "VISIT" -> "visit_coordination";
      default -> throw new IllegalArgumentException(targetType);
    };
  }

  public Optional<Attribution> current(
      Long officeId, String targetType, long targetId, Long assignee) {
    if (assignee == null) {
      return Optional.empty();
    }
    return jdbcClient
        .sql(
            "SELECT action, from_membership_id, to_membership_id, origin_membership_id,"
                + " actor_membership_id, created_at FROM work_assignment_event WHERE office_id ="
                + " :office AND target_type = :type AND target_id = :id AND action IN "
                + ASSIGNMENT_ACTIONS
                + " ORDER BY id DESC LIMIT 1")
        .param("office", officeId)
        .param("type", targetType)
        .param("id", targetId)
        .query(
            (rs, rowNum) ->
                new Attribution(
                    rs.getString("action"),
                    rs.getObject("from_membership_id", Long.class),
                    rs.getObject("to_membership_id", Long.class),
                    rs.getObject("origin_membership_id", Long.class),
                    rs.getObject("actor_membership_id", Long.class),
                    rs.getTimestamp("created_at").toInstant()))
        .optional()
        .filter(found -> assignee.equals(found.toMembershipId()));
  }

  public boolean isLatest(Long officeId, String targetType, long targetId, long eventId) {
    return jdbcClient
        .sql(
            "SELECT id FROM work_assignment_event WHERE office_id = :office AND target_type = :type"
                + " AND target_id = :id AND action IN "
                + ASSIGNMENT_ACTIONS
                + " ORDER BY id DESC LIMIT 1")
        .param("office", officeId)
        .param("type", targetType)
        .param("id", targetId)
        .query(Long.class)
        .optional()
        .filter(latest -> latest == eventId)
        .isPresent();
  }

  public long latestId(Long officeId, String targetType, long targetId) {
    return jdbcClient
        .sql(
            "SELECT COALESCE(max(id), 0) FROM work_assignment_event WHERE office_id = :office AND"
                + " target_type = :type AND target_id = :id")
        .param("office", officeId)
        .param("type", targetType)
        .param("id", targetId)
        .query(Long.class)
        .single();
  }

  public long recordAssignment(
      Long officeId,
      String targetType,
      long targetId,
      String action,
      Long from,
      Long to,
      Long actor,
      Instant now) {
    Long origin =
        current(officeId, targetType, targetId, from)
            .map(Attribution::originMembershipId)
            .orElse(from);
    return insert(officeId, targetType, targetId, action, from, to, origin, actor, now);
  }

  public void recordShare(
      Long officeId,
      String targetType,
      long targetId,
      String action,
      Long member,
      Long actor,
      Instant now) {
    insert(officeId, targetType, targetId, action, null, member, null, actor, now);
  }

  private long insert(
      Long officeId,
      String targetType,
      long targetId,
      String action,
      Long from,
      Long to,
      Long origin,
      Long actor,
      Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO work_assignment_event (office_id, target_type, target_id, action,"
                + " from_membership_id, to_membership_id, origin_membership_id,"
                + " actor_membership_id, created_at) SELECT :office, :type, :id, :action,"
                + " :from, :to, :origin, :actor, :now WHERE EXISTS (SELECT 1 FROM "
                + targetTable(targetType)
                + " WHERE id = :id AND office_id = :office) RETURNING id")
        .param("office", officeId)
        .param("type", targetType)
        .param("id", targetId)
        .param("action", action)
        .param("from", from)
        .param("to", to)
        .param("origin", origin)
        .param("actor", actor)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .optional()
        .orElseThrow(() -> new IllegalStateException("배정 이력의 대상이 현재 사무소에 없습니다."));
  }
}
