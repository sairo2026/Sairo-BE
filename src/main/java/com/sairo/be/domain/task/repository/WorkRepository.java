package com.sairo.be.domain.task.repository;

import com.sairo.be.domain.home.repository.SharedTaskScope;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.scope.RecordScopeSql;
import com.sairo.be.global.support.WorkAssignmentEvents;
import com.sairo.be.global.support.WorkAssignmentEvents.Attribution;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class WorkRepository {

  public record Member(long id, long userId, String role, String status) {

    public boolean approved() {
      return "APPROVED".equals(status);
    }

    public boolean agentOrOwner() {
      return approved() && ("OWNER".equals(role) || "AGENT".equals(role));
    }

    public boolean matchesCaller(StaffPrincipal principal) {
      return agentOrOwner()
          && principal.userId() != null
          && userId == principal.userId()
          && principal.role() != null
          && role.equals(principal.role().name());
    }
  }

  public record Target(Long assignee, long version, boolean open, boolean blocked) {}

  public record CustomerRow(
      long id, String name, long managingMembershipId, long version, Instant updatedAt) {}

  private final JdbcClient jdbcClient;

  public WorkRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Member> member(long officeId, long membershipId) {
    return jdbcClient
        .sql(
            """
            SELECT m.id, m.user_id, m.role, m.status
              FROM office_membership m JOIN app_user u ON u.id = m.user_id
             WHERE m.id = :id AND m.office_id = :office AND u.account_status = 'ACTIVE'
            """)
        .param("id", membershipId)
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new Member(
                    rs.getLong("id"),
                    rs.getLong("user_id"),
                    rs.getString("role"),
                    rs.getString("status")))
        .optional();
  }

  public Optional<Target> lock(long officeId, String type, long id) {
    String sql =
        switch (type) {
          case "CUSTOMER" ->
              "SELECT c.managing_membership_id AS assignee, c.version, (c.deleted_at IS NULL) AS"
                  + " open, EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id"
                  + " = c.id) AS blocked FROM customer c WHERE c.id = :id AND c.office_id ="
                  + " :office FOR NO KEY UPDATE OF c";
          case "PROPERTY" ->
              "SELECT p.managing_membership_id AS assignee, p.version, (p.deleted_at IS NULL) AS"
                  + " open, false AS blocked FROM property p WHERE p.id = :id AND p.office_id ="
                  + " :office FOR NO KEY UPDATE OF p";
          default ->
              "SELECT t.assignee_membership_id AS assignee, t.version, (t.status = 'TODO') AS"
                  + " open, (t.source_type <> 'MANUAL') AS blocked FROM task t WHERE t.id = :id"
                  + " AND t.office_id = :office FOR NO KEY UPDATE OF t";
        };
    return jdbcClient
        .sql(sql)
        .param("id", id)
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new Target(
                    rs.getObject("assignee", Long.class),
                    rs.getLong("version"),
                    rs.getBoolean("open"),
                    rs.getBoolean("blocked")))
        .optional();
  }

  public void endOpen(String type, long id) {
    if ("TASK".equals(type)) {
      jdbcClient.sql("DELETE FROM open_task WHERE task_id = :id").param("id", id).update();
    }
  }

  public void setAssignee(long officeId, String type, long id, long to, Instant now) {
    String table;
    String column;
    switch (type) {
      case "CUSTOMER" -> {
        table = "customer";
        column = "managing_membership_id";
      }
      case "PROPERTY" -> {
        table = "property";
        column = "managing_membership_id";
      }
      default -> {
        table = "task";
        column = "assignee_membership_id";
      }
    }
    jdbcClient
        .sql(
            "UPDATE "
                + table
                + " SET "
                + column
                + " = :to, updated_at = :now, version = version + 1 WHERE id = :id AND office_id ="
                + " :office")
        .param("to", to)
        .param("now", Timestamp.from(now))
        .param("id", id)
        .param("office", officeId)
        .update();
  }

  public record Edit(long version, long actor, Instant at, List<String> fields) {}

  public long countEdits(long officeId, String type, long id) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM work_edit_event WHERE office_id = :office"
                + " AND target_type = :type AND target_id = :id")
        .param("office", officeId)
        .param("type", type)
        .param("id", id)
        .query(Long.class)
        .single();
  }

  public List<Edit> edits(long officeId, String type, long id, int size, long offset) {
    return jdbcClient
        .sql(
            """
            SELECT version, actor_membership_id, created_at, array_to_string(changed_fields, ',') AS fields
            FROM work_edit_event
            WHERE office_id = :office AND target_type = :type AND target_id = :id
            ORDER BY version DESC LIMIT :size OFFSET :offset
            """)
        .param("office", officeId)
        .param("type", type)
        .param("id", id)
        .param("size", size)
        .param("offset", offset)
        .query(
            (rs, rowNum) ->
                new Edit(
                    rs.getLong("version"),
                    rs.getLong("actor_membership_id"),
                    rs.getTimestamp("created_at").toInstant(),
                    List.of(rs.getString("fields").split(","))))
        .list();
  }

  public List<Long> shareMembers(long officeId, String type, long id) {
    return jdbcClient
        .sql(
            "SELECT membership_id FROM work_share WHERE office_id = :office AND target_type ="
                + " :type AND target_id = :id ORDER BY membership_id")
        .param("office", officeId)
        .param("type", type)
        .param("id", id)
        .query(Long.class)
        .list();
  }

  public boolean isShared(long officeId, String type, long id) {
    return !shareMembers(officeId, type, id).isEmpty();
  }

  public boolean sharedTaskDenied(long office, long task, long viewer) {
    return SharedTaskScope.denied(jdbcClient, office, task, viewer);
  }

  public boolean isParticipant(long officeId, String type, long id, long membershipId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM work_share WHERE office_id = :office AND target_type ="
                + " :type AND target_id = :id AND membership_id = :member)")
        .param("office", officeId)
        .param("type", type)
        .param("id", id)
        .param("member", membershipId)
        .query(Boolean.class)
        .single();
  }

  public void insertShare(
      long officeId,
      String type,
      long id,
      long membershipId,
      long sharedBy,
      boolean canEdit,
      Instant now) {
    int inserted =
        jdbcClient
            .sql(
                "INSERT INTO work_share (office_id, target_type, target_id, membership_id,"
                    + " shared_by_membership_id, created_at, can_edit) SELECT :office, :type, :id,"
                    + " :member, :by, :now, :canEdit WHERE EXISTS (SELECT 1 FROM "
                    + WorkAssignmentEvents.targetTable(type)
                    + " WHERE id = :id AND office_id = :office) ON CONFLICT (target_type,"
                    + " target_id, membership_id) DO NOTHING")
            .param("office", officeId)
            .param("type", type)
            .param("id", id)
            .param("member", membershipId)
            .param("by", sharedBy)
            .param("now", Timestamp.from(now))
            .param("canEdit", canEdit)
            .update();
    if (inserted == 0 && !isParticipant(officeId, type, id, membershipId)) {
      throw new IllegalStateException("공동 담당의 대상이 현재 사무소에 없습니다.");
    }
  }

  public void deleteShare(long officeId, String type, long id, long membershipId) {
    jdbcClient
        .sql(
            "DELETE FROM work_share WHERE office_id = :office AND target_type = :type AND"
                + " target_id = :id AND membership_id = :member")
        .param("office", officeId)
        .param("type", type)
        .param("id", id)
        .param("member", membershipId)
        .update();
  }

  public Map<Long, Long> assignees(
      long officeId, String type, Collection<Long> ids, Long sharedViewer) {
    String table;
    String column;
    switch (type) {
      case "CUSTOMER" -> {
        table = "customer";
        column = "managing_membership_id";
      }
      case "PROPERTY" -> {
        table = "property";
        column = "managing_membership_id";
      }
      default -> {
        table = "task";
        column = "assignee_membership_id";
      }
    }
    Map<Long, Long> found = new HashMap<>();
    if (ids.isEmpty()) {
      return found;
    }
    boolean limited = "task".equals(table) && sharedViewer != null;
    Map<String, Object> params = new HashMap<>(Map.of("office", officeId, "ids", ids));
    if (limited) {
      params.put("taskViewer", sharedViewer);
    }
    jdbcClient
        .sql(
            "SELECT t.id, t."
                + column
                + " AS assignee FROM "
                + table
                + " t WHERE t.office_id = :office AND t.id IN (:ids)"
                + (limited ? SharedTaskScope.condition(sharedViewer) : ""))
        .params(params)
        .param("ids", ids)
        .query(
            (rs, rowNum) -> {
              found.put(rs.getLong("id"), rs.getObject("assignee", Long.class));
              return null;
            })
        .list();
    return found;
  }

  public Map<Long, Attribution> latestAssignments(
      long officeId, String type, Collection<Long> ids) {
    Map<Long, Attribution> found = new HashMap<>();
    if (ids.isEmpty()) {
      return found;
    }
    jdbcClient
        .sql(
            "SELECT DISTINCT ON (target_id) target_id, action, from_membership_id,"
                + " to_membership_id, origin_membership_id, actor_membership_id, created_at FROM"
                + " work_assignment_event WHERE office_id = :office AND target_type = :type AND"
                + " target_id IN (:ids) AND action IN "
                + WorkAssignmentEvents.ASSIGNMENT_ACTIONS
                + " ORDER BY target_id, id DESC")
        .param("office", officeId)
        .param("type", type)
        .param("ids", ids)
        .query(
            (rs, rowNum) -> {
              found.put(
                  rs.getLong("target_id"),
                  new Attribution(
                      rs.getString("action"),
                      rs.getObject("from_membership_id", Long.class),
                      rs.getObject("to_membership_id", Long.class),
                      rs.getObject("origin_membership_id", Long.class),
                      rs.getObject("actor_membership_id", Long.class),
                      rs.getTimestamp("created_at").toInstant()));
              return null;
            })
        .list();
    return found;
  }

  public Map<Long, List<Long>> sharesOf(long officeId, String type, Collection<Long> ids) {
    Map<Long, List<Long>> found = new LinkedHashMap<>();
    if (ids.isEmpty()) {
      return found;
    }
    jdbcClient
        .sql(
            "SELECT target_id, membership_id FROM work_share WHERE office_id = :office AND"
                + " target_type = :type AND target_id IN (:ids) ORDER BY target_id, membership_id")
        .param("office", officeId)
        .param("type", type)
        .param("ids", ids)
        .query(
            (rs, rowNum) -> {
              found
                  .computeIfAbsent(rs.getLong("target_id"), key -> new java.util.ArrayList<>())
                  .add(rs.getLong("membership_id"));
              return null;
            })
        .list();
    return found;
  }

  public Map<Long, Set<Long>> shareEditors(long officeId, String type, Collection<Long> ids) {
    Map<Long, Set<Long>> found = new HashMap<>();
    if (ids.isEmpty()) {
      return found;
    }
    jdbcClient
        .sql(
            "SELECT target_id, membership_id FROM work_share WHERE office_id = :office AND"
                + " target_type = :type AND target_id IN (:ids) AND can_edit")
        .param("office", officeId)
        .param("type", type)
        .param("ids", ids)
        .query(
            rs -> {
              found
                  .computeIfAbsent(rs.getLong("target_id"), key -> new HashSet<>())
                  .add(rs.getLong("membership_id"));
            });
    return found;
  }

  public long countCustomers(
      long officeId, Long manager, Long sharedWith, String q, Long visibleTo) {
    return jdbcClient
        .sql("SELECT count(*) FROM customer c" + customerWhere(manager, sharedWith, q, visibleTo))
        .params(customerParams(officeId, manager, sharedWith, q, visibleTo))
        .query(Long.class)
        .single();
  }

  public List<CustomerRow> customers(
      long officeId,
      Long manager,
      Long sharedWith,
      String q,
      int limit,
      long offset,
      Long visibleTo) {
    Map<String, Object> params = customerParams(officeId, manager, sharedWith, q, visibleTo);
    params.put("limit", limit);
    params.put("offset", offset);
    return jdbcClient
        .sql(
            "SELECT c.id, c.name, c.managing_membership_id, c.version, c.updated_at FROM customer c"
                + customerWhere(manager, sharedWith, q, visibleTo)
                + " ORDER BY c.name, c.id LIMIT :limit OFFSET :offset")
        .params(params)
        .query(
            (rs, rowNum) ->
                new CustomerRow(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getLong("managing_membership_id"),
                    rs.getLong("version"),
                    rs.getTimestamp("updated_at").toInstant()))
        .list();
  }

  private static String customerWhere(Long manager, Long sharedWith, String q, Long visibleTo) {
    StringBuilder where =
        new StringBuilder(
            " WHERE c.office_id = :office AND c.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM"
                + " customer_merge_log l WHERE l.merged_customer_id = c.id)");
    if (manager != null) {
      where.append(" AND c.managing_membership_id = :manager");
    }
    if (sharedWith != null) {
      where.append(
          " AND EXISTS (SELECT 1 FROM work_share s WHERE s.office_id = c.office_id AND"
              + " s.target_type = 'CUSTOMER' AND s.target_id = c.id AND s.membership_id ="
              + " :sharedWith)");
    }
    if (visibleTo != null) {
      where.append(" AND c.id IN ").append(RecordScopeSql.visibleCustomers());
    }
    if (q != null) {
      where.append(" AND c.name ILIKE :q ESCAPE '\\'");
    }
    return where.toString();
  }

  public static String likePattern(String q) {
    return "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
  }

  private static Map<String, Object> customerParams(
      long officeId, Long manager, Long sharedWith, String q, Long visibleTo) {
    Map<String, Object> params = new HashMap<>();
    if (visibleTo != null) {
      RecordScopeSql.bind(params, officeId, visibleTo);
    }
    params.put("office", officeId);
    if (manager != null) {
      params.put("manager", manager);
    }
    if (sharedWith != null) {
      params.put("sharedWith", sharedWith);
    }
    if (q != null) {
      params.put("q", likePattern(q));
    }
    return params;
  }
}
