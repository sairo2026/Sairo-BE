package com.sairo.be.domain.home.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class HomeOverviewRepository {

  public enum Section {
    PROBLEM,
    TODAY,
    UPCOMING,
    OVERDUE,
    WAITING,
    RECENT,
    RECONTACT,
    HIGH
  }

  public record Limits(int today, int waiting, int recent, int priority) {}

  public record Row(
      Section section,
      String kind,
      long id,
      Long parentId,
      LocalDate date,
      Instant at,
      String title,
      String subtitle,
      String status,
      String reason,
      Long memberId,
      String sourceType,
      Long sourceId,
      Integer importance) {}

  private static final String VISIT_FROM =
      " FROM visit_coordination vc LEFT JOIN customer c ON c.id = vc.customer_id AND c.office_id ="
          + " vc.office_id";
  private static final String NO_SOURCE =
      ", NULL::text AS source_type, NULL::bigint AS source_id, NULL::smallint AS importance";
  private static final String NO_DAY = "NULL::date";
  private static final String UNLINKED_CUSTOMER = "고객 미지정";

  private final JdbcClient jdbcClient;

  public HomeOverviewRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<Row> rows(
      long officeId,
      long membershipId,
      Long assignee,
      boolean deputy,
      Long sharedViewer,
      LocalDate today,
      Instant from,
      Instant to,
      Instant now,
      Limits limits) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    params.put("me", membershipId);
    params.put("today", today);
    params.put("start", Timestamp.from(from));
    params.put("end", Timestamp.from(to));
    params.put("now", Timestamp.from(now));
    params.put("limit", limits.today());
    params.put("waitingLimit", limits.waiting());
    params.put("recentLimit", limits.recent());
    params.put("priorityLimit", limits.priority());
    if (assignee != null) {
      params.put("assignee", assignee);
    }
    if (sharedViewer != null) {
      params.put("taskViewer", sharedViewer);
    }
    String customer = "coalesce(c.name, '" + UNLINKED_CUSTOMER + "')";
    String manager = assignee == null ? "" : " AND vc.manager_membership_id = :assignee";
    String taskScope =
        (assignee == null ? "" : " AND t.assignee_membership_id = :assignee")
            + (deputy
                ? " AND t.source_type NOT IN ('CONTRACT_BALANCE','CONTRACT_MATURITY',"
                    + "'CONTRACT_INTERIM','CONTRACT_MOVE_IN')"
                : "")
            + SharedTaskScope.condition(sharedViewer);
    String title = "t.title";
    String source = deputy ? ownVisit("si.id") : "t.source_id";
    String visit =
        deputy
            ? ownVisit("si.coordination_id")
            : "(SELECT si.coordination_id FROM visit_schedule_item si WHERE t.source_type = 'VISIT'"
                + " AND si.id = t.source_id AND si.office_id = t.office_id)";
    String property = "coalesce(p.name, '방문')";
    String union =
        String.join(
            " UNION ALL ",
            coordination("PROBLEM", "RESCHEDULE_REQUIRED", "VISIT_PROBLEM", manager, customer),
            visits("TODAY", ":start", manager, customer, property, ":limit"),
            visits("UPCOMING", ":now", manager, customer, property, ":priorityLimit"),
            tasks("TODAY", "= :today", "DUE_TODAY", title, taskScope, source, visit),
            tasks("OVERDUE", "< :today", "OVERDUE", title, taskScope, source, visit),
            coordination("WAITING", "TIME_COLLECTING", "CUSTOMER_TIME", manager, customer),
            coordination(
                "WAITING", "FINAL_CONFIRMATION_REQUIRED", "VISIT_CONFIRM", manager, customer),
            requests(manager, customer),
            recent(deputy),
            dueTasks(
                "RECONTACT",
                "t.task_kind = 'RECONTACT'",
                title,
                deputy ? "NULL" : customerOf(customer),
                taskScope,
                source,
                visit,
                ":limit"),
            dueTasks(
                "HIGH",
                "t.importance = 1",
                title,
                "NULL",
                taskScope,
                source,
                visit,
                ":priorityLimit"));
    return jdbcClient
        .sql(union)
        .params(params)
        .query(
            (rs, rowNum) ->
                new Row(
                    Section.valueOf(rs.getString("section")),
                    rs.getString("kind"),
                    rs.getLong("id"),
                    rs.getObject("parent_id", Long.class),
                    rs.getObject("day", LocalDate.class),
                    TaskRepository.instant(rs, "at"),
                    rs.getString("title"),
                    rs.getString("subtitle"),
                    rs.getString("status"),
                    rs.getString("reason"),
                    rs.getObject("member", Long.class),
                    rs.getString("source_type"),
                    rs.getObject("source_id", Long.class),
                    rs.getObject("importance", Integer.class)))
        .list();
  }

  public Map<Long, Instant> customerLinkExpiries(List<Long> coordinationIds) {
    Map<Long, Instant> expiries = new HashMap<>();
    if (!coordinationIds.isEmpty()) {
      jdbcClient
          .sql(
              "SELECT coordination_id, expires_at FROM visit_customer_link WHERE coordination_id IN"
                  + " (:ids) AND revoked_at IS NULL")
          .param("ids", coordinationIds)
          .query(
              rs -> {
                expiries.put(
                    rs.getLong("coordination_id"), rs.getTimestamp("expires_at").toInstant());
              });
    }
    return expiries;
  }

  private static String head(
      String section,
      String kind,
      String id,
      String parent,
      String day,
      String at,
      String title,
      String subtitle,
      String status,
      String reason,
      String member) {
    return "(SELECT '"
        + section
        + "' AS section, "
        + kind
        + " AS kind, "
        + id
        + " AS id, "
        + parent
        + " AS parent_id, "
        + day
        + " AS day, "
        + at
        + " AS at, "
        + title
        + "::text AS title, "
        + subtitle
        + "::text AS subtitle, "
        + status
        + "::text AS status, "
        + reason
        + "::text AS reason, "
        + member
        + " AS member";
  }

  private static String coordination(
      String section, String status, String reason, String managerClause, String customerName) {
    return head(
            section,
            "'COORDINATION'",
            "vc.id",
            "NULL::bigint",
            NO_DAY,
            "vc.created_at",
            customerName,
            "NULL",
            "vc.status",
            "'" + reason + "'",
            "vc.manager_membership_id")
        + NO_SOURCE
        + VISIT_FROM
        + " WHERE vc.office_id = :office AND vc.status = '"
        + status
        + "'"
        + managerClause
        + " ORDER BY vc.created_at, vc.id LIMIT :waitingLimit)";
  }

  private static String visits(
      String section,
      String from,
      String managerClause,
      String customerName,
      String propertyName,
      String limit) {
    return head(
            section,
            "'VISIT'",
            "si.id",
            "si.coordination_id",
            ":today::date",
            "si.scheduled_start_at",
            propertyName,
            customerName,
            "si.result",
            "'VISIT_TODAY'",
            "vc.manager_membership_id")
        + NO_SOURCE
        + " FROM visit_schedule_item si JOIN visit_coordination vc ON vc.id = si.coordination_id"
        + " AND vc.office_id = si.office_id LEFT JOIN customer c ON c.id = vc.customer_id AND"
        + " c.office_id = si.office_id JOIN visit_candidate_property vcp ON vcp.id ="
        + " si.candidate_property_id AND vcp.coordination_id = vc.id LEFT JOIN property p ON"
        + " p.id = vcp.property_id AND"
        + " p.office_id = si.office_id WHERE si.office_id = :office AND si.result = 'SCHEDULED'"
        + " AND vc.status <> 'CANCELLED' AND si.scheduled_start_at >= "
        + from
        + " AND si.scheduled_start_at < :end"
        + managerClause
        + " ORDER BY si.scheduled_start_at, si.id LIMIT "
        + limit
        + ")";
  }

  private static String ownVisit(String column) {
    return "(SELECT "
        + column
        + " FROM visit_schedule_item si JOIN visit_coordination sv ON sv.id = si.coordination_id"
        + " WHERE t.source_type = 'VISIT' AND si.id = t.source_id AND si.office_id = t.office_id"
        + " AND sv.manager_membership_id = :me)";
  }

  private static String tasks(
      String section,
      String due,
      String reason,
      String title,
      String scope,
      String source,
      String visit) {
    return head(
            section,
            "'TASK'",
            "t.id",
            visit,
            "t.due_date",
            "(t.due_date + t.due_time) AT TIME ZONE 'Asia/Seoul'",
            title,
            "NULL",
            "t.status",
            "'" + reason + "'",
            "t.assignee_membership_id")
        + ", t.source_type::text AS source_type, "
        + source
        + " AS source_id, (SELECT i.importance FROM task i WHERE i.id = t.id) AS importance FROM"
        + " task t WHERE t.office_id = :office AND t.status = 'TODO' AND t.due_date "
        + due
        + scope
        + " ORDER BY t.due_date, t.due_time NULLS FIRST, t.id LIMIT :limit)";
  }

  private static String customerOf(String customerName) {
    return "(SELECT "
        + customerName
        + " FROM customer c WHERE c.id = t.related_customer_id AND c.office_id = t.office_id)";
  }

  private static String dueTasks(
      String section,
      String condition,
      String title,
      String subtitle,
      String scope,
      String source,
      String visit,
      String limit) {
    return head(
            section,
            "'TASK'",
            "t.id",
            visit,
            "t.due_date",
            "(t.due_date + t.due_time) AT TIME ZONE 'Asia/Seoul'",
            title,
            subtitle,
            "t.status",
            "(CASE WHEN t.due_date < :today THEN 'OVERDUE' ELSE 'DUE_TODAY' END)",
            "t.assignee_membership_id")
        + ", t.source_type::text AS source_type, "
        + source
        + " AS source_id, t.importance FROM task t WHERE t.office_id = :office AND t.status ="
        + " 'TODO' AND "
        + condition
        + " AND t.due_date <= :today"
        + scope
        + " ORDER BY t.due_date, t.due_time NULLS FIRST, t.id LIMIT "
        + limit
        + ")";
  }

  private static String requests(String managerClause, String customerName) {
    return head(
            "WAITING",
            "'VISIT_REQUEST'",
            "r.id",
            "r.coordination_id",
            NO_DAY,
            "r.submitted_at",
            customerName,
            "NULL",
            "r.status",
            "'APPROVER_ANSWER'",
            "vc.manager_membership_id")
        + NO_SOURCE
        + VISIT_FROM
        + " JOIN visit_request r ON r.coordination_id = vc.id AND r.applicant_office_id ="
        + " vc.office_id WHERE r.applicant_office_id = :office AND r.status = 'PENDING' AND"
        + " vc.status NOT IN ('VISIT_COMPLETED','VISIT_INCOMPLETE','CANCELLED')"
        + managerClause
        + " ORDER BY r.submitted_at, r.id LIMIT :waitingLimit)";
  }

  private static String recent(boolean deputy) {
    String visit =
        "CASE WHEN rv.id IS NOT NULL THEN coalesce(vcu.name, '" + UNLINKED_CUSTOMER + "') END";
    String title =
        deputy
            ? visit
            : "CASE x.target_type WHEN 'CUSTOMER' THEN cu.name WHEN 'PROPERTY' THEN pr.name WHEN"
                + " 'CONTRACT' THEN cp.name ELSE "
                + visit
                + " END";
    String staffJoins =
        deputy
            ? ""
            : " LEFT JOIN customer cu ON x.target_type = 'CUSTOMER' AND cu.id = x.target_id AND"
                + " cu.office_id = x.office_id AND cu.deleted_at IS NULL AND NOT EXISTS (SELECT 1"
                + " FROM customer_merge_log l WHERE l.merged_customer_id = cu.id) LEFT JOIN"
                + " property pr ON"
                + " x.target_type = 'PROPERTY' AND pr.id = x.target_id AND pr.office_id ="
                + " x.office_id AND pr.deleted_at IS NULL LEFT JOIN contract co ON x.target_type ="
                + " 'CONTRACT' AND co.id = x.target_id AND co.office_id = x.office_id LEFT JOIN"
                + " property cp ON cp.id = co.property_id";
    return "(SELECT 'RECENT' AS section, y.* FROM ("
        + "SELECT CASE x.target_type WHEN 'VISIT' THEN 'COORDINATION' ELSE x.target_type END AS"
        + " kind, x.target_id AS id, NULL::bigint AS parent_id, NULL::date AS day, x.viewed_at AS"
        + " at, ("
        + title
        + ")::text AS title, NULL::text AS subtitle, NULL::text AS status, NULL::text AS reason,"
        + " NULL::bigint AS member"
        + NO_SOURCE
        + " FROM recent_record x"
        + staffJoins
        + " LEFT JOIN visit_coordination rv ON x.target_type = 'VISIT' AND rv.id = x.target_id AND"
        + " rv.office_id = x.office_id"
        + (deputy ? " AND rv.manager_membership_id = :me" : "")
        + " LEFT JOIN customer vcu ON vcu.id = rv.customer_id AND vcu.office_id = rv.office_id"
        + " WHERE x.membership_id = :me AND x.office_id = :office) y WHERE y.title IS NOT NULL"
        + " ORDER BY y.at DESC, y.id DESC LIMIT :recentLimit)";
  }

  public boolean lockTarget(long officeId, String targetType, long targetId, Long manager) {
    boolean customer = "CUSTOMER".equals(targetType);
    String sql =
        switch (targetType) {
          case "CUSTOMER" -> "SELECT 1 FROM customer WHERE id = :id AND office_id = :office";
          case "PROPERTY" -> "SELECT 1 FROM property WHERE id = :id AND office_id = :office";
          case "CONTRACT" -> "SELECT 1 FROM contract WHERE id = :id AND office_id = :office";
          default ->
              "SELECT 1 FROM visit_coordination WHERE id = :id AND office_id = :office"
                  + (manager == null ? "" : " AND manager_membership_id = :manager");
        };
    Map<String, Object> params = new HashMap<>();
    params.put("id", targetId);
    params.put("office", officeId);
    if (manager != null) {
      params.put("manager", manager);
    }
    boolean found =
        jdbcClient
            .sql(sql + (customer ? " FOR SHARE" : " FOR KEY SHARE"))
            .params(params)
            .query(Integer.class)
            .optional()
            .isPresent();
    return found && !(customer && merged(targetId));
  }

  private boolean merged(long customerId) {
    return jdbcClient
        .sql("SELECT EXISTS (SELECT 1 FROM customer_merge_log WHERE merged_customer_id = :id)")
        .param("id", customerId)
        .query(Boolean.class)
        .single();
  }

  public void opened(
      long officeId, long membershipId, String targetType, long targetId, Instant now, int keep) {
    jdbcClient
        .sql(
            "INSERT INTO recent_record (membership_id, office_id, target_type, target_id,"
                + " viewed_at) VALUES (:member, :office, :type, :id, :now) ON CONFLICT"
                + " (membership_id, target_type, target_id) DO UPDATE SET viewed_at ="
                + " greatest(recent_record.viewed_at, EXCLUDED.viewed_at)")
        .param("member", membershipId)
        .param("office", officeId)
        .param("type", targetType)
        .param("id", targetId)
        .param("now", Timestamp.from(now))
        .update();
    jdbcClient
        .sql(
            "DELETE FROM recent_record WHERE membership_id = :member AND (target_type, target_id) IN"
                + " (SELECT target_type, target_id FROM recent_record WHERE membership_id = :member"
                + " ORDER BY viewed_at DESC, target_type, target_id OFFSET :keep)")
        .param("member", membershipId)
        .param("keep", keep)
        .update();
  }
}
