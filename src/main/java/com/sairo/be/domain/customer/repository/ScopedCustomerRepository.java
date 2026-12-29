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
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ScopedCustomerRepository {

  private static final String FAMILY =
      "WITH RECURSIVE family(id) AS (SELECT c.id UNION SELECT edge.merged_customer_id FROM family"
          + " JOIN customer_merge_log edge ON edge.primary_customer_id = family.id AND"
          + " edge.merged_office_id = :scopeOffice) SELECT 1 FROM family ";

  private final JdbcClient jdbcClient;

  public ScopedCustomerRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<ListRow> rows(
      long officeId, long membershipId, ListFilter filter, Seek seek, int limit, long offset) {
    Map<String, Object> params = new HashMap<>();
    String where = where(officeId, membershipId, filter, params);
    String order =
        seek != null
            ? seek.orderBy("c.id")
            : filter.sort() == null
                ? "c.updated_at DESC, c.id DESC"
                : filter.sort().orderBy("c.id");
    if (seek != null) {
      seek.bind(params);
    }
    params.put("limit", limit);
    params.put("offset", offset);
    return jdbcClient
        .sql(
            "SELECT c.id, c.office_id, c.name, c.is_corporation, c.phone, c.deleted_at,"
                + " c.created_at, c.updated_at, c.version FROM customer c"
                + where
                + (seek == null ? "" : seek.predicate("c.id"))
                + " ORDER BY "
                + order
                + " LIMIT :limit OFFSET :offset")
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
    String where = where(officeId, membershipId, filter, params);
    params.put("probe", limit + 1);
    return jdbcClient
        .sql("SELECT count(*) FROM (SELECT 1 FROM customer c" + where + " LIMIT :probe) counted")
        .params(params)
        .query(Long.class)
        .single();
  }

  private static String where(
      long officeId, long membershipId, ListFilter filter, Map<String, Object> params) {
    RecordScopeSql.bind(params, officeId, membershipId);
    StringBuilder where =
        new StringBuilder(" WHERE c.office_id = :scopeOffice AND c.id IN ")
            .append(RecordScopeSql.visibleCustomers())
            .append(" AND NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE")
            .append(" l.merged_customer_id = c.id) AND c.deleted_at IS ")
            .append(filter.archived() ? "NOT NULL" : "NULL");
    if (filter.keyword() != null) {
      params.put("keyword", "%" + like(filter.keyword().toLowerCase()) + "%");
      String digits = filter.keyword().replaceAll("\\D", "");
      String phone = "";
      if (!digits.isEmpty()) {
        params.put("digits", "%" + digits + "%");
        phone =
            " OR regexp_replace(coalesce(m.phone, ''), '\\D', '', 'g') LIKE :digits OR"
                + " regexp_replace(coalesce(m.secondary_phone, ''), '\\D', '', 'g') LIKE :digits";
      }
      where
          .append(" AND EXISTS (")
          .append(FAMILY)
          .append("JOIN customer m ON m.id = family.id AND m.office_id = :scopeOffice WHERE")
          .append(" lower(m.name) LIKE :keyword ESCAPE '\\' OR lower(coalesce(m.phone, '')) LIKE")
          .append(" :keyword ESCAPE '\\'")
          .append(phone)
          .append(")");
    }
    if (filter.role() != null) {
      where.append(
          switch (filter.role()) {
            case "DEMAND" -> " AND " + demand();
            case "OWNER", "OCCUPANT" -> " AND " + party(" = '" + filter.role() + "'");
            default -> " AND NOT " + demand() + " AND NOT " + party(" IN ('OWNER', 'OCCUPANT')");
          });
    }
    return where.toString();
  }

  private static String demand() {
    return "EXISTS (" + FAMILY + "JOIN customer_demand_condition d ON d.customer_id = family.id)";
  }

  private static String party(String role) {
    return "EXISTS ("
        + FAMILY
        + "JOIN property_owner_occupant oo ON oo.customer_id = family.id WHERE oo.role"
        + role
        + ")";
  }

  private static String like(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
