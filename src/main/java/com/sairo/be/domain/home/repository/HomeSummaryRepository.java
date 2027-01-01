package com.sairo.be.domain.home.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 홈 대시보드 집계를 JDBC로 읽는다. manager가 있으면 중개보조원 범위(본인이 담당인 조율·업무)로 좁힌다. 계약 표는 읽기만 하며 계약 지표의 생성 규칙은 계약
 * 단계가 맡는다.
 */
@Profile("!migrate")
@Repository
public class HomeSummaryRepository {

  public record VisitRow(
      Long itemId,
      Long coordinationId,
      Instant startAt,
      String propertyAddress,
      String propertyName,
      String customerName) {}

  public record FollowupRow(Long id, Long contractId, LocalDate dueDate) {}

  public record OpenTaskRow(
      Long id,
      String title,
      LocalDate dueDate,
      String status,
      Long assigneeId,
      String assigneeName,
      String sourceType,
      Long sourceId) {}

  public record DayCount(LocalDate date, long visitCount, long taskCount) {}

  public record CalendarVisitRow(
      Long itemId,
      Long coordinationId,
      Instant startAt,
      Instant endAt,
      String propertyName,
      String status) {}

  public record CalendarTaskRow(
      Long id,
      String title,
      LocalDate dueDate,
      LocalTime dueTime,
      String sourceType,
      Long sourceId) {}

  private final JdbcClient jdbcClient;

  public HomeSummaryRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<VisitRow> scheduledVisits(Long officeId, Long manager, Instant from, Instant to) {
    return scheduledVisits(officeId, manager, from, to, null);
  }

  public List<VisitRow> scheduledVisits(
      Long officeId, Long manager, Instant from, Instant to, Integer limit) {
    return visits(
            """
            SELECT v.id, v.coordination_id, v.scheduled_start_at, p.address,
                   p.name AS property_name, c.name AS customer_name
            FROM (%s) v
            LEFT JOIN property p ON p.id = v.property_id AND p.office_id = v.office_id
            JOIN customer c ON c.id = v.customer_id AND c.office_id = v.office_id
            ORDER BY v.scheduled_start_at, v.id
            """,
            " AND si.result = 'SCHEDULED' AND vc.status <> 'CANCELLED'"
                + " AND vc.customer_id IS NOT NULL",
            officeId,
            manager,
            from,
            to,
            limit,
            0)
        .query(
            (rs, rowNum) ->
                new VisitRow(
                    rs.getLong("id"),
                    rs.getLong("coordination_id"),
                    TaskRepository.instant(rs, "scheduled_start_at"),
                    rs.getString("address"),
                    rs.getString("property_name"),
                    rs.getString("customer_name")))
        .list();
  }

  private JdbcClient.StatementSpec visits(
      String labeled,
      String condition,
      Long officeId,
      Long manager,
      Instant from,
      Instant to,
      Integer limit,
      int offset) {
    Map<String, Object> params = scope(officeId, manager);
    params.put("from", Timestamp.from(from));
    params.put("to", Timestamp.from(to));
    String page = "";
    if (limit != null) {
      page = " ORDER BY si.scheduled_start_at, si.id LIMIT :limit OFFSET :offset";
      params.put("limit", limit);
      params.put("offset", offset);
    }
    String chosen =
        """
        SELECT si.id, si.office_id, si.coordination_id, si.scheduled_start_at, si.scheduled_end_at,
               si.result, vcp.property_id, vc.customer_id
        FROM visit_schedule_item si
        JOIN visit_coordination vc ON vc.id = si.coordination_id AND vc.office_id = si.office_id
        JOIN visit_candidate_property vcp ON vcp.id = si.candidate_property_id
             AND vcp.coordination_id = vc.id
        WHERE si.office_id = :office
          AND si.scheduled_start_at >= :from AND si.scheduled_start_at < :to
        """
            + condition
            + managerClause(manager)
            + page;
    return jdbcClient.sql(labeled.formatted(chosen)).params(params);
  }

  public long scheduledVisitCount(Long officeId, Long manager, Instant from, Instant to) {
    String source =
        manager == null
            ? "SELECT count(*) FROM visit_schedule_item si WHERE si.office_id = :office AND"
                + " si.result = 'SCHEDULED' AND NOT EXISTS (SELECT 1 FROM visit_coordination vc"
                + " WHERE vc.office_id = :office AND vc.status = 'CANCELLED' AND vc.id ="
                + " si.coordination_id)"
            : "SELECT count(*) FROM visit_schedule_item si JOIN visit_coordination vc ON vc.id ="
                + " si.coordination_id AND vc.office_id = si.office_id WHERE si.office_id ="
                + " :office AND si.result = 'SCHEDULED' AND vc.status <> 'CANCELLED'";
    Long count =
        jdbcClient
            .sql(
                source
                    + " AND si.scheduled_start_at >= :from AND si.scheduled_start_at < :to"
                    + managerClause(manager))
            .params(scope(officeId, manager))
            .param("from", Timestamp.from(from))
            .param("to", Timestamp.from(to))
            .query(Long.class)
            .single();
    return count == null ? 0 : count;
  }

  public List<CalendarVisitRow> calendarVisits(
      Long officeId, Long manager, Instant from, Instant to) {
    return calendarVisits(officeId, manager, from, to, null, 0);
  }

  public List<CalendarVisitRow> calendarVisits(
      Long officeId, Long manager, Instant from, Instant to, Integer limit, int offset) {
    return visits(
            """
            SELECT v.id, v.coordination_id, v.scheduled_start_at, v.scheduled_end_at,
                   p.name AS property_name, v.result
            FROM (%s) v
            LEFT JOIN property p ON p.id = v.property_id AND p.office_id = v.office_id
            ORDER BY v.scheduled_start_at, v.id
            """,
            " AND si.result <> 'CANCELLED'", officeId, manager, from, to, limit, offset)
        .query(
            (rs, rowNum) ->
                new CalendarVisitRow(
                    rs.getLong("id"),
                    rs.getLong("coordination_id"),
                    TaskRepository.instant(rs, "scheduled_start_at"),
                    TaskRepository.instant(rs, "scheduled_end_at"),
                    rs.getString("property_name"),
                    rs.getString("result")))
        .list();
  }

  public long calendarVisitCount(Long officeId, Long manager, Instant from, Instant to) {
    String managerJoin =
        manager == null
            ? ""
            : " JOIN visit_coordination vc ON vc.id = si.coordination_id AND vc.office_id ="
                + " si.office_id";
    Long count =
        jdbcClient
            .sql(
                "SELECT count(*) FROM visit_schedule_item si"
                    + managerJoin
                    + " WHERE si.office_id = :office AND si.result <> 'CANCELLED' AND"
                    + " si.scheduled_start_at >= :from AND si.scheduled_start_at < :to"
                    + managerClause(manager))
            .params(scope(officeId, manager))
            .param("from", Timestamp.from(from))
            .param("to", Timestamp.from(to))
            .query(Long.class)
            .single();
    return count == null ? 0 : count;
  }

  public List<CalendarTaskRow> calendarTasks(
      Long officeId, Long assignee, LocalDate date, boolean excludeContract, Long sharedViewer) {
    return jdbcClient
        .sql(
            "SELECT t.id, t.title, t.due_date, t.due_time, t.source_type, t.source_id FROM task t"
                + " WHERE t.office_id = :office AND t.status = 'TODO' AND t.due_date = :date"
                + taskScope(assignee, excludeContract, sharedViewer)
                + " ORDER BY t.due_time NULLS LAST, t.id")
        .params(taskParams(officeId, assignee, sharedViewer))
        .param("date", date)
        .query(
            (rs, rowNum) ->
                new CalendarTaskRow(
                    rs.getLong("id"),
                    rs.getString("title"),
                    rs.getObject("due_date", LocalDate.class),
                    rs.getObject("due_time", LocalTime.class),
                    rs.getString("source_type"),
                    rs.getObject("source_id", Long.class)))
        .list();
  }

  public List<FollowupRow> openFollowups(Long officeId) {
    return jdbcClient
        .sql(
            "SELECT f.id, f.contract_id, COALESCE(f.report_deadline, c.lease_end_date,"
                + " (f.created_at AT TIME ZONE 'Asia/Seoul')::date) AS due_date FROM"
                + " contract_followup_task f JOIN contract c ON c.id = f.contract_id WHERE"
                + " c.office_id = :office AND f.submitted = false AND c.contract_status = 'SIGNED'"
                + " AND c.duplicate_excluded_at IS NULL ORDER BY due_date, f.id")
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new FollowupRow(
                    rs.getLong("id"),
                    rs.getLong("contract_id"),
                    rs.getObject("due_date", LocalDate.class)))
        .list();
  }

  public Map<String, Long> coordinationStatusCounts(Long officeId, Long manager) {
    Map<String, Long> counts = new HashMap<>();
    jdbcClient
        .sql(
            "SELECT s.status, sum(s.coordination_count) AS cnt FROM"
                + " visit_coordination_status_count s WHERE s.office_id = :office"
                + (manager == null ? "" : " AND s.manager_membership_id = :manager")
                + " GROUP BY s.status")
        .params(scope(officeId, manager))
        .query(
            (rs, rowNum) -> {
              counts.put(rs.getString("status"), rs.getLong("cnt"));
              return null;
            })
        .list();
    return counts;
  }

  public List<OpenTaskRow> openTasks(
      Long officeId,
      Long assignee,
      LocalDate until,
      boolean excludeContract,
      int limit,
      Long sharedViewer) {
    return jdbcClient
        .sql(
            "SELECT t.id, t.title, t.due_date, t.status, t.source_type, t.source_id,"
                + " t.assignee_membership_id, u.name AS"
                + " assignee_name, (u.account_status = 'WITHDRAWN') AS withdrawn,"
                + " m.withdrawn_alias_no FROM task t JOIN office_membership m ON m.id ="
                + " t.assignee_membership_id JOIN app_user u ON u.id = m.user_id WHERE"
                + " t.office_id = :office AND t.status = 'TODO' AND t.due_date <= :until"
                + taskScope(assignee, excludeContract, sharedViewer)
                + " ORDER BY t.due_date, t.due_time NULLS LAST, t.id LIMIT :limit")
        .params(taskParams(officeId, assignee, sharedViewer))
        .param("until", until)
        .param("limit", limit)
        .query(
            (rs, rowNum) ->
                new OpenTaskRow(
                    rs.getLong("id"),
                    rs.getString("title"),
                    rs.getObject("due_date", LocalDate.class),
                    rs.getString("status"),
                    rs.getLong("assignee_membership_id"),
                    TaskRepository.displayName(rs),
                    rs.getString("source_type"),
                    rs.getObject("source_id", Long.class)))
        .list();
  }

  /** 취소되지 않은 방문과 미완료 업무를 각각 날짜별로 집계해 한 번에 읽는다. */
  public List<DayCount> calendarDays(
      Long officeId,
      Long member,
      Instant visitsFrom,
      Instant visitsTo,
      LocalDate tasksFrom,
      LocalDate tasksTo,
      boolean excludeContract,
      Long sharedViewer) {
    String managerJoin =
        member == null
            ? ""
            : " JOIN visit_coordination vc ON vc.id = si.coordination_id AND vc.office_id ="
                + " si.office_id";
    return jdbcClient
        .sql(
            "SELECT (si.scheduled_start_at AT TIME ZONE 'Asia/Seoul')::date AS day, count(*) AS"
                + " visit_count, 0::bigint AS task_count FROM visit_schedule_item si"
                + managerJoin
                + " WHERE si.office_id = :office AND si.result <> 'CANCELLED'"
                + " AND si.scheduled_start_at >= :visitsFrom AND si.scheduled_start_at < :visitsTo"
                + managerClause(member)
                + " GROUP BY day UNION ALL "
                + calendarTaskCounts(member, excludeContract, sharedViewer))
        .params(scope(officeId, member))
        .params(taskParams(officeId, member, sharedViewer))
        .param("visitsFrom", Timestamp.from(visitsFrom))
        .param("visitsTo", Timestamp.from(visitsTo))
        .param("tasksFrom", tasksFrom)
        .param("tasksTo", tasksTo)
        .query(
            (rs, rowNum) ->
                new DayCount(
                    rs.getObject("day", LocalDate.class),
                    rs.getLong("visit_count"),
                    rs.getLong("task_count")))
        .list();
  }

  private static String calendarTaskCounts(
      Long member, boolean excludeContract, Long sharedViewer) {
    String tasks =
        "SELECT t.due_date AS day, 0::bigint AS visit_count, count(*) AS task_count"
            + " FROM task t WHERE t.office_id = :office AND t.status = 'TODO'"
            + " AND t.due_date BETWEEN :tasksFrom AND :tasksTo"
            + taskScope(member, excludeContract, null);
    if (sharedViewer == null) {
      return tasks + " GROUP BY t.due_date";
    }
    return """
    SELECT counted.day, 0::bigint AS visit_count, sum(counted.task_count)::bigint AS task_count
    FROM (
      %1$s GROUP BY t.due_date
      UNION ALL
      SELECT hidden.due_date, 0::bigint, -count(*)
      FROM (SELECT DISTINCT target_id FROM work_share
            WHERE office_id = :office AND target_type = 'TASK') shared
      CROSS JOIN LATERAL (
        SELECT t.due_date FROM task t
        WHERE t.id = shared.target_id AND t.office_id = :office AND t.status = 'TODO'
          AND t.due_date BETWEEN :tasksFrom AND :tasksTo
          %2$s AND (TRUE %3$s) IS NOT TRUE
        OFFSET 0
      ) hidden
      GROUP BY hidden.due_date
    ) counted
    GROUP BY counted.day HAVING sum(counted.task_count) > 0
    """
        .formatted(
            tasks,
            taskScope(member, excludeContract, null),
            SharedTaskScope.condition(sharedViewer));
  }

  public record SummaryCounts(
      long pending,
      long revalidationFailed,
      long timeClosed,
      long unreadNotifications,
      long unreadVisitNotices,
      long leaseExpiring) {}

  /** 한 번의 조회에서 같은 시점의 수치를 읽는다. 담당자 범위에서는 계약 표를 읽지 않는다. */
  public SummaryCounts summaryCounts(
      Long officeId,
      Long manager,
      Long userId,
      Long membershipId,
      LocalDate from,
      LocalDate until) {
    Map<String, Object> params = scope(officeId, manager);
    params.put("user", userId);
    params.put("member", membershipId);
    String leases = "0::bigint";
    if (manager == null) {
      leases =
          "(SELECT count(*) FROM contract c WHERE c.office_id = :office AND c.contract_status"
              + " = 'SIGNED' AND c.deal_type IN ('JEONSE','MONTHLY') AND"
              + " c.duplicate_excluded_at IS NULL AND c.lease_end_date BETWEEN :from AND :until)";
      params.put("from", from);
      params.put("until", until);
    }
    return jdbcClient
        .sql(
            """
            SELECT count(*) FILTER (WHERE r.status = 'PENDING') AS pending,
                   count(*) FILTER (WHERE r.status = 'REVALIDATION_FAILED') AS failed,
                   count(*) FILTER (WHERE r.status = 'TIME_CLOSED') AS closed,
                   (%s) AS unread_notifications,
                   (SELECT count(*) FROM visit_request_notice
                    WHERE recipient_membership_id = :member AND read_at IS NULL) AS unread_notices,
                   %s AS lease_expiring
            FROM visit_request r CROSS JOIN LATERAL (
                SELECT 1 FROM visit_coordination vc
                WHERE vc.id = r.coordination_id AND vc.office_id = r.applicant_office_id
                  AND vc.status NOT IN ('VISIT_COMPLETED','VISIT_INCOMPLETE','CANCELLED')
                  %s
                LIMIT 1
            ) open_coordination
            WHERE r.applicant_office_id = :office
              AND r.status IN ('PENDING','REVALIDATION_FAILED','TIME_CLOSED')
            """
                .formatted(NotificationRepository.countSql(true), leases, managerClause(manager)))
        .params(params)
        .query(
            (rs, rowNum) ->
                new SummaryCounts(
                    rs.getLong("pending"),
                    rs.getLong("failed"),
                    rs.getLong("closed"),
                    rs.getLong("unread_notifications"),
                    rs.getLong("unread_notices"),
                    rs.getLong("lease_expiring")))
        .single();
  }

  private static String managerClause(Long manager) {
    return manager == null ? "" : " AND vc.manager_membership_id = :manager";
  }

  private static Map<String, Object> scope(Long officeId, Long manager) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    if (manager != null) {
      params.put("manager", manager);
    }
    return params;
  }

  private static String taskScope(Long assignee, boolean excludeContract, Long sharedViewer) {
    String clause = assignee == null ? "" : " AND t.assignee_membership_id = :assignee";
    if (excludeContract) {
      clause +=
          " AND t.source_type NOT IN ('CONTRACT_BALANCE','CONTRACT_MATURITY','CONTRACT_INTERIM',"
              + "'CONTRACT_MOVE_IN')";
    }
    return clause + SharedTaskScope.condition(sharedViewer);
  }

  private static Map<String, Object> taskParams(Long officeId, Long assignee, Long sharedViewer) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", officeId);
    if (sharedViewer != null) {
      params.put("taskViewer", sharedViewer);
    }
    if (assignee != null) {
      params.put("assignee", assignee);
    }
    return params;
  }
}
