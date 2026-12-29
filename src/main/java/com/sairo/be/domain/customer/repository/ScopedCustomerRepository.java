package com.sairo.be.domain.customer.repository;

import com.sairo.be.domain.customer.repository.CustomerReadRepository.ListFilter;
import com.sairo.be.domain.customer.repository.CustomerReadRepository.ListRow;
import com.sairo.be.global.security.scope.RecordScopeSql;
import com.sairo.be.global.support.Seek;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ScopedCustomerRepository {

  private static final String COLUMNS =
      "c.id, c.office_id, c.name, c.is_corporation, c.phone, c.deleted_at, c.created_at,"
          + " c.updated_at, c.version";
  private static final String MANAGED = "c.managing_membership_id = :scopeMember";
  private static final String SHARED =
      "c.id IN (SELECT ws.target_id FROM work_share ws WHERE ws.office_id = :scopeOffice AND"
          + " ws.membership_id = :scopeMember AND ws.target_type = 'CUSTOMER')";
  private static final String FAMILY =
      "WITH RECURSIVE family(id) AS (SELECT c.id UNION SELECT edge.merged_customer_id FROM family"
          + " JOIN customer_merge_log edge ON edge.primary_customer_id = family.id AND"
          + " edge.merged_office_id = :scopeOffice) SELECT 1 FROM family ";
  private static final String HAS_MERGED =
      "EXISTS (SELECT 1 FROM customer_merge_log own WHERE own.primary_customer_id = c.id AND"
          + " own.merged_office_id = :scopeOffice)";

  private final JdbcClient jdbcClient;

  public ScopedCustomerRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<ListRow> rows(
      long officeId, long membershipId, ListFilter filter, Seek seek, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    List<String> branches = branches(officeId, membershipId, filter, params);
    String order =
        seek != null
            ? seek.orderBy("c.id")
            : filter.sort() == null
                ? "c.updated_at DESC, c.id DESC"
                : filter.sort().orderBy("c.id");
    if (seek != null) {
      seek.bind(params);
    }
    params.put("reach", offset + limit);
    params.put("limit", limit);
    params.put("offset", offset);
    String tail =
        (seek == null ? "" : seek.predicate("c.id")) + " ORDER BY " + order + " LIMIT :reach)";
    return jdbcClient
        .sql(
            branches.stream()
                .map(where -> "(SELECT " + COLUMNS + " FROM customer c" + where + tail)
                .collect(
                    Collectors.joining(
                        " UNION ALL ",
                        "SELECT * FROM (",
                        ") c ORDER BY " + order + " LIMIT :limit OFFSET :offset")))
        .params(params)
        .query(
            (rs, i) ->
                new ListRow(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getString("name"),
                    rs.getBoolean("is_corporation"),
                    rs.getString("phone"),
                    instant(rs, "deleted_at"),
                    instant(rs, "created_at"),
                    instant(rs, "updated_at"),
                    rs.getLong("version")))
        .list();
  }

  public long count(long officeId, long membershipId, ListFilter filter, long limit) {
    Map<String, Object> params = new HashMap<>();
    List<String> branches = branches(officeId, membershipId, filter, params);
    params.put("probe", limit + 1);
    return jdbcClient
        .sql(
            branches.stream()
                .map(where -> "(SELECT 1 FROM customer c" + where + " LIMIT :probe)")
                .collect(
                    Collectors.joining(
                        " UNION ALL ",
                        "SELECT count(*) FROM (SELECT 1 FROM (",
                        ") found LIMIT :probe) counted")))
        .params(params)
        .query(Long.class)
        .single();
  }

  private static List<String> branches(
      long officeId, long membershipId, ListFilter filter, Map<String, Object> params) {
    RecordScopeSql.bind(params, officeId, membershipId);
    String base =
        " WHERE c.office_id = :scopeOffice AND c.deleted_at IS "
            + (filter.archived() ? "NOT NULL" : "NULL")
            + " AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id ="
            + " c.id)"
            + role(filter.role());
    String managed = base + " AND " + MANAGED;
    String shared = base + " AND NOT (" + MANAGED + ") AND " + SHARED;
    if (filter.keyword() == null) {
      return List.of(managed, shared);
    }
    params.put("keyword", "%" + like(filter.keyword().toLowerCase()) + "%");
    String digits = filter.keyword().replaceAll("\\D", "");
    if (!digits.isEmpty()) {
      params.put("digits", "%" + digits + "%");
    }
    String direct = " AND " + matches("c", !digits.isEmpty());
    String merged =
        base
            + " AND ("
            + MANAGED
            + " OR "
            + SHARED
            + ") AND NOT "
            + matches("c", !digits.isEmpty())
            + " AND c.id IN (WITH RECURSIVE up(id) AS (SELECT l.primary_customer_id FROM"
            + " customer_merge_log l JOIN customer m ON m.id = l.merged_customer_id AND"
            + " m.office_id = :scopeOffice WHERE l.office_id = :scopeOffice AND"
            + " l.merged_office_id = :scopeOffice AND "
            + matches("m", !digits.isEmpty())
            + " UNION SELECT edge.primary_customer_id FROM up JOIN customer_merge_log edge ON"
            + " edge.merged_customer_id = up.id AND edge.merged_office_id = :scopeOffice) SELECT"
            + " id FROM up)";
    return List.of(managed + direct, shared + direct, merged);
  }

  private static String matches(String alias, boolean digits) {
    String phone =
        digits
            ? " OR regexp_replace(coalesce(%1$s.phone, ''), '\\D', '', 'g') LIKE :digits OR"
                + " regexp_replace(coalesce(%1$s.secondary_phone, ''), '\\D', '', 'g') LIKE"
                + " :digits"
            : "";
    return ("(lower(%1$s.name) LIKE :keyword ESCAPE '\\' OR lower(coalesce(%1$s.phone, '')) LIKE"
            + " :keyword ESCAPE '\\'"
            + phone
            + ")")
        .formatted(alias);
  }

  private static String role(String role) {
    if (role == null) {
      return "";
    }
    return switch (role) {
      case "DEMAND" -> " AND " + demand();
      case "OWNER", "OCCUPANT" -> " AND " + party(" = '" + role + "'");
      default -> " AND NOT " + demand() + " AND NOT " + party(" IN ('OWNER', 'OCCUPANT')");
    };
  }

  private static String demand() {
    return "(EXISTS (SELECT 1 FROM customer_demand_condition d WHERE d.customer_id = c.id) OR ("
        + HAS_MERGED
        + " AND EXISTS ("
        + FAMILY
        + "JOIN customer_demand_condition d ON d.customer_id = family.id)))";
  }

  private static String party(String role) {
    return "(EXISTS (SELECT 1 FROM property_owner_occupant oo WHERE oo.customer_id = c.id AND"
        + " oo.role"
        + role
        + ") OR ("
        + HAS_MERGED
        + " AND EXISTS ("
        + FAMILY
        + "JOIN property_owner_occupant oo ON oo.customer_id = family.id WHERE oo.role"
        + role
        + ")))";
  }

  private static String like(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
