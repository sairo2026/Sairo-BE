package com.sairo.be.domain.customer.repository;

import com.sairo.be.global.support.SharedTaskVisibility;
import com.sairo.be.global.security.scope.RecordScopeSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CustomerTimelineRepository {

  public enum Kind {
    CONSULTATION("CONSULTATION"),
    VISIT_STATUS("VISIT"),
    CONTRACT_STATUS("CONTRACT"),
    TASK_CREATED("TASK"),
    TASK_DONE("TASK"),
    ASSIGNMENT("ASSIGNMENT"),
    CUSTOMER_CREATED("CUSTOMER"),
    CUSTOMER_MERGED("CUSTOMER"),
    VISIT_APPOINTMENT("VISIT");

    private final String group;

    Kind(String group) {
      this.group = group;
    }

    public String group() {
      return group;
    }
  }

  public static final int DETAIL_LIMIT = 200;

  public record Cursor(Instant at, int kind, long id) {}

  public record EventRow(
      Kind kind,
      long id,
      Instant at,
      long sourceId,
      String title,
      String detail,
      String fromStatus,
      String toStatus,
      Long actorId,
      Long subjectId,
      String label) {}

  private record Source(
      String id,
      String at,
      String sourceId,
      String title,
      String detail,
      String fromStatus,
      String toStatus,
      String actor,
      String subject,
      String label,
      String from) {

    Source(
        String id,
        String at,
        String sourceId,
        String title,
        String detail,
        String fromStatus,
        String toStatus,
        String actor,
        String subject,
        String from) {
      this(id, at, sourceId, title, detail, fromStatus, toStatus, actor, subject, NO_TEXT, from);
    }
  }

  private static final String NO_TEXT = "NULL::text";
  private static final String NO_ID = "NULL::bigint";

  private final JdbcClient jdbcClient;

  public CustomerTimelineRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<EventRow> events(
      long officeId,
      Collection<Long> customerIds,
      Collection<Kind> kinds,
      Cursor after,
      int limit,
      Long sharedViewer,
      Long visibleTo) {
    Map<String, Object> params = new HashMap<>();
    if (visibleTo != null) {
      RecordScopeSql.bind(params, officeId, visibleTo);
    }
    params.put("office", officeId);
    params.put("ids", customerIds);
    params.put("limit", limit);
    if (sharedViewer != null) {
      params.put("taskViewer", sharedViewer);
    }
    if (after != null) {
      params.put("afterAt", Timestamp.from(after.at()));
      params.put("afterKind", after.kind());
      params.put("afterId", after.id());
    }
    String union =
        kinds.stream()
            .map(kind -> branch(kind, after != null, sharedViewer, visibleTo))
            .collect(Collectors.joining(" UNION ALL "));
    return jdbcClient
        .sql(
            "SELECT e.* FROM ("
                + union
                + ") e ORDER BY e.at DESC, e.kind DESC, e.id DESC LIMIT :limit")
        .params(params)
        .query(
            (rs, rowNum) ->
                new EventRow(
                    Kind.values()[rs.getInt("kind")],
                    rs.getLong("id"),
                    rs.getTimestamp("at").toInstant(),
                    rs.getLong("source_id"),
                    rs.getString("title"),
                    rs.getString("detail"),
                    rs.getString("from_status"),
                    rs.getString("to_status"),
                    rs.getObject("actor", Long.class),
                    rs.getObject("subject", Long.class),
                    rs.getString("label")))
        .list();
  }

  private static String branch(Kind kind, boolean after, Long sharedViewer, Long visibleTo) {
    Source source = source(kind, sharedViewer, visibleTo);
    int code = kind.ordinal();
    return "(SELECT "
        + code
        + " AS kind, "
        + source.id()
        + " AS id, "
        + source.at()
        + " AS at, "
        + source.sourceId()
        + " AS source_id, "
        + source.title()
        + " AS title, "
        + source.detail()
        + " AS detail, "
        + source.fromStatus()
        + " AS from_status, "
        + source.toStatus()
        + " AS to_status, "
        + source.actor()
        + " AS actor, "
        + source.subject()
        + " AS subject, "
        + source.label()
        + " AS label FROM "
        + source.from()
        + (after
            ? " AND "
                + source.at()
                + " <= :afterAt AND ("
                + source.at()
                + ", "
                + code
                + ", "
                + source.id()
                + ") < (:afterAt, :afterKind, :afterId)"
            : "")
        + " ORDER BY 3 DESC, 2 DESC LIMIT :limit)";
  }

  private static Source source(Kind kind, Long sharedViewer, Long visibleTo) {
    return switch (kind) {
      case CONSULTATION ->
          new Source(
              "cc.id",
              "cc.occurred_at",
              "cc.id",
              NO_TEXT,
              "left(cc.content, " + (DETAIL_LIMIT + 1) + ")",
              NO_TEXT,
              "cc.consultation_type::text",
              "cc.author_membership_id",
              NO_ID,
              "cc.contact_method::text",
              "customer_consultation cc WHERE cc.customer_id IN (:ids)");
      case VISIT_STATUS ->
          new Source(
              "h.id",
              "h.effective_at",
              "h.coordination_id",
              NO_TEXT,
              NO_TEXT,
              "h.from_status::text",
              "h.to_status::text",
              "h.actor_membership_id",
              NO_ID,
              "visit_coordination vc JOIN visit_coordination_status_history h ON h.coordination_id"
                  + " = vc.id WHERE vc.customer_id IN (:ids) AND vc.office_id = :office"
                  + visibleVisit(visibleTo)
                  + " AND NOT EXISTS (SELECT 1 FROM visit_coordination_status_history x WHERE"
                  + " x.supersedes_history_id = h.id)");
      case CONTRACT_STATUS ->
          new Source(
              "h.id",
              "h.effective_at",
              "h.contract_id",
              RecordScopeSql.propertyName("p.name::text", "p.id", visibleTo),
              NO_TEXT,
              "h.from_status::text",
              "h.to_status::text",
              "h.changed_by_membership_id",
              NO_ID,
              "contract_status_history h JOIN contract c ON c.id = h.contract_id JOIN property p ON"
                  + " p.id = c.property_id WHERE h.track = 'CONTRACT' AND c.office_id = :office AND"
                  + " c.id IN (SELECT cp.contract_id FROM contract_party cp WHERE cp.customer_id IN"
                  + " (:ids) AND cp.removed_at IS NULL)"
                  + (visibleTo == null ? "" : " AND c.managing_membership_id = :scopeMember")
                  + " AND NOT EXISTS (SELECT 1 FROM"
                  + " contract_status_history x WHERE x.supersedes_history_id = h.id)");
      case TASK_CREATED ->
          task("t.created_at", "t.status <> 'CANCELLED'", sharedViewer, visibleTo);
      case TASK_DONE ->
          task(
              "t.completed_at",
              "t.status = 'DONE' AND t.completed_at IS NOT NULL",
              sharedViewer,
              visibleTo);
      case ASSIGNMENT ->
          new Source(
              "w.id",
              "w.created_at",
              "w.target_id",
              NO_TEXT,
              NO_TEXT,
              NO_TEXT,
              "w.action::text",
              "w.actor_membership_id",
              "w.to_membership_id",
              "work_assignment_event w WHERE w.target_type = 'CUSTOMER' AND w.target_id IN (:ids)"
                  + " AND w.office_id = :office");
      case CUSTOMER_CREATED ->
          new Source(
              "c.id",
              "c.created_at",
              "c.id",
              NO_TEXT,
              NO_TEXT,
              NO_TEXT,
              NO_TEXT,
              NO_ID,
              NO_ID,
              "customer c WHERE c.id IN (:ids) AND c.office_id = :office");
      case CUSTOMER_MERGED ->
          new Source(
              "l.id",
              "l.executed_at",
              "l.merged_customer_id",
              NO_TEXT,
              NO_TEXT,
              NO_TEXT,
              NO_TEXT,
              "l.executed_by_membership_id",
              NO_ID,
              "customer_merge_log l WHERE l.primary_customer_id IN (:ids)");
      case VISIT_APPOINTMENT ->
          new Source(
              "si.id",
              "si.scheduled_start_at",
              "si.coordination_id",
              RecordScopeSql.propertyName("p.name::text", "p.id", visibleTo),
              NO_TEXT,
              NO_TEXT,
              "si.result::text",
              NO_ID,
              NO_ID,
              "visit_coordination vc JOIN visit_schedule_item si ON si.coordination_id = vc.id AND"
                  + " si.office_id = vc.office_id JOIN visit_candidate_property vcp ON vcp.id ="
                  + " si.candidate_property_id AND vcp.coordination_id = vc.id LEFT JOIN property p ON p.id = vcp.property_id AND"
                  + " p.office_id = vc.office_id WHERE vc.customer_id IN (:ids) AND vc.office_id ="
                  + " :office AND si.scheduled_start_at IS NOT NULL AND NOT (si.result ="
                  + " 'CANCELLED' AND EXISTS (SELECT 1 FROM visit_schedule_item n WHERE"
                  + " n.coordination_id = si.coordination_id AND n.candidate_property_id ="
                  + " si.candidate_property_id AND n.id > si.id))"
                  + visibleVisit(visibleTo));
    };
  }

  private static Source task(String at, String condition, Long sharedViewer, Long visibleTo) {
    return new Source(
        "t.id",
        at,
        "t.id",
        "(" + RecordScopeSql.taskTitle(visibleTo) + ")::text",
        NO_TEXT,
        NO_TEXT,
        NO_TEXT,
        NO_ID,
        "t.assignee_membership_id",
        "t.task_kind::text",
        "task t WHERE t.related_customer_id IN (:ids) AND t.office_id = :office AND "
            + condition
            + SharedTaskVisibility.condition(sharedViewer)
            + RecordScopeSql.visibleTask(visibleTo));
  }

  private static String visibleVisit(Long visibleTo) {
    return visibleTo == null ? "" : " AND vc.manager_membership_id = :scopeMember";
  }
}
