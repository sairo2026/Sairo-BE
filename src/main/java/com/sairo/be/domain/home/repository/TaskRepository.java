package com.sairo.be.domain.home.repository;

import com.sairo.be.domain.home.entity.TaskImportance;
import com.sairo.be.global.support.WithdrawnMemberDisplay;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 홈 업무(task 표)를 JDBC로 다룬다. 사무소 범위는 호출자가 인증된 소속에서 넘긴 office_id로만 정한다. */
@Profile("!migrate")
@Repository
public class TaskRepository {

  public record TaskRow(
      Long id,
      Long officeId,
      String title,
      Long assigneeMembershipId,
      LocalDate dueDate,
      LocalTime dueTime,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String memo,
      String status,
      String sourceType,
      Long sourceId,
      Instant completedAt,
      Instant createdAt,
      Instant updatedAt,
      long version,
      String taskKind,
      int importance) {}

  public record TaskListRow(
      TaskRow task, String assigneeName, String relatedCustomerName, String relatedPropertyName) {}

  public record TaskValues(
      String title,
      Long assigneeMembershipId,
      LocalDate dueDate,
      LocalTime dueTime,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String memo,
      String status,
      Instant completedAt,
      String taskKind,
      Integer importance) {

    public TaskValues(
        String title,
        Long assigneeMembershipId,
        LocalDate dueDate,
        LocalTime dueTime,
        Long relatedCustomerId,
        Long relatedPropertyId,
        String memo,
        String status,
        Instant completedAt) {
      this(
          title,
          assigneeMembershipId,
          dueDate,
          dueTime,
          relatedCustomerId,
          relatedPropertyId,
          memo,
          status,
          completedAt,
          null,
          null);
    }
  }

  public record TaskAttribution(
      boolean shared,
      String action,
      Long actorMembershipId,
      Long originMembershipId,
      Instant createdAt) {}

  public record ListFilter(
      Long officeId,
      Long assigneeMembershipId,
      Set<String> statuses,
      boolean excludeContract,
      Long assistantMembershipId,
      Set<String> sourceTypes,
      Long relatedCustomerId,
      Long relatedPropertyId,
      String keyword,
      String view,
      Long participantMembershipId,
      Long sharedViewer) {

    public ListFilter(
        Long officeId,
        Long assigneeMembershipId,
        Set<String> statuses,
        boolean excludeContract,
        Long assistantMembershipId,
        Set<String> sourceTypes,
        Long relatedCustomerId,
        Long relatedPropertyId) {
      this(
          officeId,
          assigneeMembershipId,
          statuses,
          excludeContract,
          assistantMembershipId,
          sourceTypes,
          relatedCustomerId,
          relatedPropertyId,
          null,
          null,
          null,
          null);
    }

    public ListFilter(
        Long officeId,
        Long assigneeMembershipId,
        Set<String> statuses,
        boolean excludeContract,
        Long assistantMembershipId) {
      this(
          officeId,
          assigneeMembershipId,
          statuses,
          excludeContract,
          assistantMembershipId,
          null,
          null,
          null,
          null,
          null,
          null,
          null);
    }
  }

  private static final String COLUMNS =
      "t.id, t.office_id, t.title, t.assignee_membership_id, t.due_date, t.due_time,"
          + " t.related_customer_id, t.related_property_id, t.memo, t.status, t.source_type,"
          + " t.source_id, t.completed_at, t.created_at, t.updated_at, t.version, t.task_kind,"
          + " t.importance";

  private final JdbcClient jdbcClient;

  public TaskRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Long insert(
      Long officeId, TaskValues values, String sourceType, Long sourceId, Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO task (office_id, title, assignee_membership_id, due_date, due_time,"
                + " related_customer_id, related_property_id, memo, status, source_type,"
                + " source_id, completed_at, task_kind, importance, created_at, updated_at, version)"
                + " VALUES (:office,"
                + " :title, :assignee, :dueDate, :dueTime, :customer, :property, :memo, :status,"
                + " :sourceType, :sourceId, :completedAt, :kind,"
                + " coalesce(CAST(:importance AS smallint), 2), :now, :now, 1) RETURNING id")
        .param("office", officeId)
        .param("title", values.title())
        .param("assignee", values.assigneeMembershipId())
        .param("dueDate", values.dueDate())
        .param("dueTime", values.dueTime() == null ? null : Time.valueOf(values.dueTime()))
        .param("customer", values.relatedCustomerId())
        .param("property", values.relatedPropertyId())
        .param("memo", values.memo())
        .param("status", values.status())
        .param("kind", values.taskKind())
        .param("importance", values.importance())
        .param("sourceType", sourceType)
        .param("sourceId", sourceId)
        .param("completedAt", timestamp(values.completedAt()))
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Optional<TaskRow> find(Long officeId, Long taskId) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM task t WHERE t.id = :id AND t.office_id = :office")
        .param("id", taskId)
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public Optional<TaskRow> lock(Long officeId, Long taskId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM task t WHERE t.id = :id AND t.office_id = :office FOR UPDATE")
        .param("id", taskId)
        .param("office", officeId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public Optional<TaskRow> lockBySource(String sourceType, Long sourceId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM task t WHERE t.source_type = :type AND t.source_id = :source ORDER BY"
                + " t.id LIMIT 1 FOR UPDATE")
        .param("type", sourceType)
        .param("source", sourceId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public Optional<TaskRow> lockBySource(Long officeId, String sourceType, Long sourceId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM task t WHERE t.office_id = :office AND t.source_type = :type AND"
                + " t.source_id = :source ORDER BY t.id LIMIT 1 FOR UPDATE")
        .param("office", officeId)
        .param("type", sourceType)
        .param("source", sourceId)
        .query((rs, rowNum) -> row(rs))
        .optional();
  }

  public void update(Long taskId, TaskValues values, Instant now) {
    jdbcClient
        .sql(
            "UPDATE task SET title = :title, assignee_membership_id = :assignee, due_date ="
                + " :dueDate, due_time = :dueTime, related_customer_id = :customer,"
                + " related_property_id = :property, memo = :memo, status = :status,"
                + " completed_at = :completedAt, task_kind = :kind, importance ="
                + " coalesce(CAST(:importance AS smallint), importance), updated_at = :now,"
                + " version = version + 1 WHERE id = :id")
        .param("title", values.title())
        .param("assignee", values.assigneeMembershipId())
        .param("dueDate", values.dueDate())
        .param("dueTime", values.dueTime() == null ? null : Time.valueOf(values.dueTime()))
        .param("customer", values.relatedCustomerId())
        .param("property", values.relatedPropertyId())
        .param("memo", values.memo())
        .param("status", values.status())
        .param("completedAt", timestamp(values.completedAt()))
        .param("kind", values.taskKind())
        .param("importance", values.importance())
        .param("now", Timestamp.from(now))
        .param("id", taskId)
        .update();
  }

  public void completeAutomatically(Long taskId, TaskValues values, Instant now) {
    update(taskId, values, now);
    jdbcClient
        .sql("UPDATE task SET auto_completed_at = completed_at WHERE id = :id")
        .param("id", taskId)
        .update();
  }

  public boolean completedAutomatically(Long taskId) {
    return jdbcClient
        .sql(
            "SELECT status = 'DONE' AND COALESCE(completed_at = auto_completed_at, false) FROM task"
                + " WHERE id = :id")
        .param("id", taskId)
        .query(Boolean.class)
        .single();
  }

  public void delete(Long taskId) {
    jdbcClient.sql("DELETE FROM task WHERE id = :id").param("id", taskId).update();
  }

  /** 보기 구분을 켜고 기존 업무까지 모두 채운 사무소만 저장된 값으로 목록을 좁힌다. */
  public boolean viewsReady(Long officeId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT FROM task_view_control WHERE state = 'READY') AND NOT EXISTS"
                + " (SELECT FROM task_view_fault) AND NOT EXISTS (SELECT FROM task"
                + " WHERE office_id = :office AND view_kind IS NULL)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public long count(ListFilter filter, boolean ready) {
    return ready && storedViews(filter) ? storedCount(filter) : count(filter);
  }

  private static boolean storedViews(ListFilter filter) {
    return filter.relatedCustomerId() == null
        && filter.relatedPropertyId() == null
        && filter.keyword() == null
        && !("SHARED".equals(filter.view()) && filter.participantMembershipId() != null);
  }

  private long storedCount(ListFilter filter) {
    List<String> kinds = kinds(filter);
    boolean limited = filter.sharedViewer() != null && kinds.contains(SHARED_KIND);
    List<String> open =
        limited ? kinds.stream().filter(k -> !SHARED_KIND.equals(k)).toList() : kinds;
    List<String> parts = new ArrayList<>();
    if (!open.isEmpty()) {
      String where = base(filter, filter.statuses()) + " AND t.view_kind IN (" + quoted(open) + ")";
      parts.add("SELECT t.task_count AS n FROM task_view_count t" + where);
      parts.add("SELECT t.task_delta FROM task_view_delta t" + where);
    }
    if (limited) {
      parts.add(
          "SELECT count(*) AS n FROM task t"
              + base(filter, filter.statuses())
              + " AND t.view_kind = '"
              + SHARED_KIND
              + "'"
              + SharedTaskScope.condition(filter.sharedViewer()));
    }
    return jdbcClient
        .sql(
            "SELECT coalesce(sum(n), 0)::bigint FROM ("
                + String.join(" UNION ALL ", parts)
                + ") counted")
        .params(filterParams(filter))
        .query(Long.class)
        .single();
  }

  private static List<String> kinds(ListFilter filter) {
    return switch (filter.view() == null ? "" : filter.view()) {
      case "SHARED" -> List.of(SHARED_KIND, "SHARED_AUTO");
      case "ASSIGNED" -> List.of("ASSIGNED");
      case "PERSONAL" -> List.of("PERSONAL");
      default -> List.of("PERSONAL", "ASSIGNED", SHARED_KIND, "SHARED_AUTO");
    };
  }

  private static String quoted(Collection<String> values) {
    return values.stream().map(value -> "'" + value + "'").collect(Collectors.joining(","));
  }

  public long count(ListFilter filter) {
    return jdbcClient
        .sql("SELECT count(*) FROM task t" + where(filter))
        .params(filterParams(filter))
        .query(Long.class)
        .single();
  }

  public boolean sharedTaskDenied(long office, long task, long viewer) {
    return SharedTaskScope.denied(jdbcClient, office, task, viewer);
  }

  public record DueRange(LocalDate from, LocalDate to) {}

  public record DuePosition(int importance, LocalDate dueDate, int second, long id) {}

  public enum SliceOrder {
    DUE_ASC("A"),
    DUE_DESC("D"),
    IMPORTANCE("I");

    private final String code;

    SliceOrder(String code) {
      this.code = code;
    }

    public String code() {
      return code;
    }
  }

  private static final String SHARED_KIND = "SHARED";
  private static final Set<String> ALL_STATUSES = Set.of("TODO", "DONE", "CANCELLED");
  public static final int NO_TIME = 86_400;
  private static final int MOST_IMPORTANT = TaskImportance.HIGH.level();
  private static final int LEAST_IMPORTANT = TaskImportance.LOW.level();
  private static final String DUE_ORDER = "t.due_date, t.due_time NULLS LAST, t.id";
  private static final String DUE_ORDER_DESC =
      "t.due_date DESC, t.due_time DESC NULLS FIRST, t.id DESC";

  public List<TaskListRow> slice(
      ListFilter filter,
      DueRange due,
      SliceOrder order,
      DuePosition after,
      int limit,
      boolean ready) {
    if (ready && order != SliceOrder.IMPORTANCE && storedViews(filter)) {
      boolean descending = order == SliceOrder.DUE_DESC;
      Map<String, Object> params = filterParams(filter);
      Optional<List<TaskListRow>> found =
          storedRows(
              filter, params, position(due, descending, after, params), descending, limit, 0);
      if (found.isPresent()) {
        return found.get();
      }
    }
    return slice(filter, due, order, after, limit);
  }

  public List<TaskListRow> slice(
      ListFilter filter, DueRange due, SliceOrder order, DuePosition after, int limit) {
    if (order != SliceOrder.IMPORTANCE) {
      return dueSlice(filter, due, order == SliceOrder.DUE_DESC, after, where(filter), limit);
    }
    String open = filter.statuses().equals(Set.of("TODO")) ? " AND t.status = 'TODO'" : "";
    String where = where(filter, "SHARED".equals(filter.view()) ? sharedFirst(filter) : null);
    List<TaskListRow> found = new ArrayList<>();
    int first = after == null ? MOST_IMPORTANT : after.importance();
    for (int level = first; level <= LEAST_IMPORTANT && found.size() < limit; level++) {
      found.addAll(
          dueSlice(
              filter,
              due,
              false,
              after != null && level == first ? after : null,
              where + open + " AND t.importance = " + level,
              limit - found.size()));
    }
    return found;
  }

  private List<TaskListRow> dueSlice(
      ListFilter filter,
      DueRange due,
      boolean descending,
      DuePosition after,
      String condition,
      int limit) {
    Map<String, Object> params = filterParams(filter);
    String where = condition + position(due, descending, after, params);
    return rows(filter, params, where, descending ? DUE_ORDER_DESC : DUE_ORDER, limit, 0);
  }

  private static String position(
      DueRange due, boolean descending, DuePosition after, Map<String, Object> params) {
    StringBuilder where = new StringBuilder();
    if (due.from() != null) {
      params.put("dueFrom", due.from());
      where.append(" AND t.due_date >= :dueFrom");
    }
    if (due.to() != null) {
      params.put("dueTo", due.to());
      where.append(" AND t.due_date <= :dueTo");
    }
    if (after != null) {
      params.put("afterDate", after.dueDate());
      params.put("afterSecond", after.second());
      params.put("afterId", after.id());
      where
          .append(" AND t.due_date ")
          .append(descending ? "<=" : ">=")
          .append(" :afterDate AND (t.due_date, coalesce(extract(epoch FROM t.due_time), ")
          .append(NO_TIME)
          .append(")::int, t.id) ")
          .append(descending ? "<" : ">")
          .append(" (CAST(:afterDate AS date), :afterSecond, :afterId)");
    }
    return where.toString();
  }

  public List<TaskListRow> list(ListFilter filter, int limit, long offset, boolean ready) {
    if (ready && storedViews(filter)) {
      Optional<List<TaskListRow>> found =
          storedRows(filter, filterParams(filter), "", false, limit, offset);
      if (found.isPresent()) {
        return found.get();
      }
    }
    return list(filter, limit, offset);
  }

  /** 저장된 구분으로 고른 행을 지금의 열람 조건으로 다시 확인한다. 하나라도 어긋나면 쓰지 않는다. */
  private Optional<List<TaskListRow>> storedRows(
      ListFilter filter,
      Map<String, Object> params,
      String position,
      boolean descending,
      int limit,
      long offset) {
    String order = descending ? DUE_ORDER_DESC : DUE_ORDER;
    boolean everyKind = filter.view() == null && filter.sharedViewer() == null;
    List<String> branches = new ArrayList<>();
    Set<String> statuses = filter.statuses();
    for (String status : statuses == null || statuses.isEmpty() ? ALL_STATUSES : statuses) {
      if (everyKind && "TODO".equals(status)) {
        branches.add(branch(filter, " AND t.status = 'TODO'" + position, order));
        continue;
      }
      for (String kind : kinds(filter)) {
        branches.add(
            branch(
                filter,
                " AND t.view_kind = '"
                    + kind
                    + "' AND t.status = '"
                    + status
                    + "'"
                    + (SHARED_KIND.equals(kind)
                        ? SharedTaskScope.condition(filter.sharedViewer())
                        : "")
                    + position,
                order));
      }
    }
    params.put("reach", limit + offset);
    String permitted =
        filter.sharedViewer() == null
            ? "true"
            : "(true" + SharedTaskScope.condition(filter.sharedViewer()) + ")";
    List<Checked> found =
        page(
            filter,
            params,
            ", " + permitted + " AS permitted",
            "SELECT t.id FROM (" + String.join(" UNION ALL ", branches) + ") t",
            order,
            limit,
            offset,
            (rs, rowNum) -> new Checked(listRow(rs), rs.getBoolean("permitted")));
    return found.stream().allMatch(Checked::permitted)
        ? Optional.of(found.stream().map(Checked::row).toList())
        : Optional.empty();
  }

  private record Checked(TaskListRow row, boolean permitted) {}

  private static String branch(ListFilter filter, String condition, String order) {
    return "(SELECT t.id, t.due_date, t.due_time FROM task t"
        + base(filter, Set.of())
        + condition
        + " ORDER BY "
        + order
        + " LIMIT :reach)";
  }

  public List<TaskListRow> list(ListFilter filter, int limit, long offset) {
    return rows(filter, filterParams(filter), where(filter), DUE_ORDER, limit, offset);
  }

  public Optional<TaskListRow> findReadable(ListFilter filter, long taskId) {
    Map<String, Object> params = filterParams(filter);
    params.put("taskId", taskId);
    String where = where(filter) + " AND t.id = :taskId";
    return rows(filter, params, where, DUE_ORDER, 1, 0).stream().findFirst();
  }

  private List<TaskListRow> rows(
      ListFilter filter,
      Map<String, Object> params,
      String where,
      String order,
      int limit,
      long offset) {
    return page(
        filter,
        params,
        "",
        "SELECT t.id FROM task t" + where,
        order,
        limit,
        offset,
        (rs, rowNum) -> listRow(rs));
  }

  private <T> List<T> page(
      ListFilter filter,
      Map<String, Object> params,
      String extra,
      String source,
      String order,
      int limit,
      long offset,
      RowMapper<T> mapper) {
    if (filter.assistantMembershipId() != null) {
      params.put("assistant", filter.assistantMembershipId());
    }
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + ", u.name AS assignee_name, (u.account_status = 'WITHDRAWN') AS withdrawn,"
                + " m.withdrawn_alias_no, "
                + customerName(filter)
                + " AS customer_name, "
                + propertyName(filter)
                + " AS property_name"
                + extra
                + " FROM ("
                + source
                + " ORDER BY "
                + order
                + " LIMIT :limit OFFSET :offset)"
                + " page JOIN task t ON t.id = page.id JOIN office_membership m ON m.id ="
                + " t.assignee_membership_id JOIN app_user u ON u.id = m.user_id LEFT JOIN"
                + " customer c ON c.id = t.related_customer_id LEFT JOIN property p ON p.id ="
                + " t.related_property_id ORDER BY "
                + order)
        .params(params)
        .param("limit", limit)
        .param("offset", offset)
        .query(mapper)
        .list();
  }

  public Map<Long, TaskAttribution> attributions(Long officeId, Collection<Long> taskIds) {
    Map<Long, TaskAttribution> found = new HashMap<>();
    if (taskIds.isEmpty()) {
      return found;
    }
    jdbcClient
        .sql(
            "SELECT t.id, EXISTS (SELECT 1 FROM work_share s WHERE s.office_id = t.office_id AND"
                + " s.target_type = 'TASK' AND s.target_id = t.id) AS shared, e.action,"
                + " e.actor_membership_id, e.origin_membership_id, e.created_at FROM task t LEFT"
                + " JOIN LATERAL (SELECT x.action, x.actor_membership_id, x.origin_membership_id,"
                + " x.created_at, x.to_membership_id FROM work_assignment_event x WHERE x.office_id"
                + " = t.office_id AND x.target_type = 'TASK' AND x.target_id = t.id AND x.action IN"
                + " "
                + WorkAssignmentEvents.ASSIGNMENT_ACTIONS
                + " ORDER BY x.id DESC LIMIT 1) e ON e.to_membership_id = t.assignee_membership_id"
                + " WHERE t.office_id = :office AND t.id IN (:ids)")
        .param("office", officeId)
        .param("ids", taskIds)
        .query(
            (rs, rowNum) -> {
              found.put(
                  rs.getLong("id"),
                  new TaskAttribution(
                      rs.getBoolean("shared"),
                      rs.getString("action"),
                      rs.getObject("actor_membership_id", Long.class),
                      rs.getObject("origin_membership_id", Long.class),
                      instant(rs, "created_at")));
              return null;
            })
        .list();
    return found;
  }

  /** 승인된 소속인지 확인한다. 업무 담당자는 같은 사무소의 승인된 구성원이어야 한다. */
  public boolean isApprovedMember(Long officeId, Long membershipId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM office_membership WHERE id = :id AND office_id ="
                + " :office AND status = 'APPROVED')")
        .param("id", membershipId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean isApprovedMemberWithRole(Long officeId, Long membershipId, String role) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM office_membership WHERE id = :id AND office_id ="
                + " :office AND status = 'APPROVED' AND role = :role)")
        .param("id", membershipId)
        .param("office", officeId)
        .param("role", role)
        .query(Boolean.class)
        .single();
  }

  public boolean isActiveCustomer(Long officeId, Long customerId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM customer WHERE id = :id AND office_id = :office AND"
                + " deleted_at IS NULL)")
        .param("id", customerId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean isActiveProperty(Long officeId, Long propertyId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM property WHERE id = :id AND office_id = :office AND"
                + " deleted_at IS NULL)")
        .param("id", propertyId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  private static String customerName(ListFilter filter) {
    if (filter.assistantMembershipId() == null) {
      return "c.name";
    }
    return "CASE WHEN EXISTS (SELECT 1 FROM visit_coordination vc WHERE vc.office_id ="
        + " t.office_id AND vc.manager_membership_id = :assistant AND vc.customer_id ="
        + " t.related_customer_id) THEN c.name END";
  }

  private static String propertyName(ListFilter filter) {
    if (filter.assistantMembershipId() == null) {
      return "p.name";
    }
    return "CASE WHEN EXISTS (SELECT 1 FROM visit_candidate_property vcp JOIN"
        + " visit_coordination vc ON vc.id = vcp.coordination_id WHERE vc.office_id ="
        + " t.office_id AND vc.manager_membership_id = :assistant AND vcp.property_id ="
        + " t.related_property_id) THEN p.name END";
  }

  private static String where(ListFilter filter) {
    return where(filter, null);
  }

  private static String where(ListFilter filter, String view) {
    return base(filter, filter.statuses())
        + SharedTaskScope.condition(filter.sharedViewer())
        + (view == null ? viewCondition(filter) : view);
  }

  private static String base(ListFilter filter, Set<String> statuses) {
    StringBuilder where = new StringBuilder(" WHERE t.office_id = :office");
    if (filter.assigneeMembershipId() != null) {
      where.append(" AND t.assignee_membership_id = :assignee");
    }
    if (statuses != null && !statuses.isEmpty()) {
      where.append(" AND t.status IN (:statuses)");
    }
    if (filter.excludeContract()) {
      where.append(
          " AND t.source_type NOT IN ('CONTRACT_BALANCE','CONTRACT_MATURITY','CONTRACT_INTERIM',"
              + "'CONTRACT_MOVE_IN')");
    }
    if (filter.sourceTypes() != null && !filter.sourceTypes().isEmpty()) {
      where.append(" AND t.source_type IN (:sourceTypes)");
    }
    if (filter.relatedCustomerId() != null) {
      where.append(" AND t.related_customer_id = :relatedCustomer");
    }
    if (filter.relatedPropertyId() != null) {
      where.append(" AND t.related_property_id = :relatedProperty");
    }
    if (filter.keyword() != null) {
      where.append(
          " AND (lower(t.title) LIKE :keyword ESCAPE '\\' OR lower(coalesce(t.memo, '')) LIKE"
              + " :keyword ESCAPE '\\')");
    }
    return where.toString();
  }

  private static final String ANY_SHARE =
      "EXISTS (SELECT 1 FROM work_share s WHERE s.office_id = t.office_id AND s.target_type ="
          + " 'TASK' AND s.target_id = t.id)";
  private static final String ASSIGNED_BY_OTHER =
      "(SELECT (x.to_membership_id = t.assignee_membership_id AND x.actor_membership_id <>"
          + " t.assignee_membership_id) FROM work_assignment_event x WHERE x.office_id ="
          + " t.office_id AND x.target_type = 'TASK' AND x.target_id = t.id AND x.action IN "
          + WorkAssignmentEvents.ASSIGNMENT_ACTIONS
          + " ORDER BY x.id DESC LIMIT 1) IS TRUE";

  private static String sharedFirst(ListFilter filter) {
    return " AND t.id = ANY (ARRAY(SELECT s.target_id FROM work_share s WHERE s.office_id ="
        + " :office AND s.target_type = 'TASK'"
        + (filter.participantMembershipId() == null ? "" : " AND s.membership_id = :participant")
        + "))";
  }

  private static String viewCondition(ListFilter filter) {
    if (filter.view() == null) {
      return "";
    }
    return switch (filter.view()) {
      case "SHARED" ->
          filter.participantMembershipId() == null
              ? " AND " + ANY_SHARE
              : " AND EXISTS (SELECT 1 FROM work_share s WHERE s.office_id = t.office_id AND"
                  + " s.target_type = 'TASK' AND s.target_id = t.id AND s.membership_id ="
                  + " :participant)";
      case "ASSIGNED" -> " AND NOT " + ANY_SHARE + " AND " + ASSIGNED_BY_OTHER;
      case "PERSONAL" -> " AND NOT " + ANY_SHARE + " AND NOT (" + ASSIGNED_BY_OTHER + ")";
      default -> "";
    };
  }

  private static Map<String, Object> filterParams(ListFilter filter) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", filter.officeId());
    if (filter.sharedViewer() != null) {
      params.put("taskViewer", filter.sharedViewer());
    }
    if (filter.assigneeMembershipId() != null) {
      params.put("assignee", filter.assigneeMembershipId());
    }
    if (filter.statuses() != null && !filter.statuses().isEmpty()) {
      params.put("statuses", filter.statuses());
    }
    if (filter.sourceTypes() != null && !filter.sourceTypes().isEmpty()) {
      params.put("sourceTypes", filter.sourceTypes());
    }
    if (filter.relatedCustomerId() != null) {
      params.put("relatedCustomer", filter.relatedCustomerId());
    }
    if (filter.relatedPropertyId() != null) {
      params.put("relatedProperty", filter.relatedPropertyId());
    }
    if (filter.keyword() != null) {
      params.put(
          "keyword",
          "%"
              + filter
                  .keyword()
                  .toLowerCase()
                  .replace("\\", "\\\\")
                  .replace("%", "\\%")
                  .replace("_", "\\_")
              + "%");
    }
    if ("SHARED".equals(filter.view()) && filter.participantMembershipId() != null) {
      params.put("participant", filter.participantMembershipId());
    }
    return params;
  }

  static String displayName(ResultSet rs) throws SQLException {
    Integer alias = rs.getObject("withdrawn_alias_no", Integer.class);
    return WithdrawnMemberDisplay.name(
        rs.getBoolean("withdrawn"), rs.getString("assignee_name"), alias);
  }

  private static TaskListRow listRow(ResultSet rs) throws SQLException {
    return new TaskListRow(
        row(rs), displayName(rs), rs.getString("customer_name"), rs.getString("property_name"));
  }

  private static TaskRow row(ResultSet rs) throws SQLException {
    Time dueTime = rs.getTime("due_time");
    return new TaskRow(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getString("title"),
        rs.getLong("assignee_membership_id"),
        rs.getObject("due_date", LocalDate.class),
        dueTime == null ? null : dueTime.toLocalTime(),
        rs.getObject("related_customer_id", Long.class),
        rs.getObject("related_property_id", Long.class),
        rs.getString("memo"),
        rs.getString("status"),
        rs.getString("source_type"),
        rs.getObject("source_id", Long.class),
        instant(rs, "completed_at"),
        instant(rs, "created_at"),
        instant(rs, "updated_at"),
        rs.getLong("version"),
        rs.getString("task_kind"),
        rs.getInt("importance"));
  }

  static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }

  private static Timestamp timestamp(Instant value) {
    return value == null ? null : Timestamp.from(value);
  }
}
