package com.sairo.be.domain.task.repository;

import com.sairo.be.global.security.scope.RecordScope.Target;
import com.sairo.be.global.security.scope.RecordScopeSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class RecordScopeSettingRepository {

  public record OfficeRow(String staffScope, long changedBy, Instant changedAt, long version) {}

  public record HiddenRow(long membershipId, Map<Target, Integer> counts) {}

  private final JdbcClient jdbcClient;

  public RecordScopeSettingRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<OfficeRow> office(long officeId) {
    return jdbcClient
        .sql(
            "SELECT staff_scope, changed_by_membership_id, changed_at, version FROM"
                + " office_record_scope WHERE office_id = :office")
        .param("office", officeId)
        .query(
            (rs, rowNum) ->
                new OfficeRow(
                    rs.getString(1), rs.getLong(2), rs.getTimestamp(3).toInstant(), rs.getLong(4)))
        .optional();
  }

  public List<Long> staff(long officeId) {
    return jdbcClient
        .sql(
            "SELECT id FROM office_membership WHERE office_id = :office AND status = 'APPROVED' AND"
                + " role = 'AGENT' ORDER BY id")
        .param("office", officeId)
        .query(Long.class)
        .list();
  }

  public Map<Long, String> overrides(long officeId) {
    Map<Long, String> found = new TreeMap<>();
    jdbcClient
        .sql(
            "SELECT membership_id, staff_scope FROM office_record_scope_member WHERE office_id ="
                + " :office")
        .param("office", officeId)
        .query(
            rs -> {
              found.put(rs.getLong(1), rs.getString(2));
            });
    return found;
  }

  public void save(
      long officeId, String staffScope, Map<Long, String> members, long actor, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO office_record_scope (office_id, staff_scope, changed_by_membership_id,"
                + " changed_at, version) VALUES (:office, :scope, :actor, :now, 2) ON CONFLICT"
                + " (office_id) DO UPDATE SET staff_scope = EXCLUDED.staff_scope,"
                + " changed_by_membership_id = EXCLUDED.changed_by_membership_id, changed_at ="
                + " EXCLUDED.changed_at, version = office_record_scope.version + 1")
        .param("office", officeId)
        .param("scope", staffScope)
        .param("actor", actor)
        .param("now", Timestamp.from(now))
        .update();
    jdbcClient
        .sql("DELETE FROM office_record_scope_member WHERE office_id = :office")
        .param("office", officeId)
        .update();
    if (members.isEmpty()) {
      return;
    }
    jdbcClient
        .sql(
            "INSERT INTO office_record_scope_member (membership_id, office_id, staff_scope) SELECT"
                + " id, :office, scope FROM unnest(CAST(:ids AS bigint[]), CAST(:scopes AS"
                + " text[])) AS given(id, scope)")
        .param("office", officeId)
        .param("ids", members.keySet().toArray(Long[]::new))
        .param("scopes", members.values().toArray(String[]::new))
        .update();
  }

  public void recordChange(
      long officeId, long actor, Instant now, long version, String before, String after) {
    jdbcClient
        .sql(
            "INSERT INTO office_record_scope_history (office_id, changed_by_membership_id,"
                + " changed_at, version, before_value, after_value) VALUES (:office, :actor, :now,"
                + " :version, CAST(:before AS jsonb), CAST(:after AS jsonb))")
        .param("office", officeId)
        .param("actor", actor)
        .param("now", Timestamp.from(now))
        .param("version", version)
        .param("before", before)
        .param("after", after)
        .update();
  }

  public List<HiddenRow> hidden(long officeId, Collection<Long> members, int cap) {
    if (members.isEmpty()) {
      return List.of();
    }
    Map<String, Object> params = new HashMap<>();
    params.put("scopeOffice", officeId);
    params.put("members", members);
    params.put("cap", cap);
    return jdbcClient
        .sql(
            "SELECT m.id"
                + count(
                    Target.CUSTOMER,
                    "customer",
                    "managing_membership_id",
                    "r.deleted_at IS NULL AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE"
                        + " l.merged_customer_id = r.id)")
                + count(
                    Target.PROPERTY, "property", "managing_membership_id", "r.deleted_at IS NULL")
                + count(
                    Target.CONTRACT,
                    "contract",
                    "managing_membership_id",
                    "r.contract_status IN ('DRAFT', 'SIGNED')")
                + count(Target.TASK, "task", "assignee_membership_id", "r.status = 'TODO'")
                + count(
                    Target.VISIT,
                    "visit_coordination",
                    "manager_membership_id",
                    "r.status NOT IN ('VISIT_COMPLETED', 'VISIT_INCOMPLETE', 'CANCELLED')")
                + " FROM office_membership m WHERE m.office_id = :scopeOffice AND m.id IN"
                + " (:members) ORDER BY m.id")
        .params(params)
        .query(
            (rs, rowNum) -> {
              Map<Target, Integer> counts = new EnumMap<>(Target.class);
              for (Target target : Target.values()) {
                counts.put(target, rs.getInt(target.name().toLowerCase()));
              }
              return new HiddenRow(rs.getLong("id"), counts);
            })
        .list();
  }

  private static String count(Target target, String table, String column, String condition) {
    String unassigned =
        target == Target.PROPERTY
            ? "(SELECT 1 FROM property r WHERE r.office_id = :scopeOffice AND"
                + " r.managing_membership_id IS NULL AND "
                + condition
                + " AND "
                + RecordScopeSql.hiddenFrom(target, "r", column, "m.id")
                + " LIMIT :cap) UNION ALL "
            : "";
    return ", (SELECT count(*) FROM ("
        + unassigned
        + "SELECT 1 FROM office_membership o CROSS JOIN LATERAL (SELECT 1 FROM "
        + table
        + " r WHERE r.office_id = :scopeOffice AND r."
        + column
        + " = o.id AND "
        + condition
        + " AND "
        + RecordScopeSql.hiddenFrom(target, "r", column, "m.id")
        + " LIMIT :cap) x WHERE o.office_id = :scopeOffice AND o.id <> m.id LIMIT :cap) y) AS "
        + target.name().toLowerCase();
  }
}
