package com.sairo.be.domain.task.repository;

import com.sairo.be.global.support.TimeRules;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class HandoverRepository {

  public record ItemRow(long id, String title, long version, long micros) {}

  public record Position(long micros, long id) {}

  public record TargetKey(String type, long id, long eventId) {}

  public record DueDelegation(long id, long officeId) {}

  public record DelegationRow(
      long id,
      long officeId,
      long from,
      String fromRole,
      long to,
      LocalDate returnOn,
      String status,
      int total,
      int remaining,
      int returned,
      Instant nextReturnAt,
      int returnAttempts,
      String stopReason,
      long createdBy,
      Instant createdAt,
      Instant closedAt) {}

  public record EventRow(
      long id, String action, Long from, long to, long actor, Instant createdAt) {}

  private record Source(String columns, String from, String where, String time) {}

  private static final String DELEGATION_COLUMNS =
      "SELECT id, office_id, from_membership_id, from_role, to_membership_id, return_on, status,"
          + " total_count, remaining_count, returned_count, next_return_at, return_attempts,"
          + " stop_reason, created_by_membership_id, created_at, closed_at FROM work_delegation";

  private final JdbcClient jdbcClient;

  public HandoverRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  private static Source source(String type) {
    return switch (type) {
      case "CUSTOMER" ->
          new Source(
              "x.name",
              "customer x",
              "x.managing_membership_id = :member AND x.deleted_at IS NULL AND NOT EXISTS (SELECT"
                  + " 1 FROM customer_merge_log l WHERE l.merged_customer_id = x.id)",
              "x.updated_at");
      case "PROPERTY" ->
          new Source(
              "x.name",
              "property x",
              "x.managing_membership_id = :member AND x.deleted_at IS NULL",
              "x.updated_at");
      case "TASK" ->
          new Source(
              "x.title",
              "task x",
              "x.assignee_membership_id = :member AND x.status = 'TODO' AND x.source_type ="
                  + " 'MANUAL'",
              null);
      case "CONTRACT" ->
          new Source(
              "(SELECT p.name FROM property p WHERE p.id = x.property_id)",
              "contract x",
              "x.managing_membership_id = :member AND x.contract_status IN ('DRAFT', 'SIGNED')",
              null);
      case "VISIT" ->
          new Source(
              "(SELECT c.name FROM customer c WHERE c.id = x.customer_id)",
              "visit_coordination x",
              "x.manager_membership_id = :member AND x.status NOT IN ('VISIT_COMPLETED',"
                  + " 'VISIT_INCOMPLETE', 'CANCELLED')",
              null);
      default -> throw new IllegalArgumentException(type);
    };
  }

  public int count(long officeId, String type, long membershipId, int limit) {
    Source source = source(type);
    return jdbcClient
        .sql(
            "SELECT count(*) FROM (SELECT 1 FROM "
                + source.from()
                + " WHERE x.office_id = :office AND "
                + source.where()
                + " LIMIT :limit) capped")
        .param("office", officeId)
        .param("member", membershipId)
        .param("limit", limit)
        .query(Integer.class)
        .single();
  }

  public List<ItemRow> items(
      long officeId, String type, long membershipId, Position after, int limit) {
    Source source = source(type);
    boolean timed = source.time() != null;
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    params.put("member", membershipId);
    params.put("limit", limit);
    StringBuilder sql =
        new StringBuilder("SELECT x.id, ")
            .append(source.columns())
            .append(" AS title, x.version, ")
            .append(timed ? source.time() : "NULL::timestamptz")
            .append(" AS at FROM ")
            .append(source.from())
            .append(" WHERE x.office_id = :office AND ")
            .append(source.where());
    if (after != null) {
      params.put("id", after.id());
      if (timed) {
        sql.append(" AND (").append(source.time()).append(", x.id) < (:at, :id)");
        params.put("at", Timestamp.from(Instant.EPOCH.plus(after.micros(), ChronoUnit.MICROS)));
      } else {
        sql.append(" AND x.id < :id");
      }
    }
    sql.append(timed ? " ORDER BY " + source.time() + " DESC, x.id DESC" : " ORDER BY x.id DESC")
        .append(" LIMIT :limit");
    return jdbcClient
        .sql(sql.toString())
        .params(params)
        .query(
            (rs, i) -> {
              Timestamp at = rs.getTimestamp("at");
              return new ItemRow(
                  rs.getLong("id"),
                  rs.getString("title"),
                  rs.getLong("version"),
                  at == null ? 0 : ChronoUnit.MICROS.between(Instant.EPOCH, at.toInstant()));
            })
        .list();
  }

  public Map<Long, String> titles(long officeId, String type, List<Long> ids) {
    Source source = source(type);
    boolean archivable = "CUSTOMER".equals(type) || "PROPERTY".equals(type);
    Map<Long, String> titles = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT x.id, "
                + source.columns()
                + " AS title FROM "
                + source.from()
                + " WHERE x.office_id = :office AND x.id IN (:ids)"
                + (archivable ? " AND x.deleted_at IS NULL" : ""))
        .param("office", officeId)
        .param("ids", ids)
        .query((rs, rowNum) -> titles.put(rs.getLong("id"), rs.getString("title")))
        .list();
    return titles;
  }

  public long createDelegation(
      long officeId,
      long from,
      String fromRole,
      long to,
      LocalDate returnOn,
      long actor,
      Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO work_delegation (office_id, from_membership_id, from_role,"
                + " to_membership_id, return_on, next_return_at, created_by_membership_id,"
                + " created_at) VALUES (:office, :from, :fromRole, :to, :returnOn, :returnAt,"
                + " :actor, :now) RETURNING id")
        .param("office", officeId)
        .param("from", from)
        .param("to", to)
        .param("fromRole", fromRole)
        .param("returnOn", Date.valueOf(returnOn))
        .param("returnAt", Timestamp.from(TimeRules.startOfDisplayDay(returnOn)))
        .param("actor", actor)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public void deleteDelegation(long id) {
    jdbcClient.sql("DELETE FROM work_delegation WHERE id = :id").param("id", id).update();
  }

  public Optional<DelegationRow> lockDelegation(long officeId, long id) {
    return jdbcClient
        .sql(DELEGATION_COLUMNS + " WHERE id = :id AND office_id = :office FOR UPDATE")
        .param("id", id)
        .param("office", officeId)
        .query((rs, i) -> delegation(rs))
        .optional();
  }

  public List<DelegationRow> delegations(long officeId, String status, Long beforeId, int limit) {
    return jdbcClient
        .sql(
            DELEGATION_COLUMNS
                + " WHERE office_id = :office AND status = :status"
                + (beforeId == null ? "" : " AND id < :before")
                + " ORDER BY id DESC LIMIT :limit")
        .params(
            beforeId == null
                ? Map.of("office", officeId, "status", status, "limit", limit)
                : Map.of("office", officeId, "status", status, "limit", limit, "before", beforeId))
        .query((rs, i) -> delegation(rs))
        .list();
  }

  private static DelegationRow delegation(java.sql.ResultSet rs) throws java.sql.SQLException {
    Timestamp closed = rs.getTimestamp("closed_at");
    Timestamp next = rs.getTimestamp("next_return_at");
    return new DelegationRow(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getLong("from_membership_id"),
        rs.getString("from_role"),
        rs.getLong("to_membership_id"),
        rs.getDate("return_on").toLocalDate(),
        rs.getString("status"),
        rs.getInt("total_count"),
        rs.getInt("remaining_count"),
        rs.getInt("returned_count"),
        next == null ? null : next.toInstant(),
        rs.getInt("return_attempts"),
        rs.getString("stop_reason"),
        rs.getLong("created_by_membership_id"),
        rs.getTimestamp("created_at").toInstant(),
        closed == null ? null : closed.toInstant());
  }

  public void addDelegationItem(long delegationId, String type, long id, long eventId) {
    int open =
        jdbcClient
            .sql(
                "UPDATE work_delegation_item SET event_id = :event WHERE delegation_id ="
                    + " :delegation AND target_type = :type AND target_id = :id AND closed_at IS"
                    + " NULL")
            .param("event", eventId)
            .param("delegation", delegationId)
            .param("type", type)
            .param("id", id)
            .update();
    if (open > 0) {
      return;
    }
    jdbcClient
        .sql(
            "WITH added AS (INSERT INTO work_delegation_item (delegation_id, target_type,"
                + " target_id, event_id) VALUES (:delegation, :type, :id, :event) ON CONFLICT"
                + " (delegation_id, target_type, target_id) DO UPDATE SET closed_at = NULL,"
                + " event_id"
                + " = excluded.event_id RETURNING (xmax = 0) AS created)"
                + " UPDATE work_delegation d SET total_count = d.total_count + (SELECT count(*)"
                + " FROM added WHERE created), remaining_count = d.remaining_count + (SELECT"
                + " count(*) FROM added) WHERE d.id = :delegation")
        .param("delegation", delegationId)
        .param("type", type)
        .param("id", id)
        .param("event", eventId)
        .update();
  }

  public List<TargetKey> openDelegationItems(
      long delegationId, Collection<String> types, int limit) {
    return jdbcClient
        .sql(
            "SELECT target_type, target_id, event_id FROM work_delegation_item WHERE"
                + " delegation_id ="
                + " :delegation AND closed_at IS NULL AND target_type IN (:types) ORDER BY"
                + " target_type, target_id LIMIT :limit")
        .param("delegation", delegationId)
        .param("types", types)
        .param("limit", limit)
        .query((rs, i) -> new TargetKey(rs.getString(1), rs.getLong(2), rs.getLong(3)))
        .list();
  }

  public void closeDelegationItems(long delegationId, List<TargetKey> items, Instant now) {
    Map<String, List<Long>> byType = new HashMap<>();
    items.forEach(
        item -> byType.computeIfAbsent(item.type(), key -> new ArrayList<>()).add(item.id()));
    byType.forEach(
        (type, ids) ->
            jdbcClient
                .sql(
                    "UPDATE work_delegation_item SET closed_at = :now WHERE delegation_id ="
                        + " :delegation AND target_type = :type AND target_id IN (:ids)")
                .param("now", Timestamp.from(now))
                .param("delegation", delegationId)
                .param("type", type)
                .param("ids", ids)
                .update());
  }

  public int recordReturned(long delegationId, int returned, Instant now) {
    return jdbcClient
        .sql(
            "WITH left_items AS (SELECT count(*)::int AS n FROM work_delegation_item WHERE"
                + " delegation_id = :id AND closed_at IS NULL) UPDATE work_delegation d SET"
                + " remaining_count = l.n, returned_count = :returned, return_attempts = 0, status"
                + " = CASE WHEN l.n = 0 THEN 'RETURNED' ELSE d.status END, closed_at = CASE WHEN"
                + " l.n = 0 THEN CAST(:now AS timestamptz) END, next_return_at = CASE WHEN l.n > 0"
                + " THEN d.next_return_at END, stop_reason = CASE WHEN l.n > 0 THEN d.stop_reason"
                + " END FROM left_items l WHERE d.id = :id RETURNING d.remaining_count")
        .param("returned", returned)
        .param("now", Timestamp.from(now))
        .param("id", delegationId)
        .query(Integer.class)
        .single();
  }

  public List<DueDelegation> dueDelegations(Instant now, int limit) {
    return jdbcClient
        .sql(
            "SELECT id, office_id FROM work_delegation WHERE next_return_at <= :now ORDER BY"
                + " next_return_at, id LIMIT :limit")
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .query((rs, i) -> new DueDelegation(rs.getLong(1), rs.getLong(2)))
        .list();
  }

  public List<String> openDelegationKinds(long delegationId) {
    return jdbcClient
        .sql(
            "SELECT DISTINCT target_type FROM work_delegation_item WHERE delegation_id ="
                + " :delegation AND closed_at IS NULL")
        .param("delegation", delegationId)
        .query(String.class)
        .list();
  }

  public void postponeReturn(long delegationId, Instant next, int attempts) {
    jdbcClient
        .sql(
            "UPDATE work_delegation SET next_return_at = :next, return_attempts = :attempts WHERE"
                + " id = :id")
        .param("next", Timestamp.from(next))
        .param("attempts", attempts)
        .param("id", delegationId)
        .update();
  }

  public void stopReturn(long delegationId, String reason) {
    jdbcClient
        .sql(
            "UPDATE work_delegation SET next_return_at = NULL, stop_reason = :reason WHERE id ="
                + " :id")
        .param("reason", reason)
        .param("id", delegationId)
        .update();
  }

  public void changeReturnOn(long delegationId, LocalDate returnOn) {
    jdbcClient
        .sql(
            "UPDATE work_delegation SET return_on = :returnOn, next_return_at = :returnAt,"
                + " stop_reason = NULL, return_attempts = 0 WHERE id = :id")
        .param("returnOn", Date.valueOf(returnOn))
        .param("returnAt", Timestamp.from(TimeRules.startOfDisplayDay(returnOn)))
        .param("id", delegationId)
        .update();
  }

  public void cancelDelegation(long delegationId, Instant now) {
    jdbcClient
        .sql(
            "WITH closed AS (UPDATE work_delegation_item SET closed_at = :now WHERE delegation_id ="
                + " :id AND closed_at IS NULL) UPDATE work_delegation SET status = 'CANCELLED',"
                + " remaining_count = 0, next_return_at = NULL, stop_reason = NULL, closed_at ="
                + " :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", delegationId)
        .update();
  }

  public void closeMovedItems(DelegationRow row, Instant now) {
    for (String type : openDelegationKinds(row.id())) {
      Source source = source(type);
      jdbcClient
          .sql(
              "UPDATE work_delegation_item i SET closed_at = :now WHERE i.delegation_id ="
                  + " :delegation AND i.target_type = :type AND i.closed_at IS NULL AND NOT EXISTS"
                  + " (SELECT 1 FROM "
                  + source.from()
                  + " WHERE x.id = i.target_id AND x.office_id = :office AND "
                  + source.where()
                  + " AND i.event_id = (SELECT max(e.id) FROM work_assignment_event e WHERE"
                  + " e.office_id = :office AND e.target_type = :type AND e.target_id ="
                  + " i.target_id AND e.action IN "
                  + WorkAssignmentEvents.ASSIGNMENT_ACTIONS
                  + "))")
          .param("now", Timestamp.from(now))
          .param("delegation", row.id())
          .param("type", type)
          .param("office", row.officeId())
          .param("member", row.to())
          .update();
    }
  }

  public List<EventRow> history(
      long officeId, String type, long targetId, Long beforeId, int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    params.put("type", type);
    params.put("target", targetId);
    params.put("limit", limit);
    if (beforeId != null) {
      params.put("before", beforeId);
    }
    return jdbcClient
        .sql(
            "SELECT id, action, from_membership_id, to_membership_id, actor_membership_id,"
                + " created_at FROM work_assignment_event WHERE office_id = :office AND target_type"
                + " = :type AND target_id = :target"
                + (beforeId == null ? "" : " AND id < :before")
                + " ORDER BY id DESC LIMIT :limit")
        .params(params)
        .query(
            (rs, i) ->
                new EventRow(
                    rs.getLong("id"),
                    rs.getString("action"),
                    rs.getObject("from_membership_id", Long.class),
                    rs.getLong("to_membership_id"),
                    rs.getLong("actor_membership_id"),
                    rs.getTimestamp("created_at").toInstant()))
        .list();
  }
}
