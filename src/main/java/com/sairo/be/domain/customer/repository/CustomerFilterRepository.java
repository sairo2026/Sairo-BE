package com.sairo.be.domain.customer.repository;

import com.sairo.be.global.support.ListSort;
import com.sairo.be.global.support.SliceCursor;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class CustomerFilterRepository {

  public record Filter(
      long officeId,
      Long managerId,
      String role,
      String dealType,
      Long categoryId,
      String region,
      Long budgetMin,
      Long budgetMax,
      String keyword,
      boolean archived) {

    boolean demand() {
      return dealType != null
          || categoryId != null
          || region != null
          || budgetMin != null
          || budgetMax != null;
    }
  }

  public record Position(Instant at, long id) {}

  public record FilterRow(
      long id,
      String name,
      boolean corporation,
      String phone,
      long managerId,
      Instant deletedAt,
      Instant createdAt,
      Instant updatedAt,
      long version) {}

  private static final String MEMBERS =
      """
      WITH RECURSIVE m(id) AS (
          SELECT child.id FROM customer_merge_log l
          CROSS JOIN LATERAL (
              SELECT c.id FROM customer c
              WHERE c.id = l.merged_customer_id AND c.office_id = :office OFFSET 0) child
          WHERE l.primary_customer_id = s.id
          UNION
          SELECT child.id FROM m
          JOIN customer_merge_log l ON l.primary_customer_id = m.id
          CROSS JOIN LATERAL (
              SELECT c.id FROM customer c
              WHERE c.id = l.merged_customer_id AND c.office_id = :office OFFSET 0) child
      )
      """;

  private final JdbcClient jdbcClient;

  public CustomerFilterRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<FilterRow> find(Filter filter, ListSort sort, Position after, int budget, int limit) {
    Map<String, Object> params = params(filter, after);
    params.put("budget", budget);
    params.put("limit", limit);
    return jdbcClient
        .sql(
            "SELECT s.* FROM (SELECT c.id, c.name, c.is_corporation, c.phone, c.secondary_phone,"
                + " c.managing_membership_id, c.deleted_at, c.created_at, c.updated_at, c.version"
                + scan(filter, sort, after)
                + " LIMIT :budget) s WHERE NOT EXISTS (SELECT 1 FROM customer_merge_log l WHERE"
                + " l.merged_customer_id = s.id)"
                + conditions(filter, params)
                + order(sort, "s")
                + " LIMIT :limit")
        .params(params)
        .query(
            (rs, rowNum) ->
                new FilterRow(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getBoolean("is_corporation"),
                    rs.getString("phone"),
                    rs.getLong("managing_membership_id"),
                    instant(rs.getTimestamp("deleted_at")),
                    instant(rs.getTimestamp("created_at")),
                    instant(rs.getTimestamp("updated_at")),
                    rs.getLong("version")))
        .list();
  }

  public Optional<Position> scanEnd(Filter filter, ListSort sort, Position after, int budget) {
    Map<String, Object> params = params(filter, after);
    params.put("skip", budget - 1);
    List<Position> ends =
        jdbcClient
            .sql(
                "SELECT "
                    + sort.column()
                    + ", c.id"
                    + scan(filter, sort, after)
                    + " OFFSET :skip LIMIT 2")
            .params(params)
            .query((rs, rowNum) -> new Position(rs.getTimestamp(1).toInstant(), rs.getLong(2)))
            .list();
    return ends.size() > 1 ? Optional.of(ends.getFirst()) : Optional.empty();
  }

  public boolean anyCustomer(long officeId, boolean archived) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT 1 FROM customer c WHERE c.office_id = :office AND c.deleted_at"
                + (archived ? " IS NOT NULL)" : " IS NULL)"))
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  private static String order(ListSort sort, String alias) {
    String direction = sort.descending() ? " DESC" : " ASC";
    return " ORDER BY "
        + alias
        + "."
        + SliceCursor.columnKey(sort.column())
        + direction
        + ", "
        + alias
        + ".id"
        + direction;
  }

  private static String scan(Filter filter, ListSort sort, Position after) {
    return " FROM customer c WHERE c.office_id = :office AND c.deleted_at"
        + (filter.archived() ? " IS NOT NULL" : " IS NULL")
        + (filter.managerId() == null ? "" : " AND c.managing_membership_id = :manager")
        + (after == null
            ? ""
            : " AND ("
                + sort.column()
                + ", c.id) "
                + (sort.descending() ? "<" : ">")
                + " (:afterAt, :afterId)")
        + order(sort, "c");
  }

  private static Map<String, Object> params(Filter filter, Position after) {
    Map<String, Object> params = new HashMap<>();
    params.put("office", filter.officeId());
    if (filter.managerId() != null) {
      params.put("manager", filter.managerId());
    }
    if (after != null) {
      params.put("afterAt", Timestamp.from(after.at()));
      params.put("afterId", after.id());
    }
    return params;
  }

  private static String conditions(Filter filter, Map<String, Object> params) {
    StringBuilder sql = new StringBuilder();
    if (filter.keyword() != null) {
      params.put("keyword", like(filter.keyword().toLowerCase()));
      sql.append(
          " AND (lower(s.name) LIKE :keyword ESCAPE '\\' OR s.phone LIKE :keyword ESCAPE '\\' OR"
              + " s.secondary_phone LIKE :keyword ESCAPE '\\'");
      String digits = filter.keyword().replaceAll("\\D", "");
      if (digits.length() >= 3) {
        params.put("digits", "%" + digits + "%");
        sql.append(
            " OR regexp_replace(coalesce(s.phone, ''), '\\D', '', 'g') LIKE :digits OR"
                + " regexp_replace(coalesce(s.secondary_phone, ''), '\\D', '', 'g') LIKE :digits");
      }
      sql.append(")");
    }
    if ("OWNER".equals(filter.role()) || "OCCUPANT".equals(filter.role())) {
      params.put("role", filter.role());
      sql.append(related("property_owner_occupant o", "o.customer_id", "o.role = :role"));
    }
    if (filter.demand() || "DEMAND".equals(filter.role())) {
      sql.append(
          related("customer_demand_condition d", "d.customer_id", demandCondition(filter, params)));
    }
    return sql.toString();
  }

  private static String related(String table, String customerColumn, String condition) {
    return " AND (EXISTS (SELECT 1 FROM "
        + table
        + " WHERE "
        + customerColumn
        + " = s.id AND "
        + condition
        + ") OR EXISTS ("
        + MEMBERS
        + " SELECT 1 FROM m JOIN "
        + table
        + " ON "
        + customerColumn
        + " = m.id WHERE "
        + condition
        + "))";
  }

  private static String demandCondition(Filter filter, Map<String, Object> params) {
    StringBuilder sql = new StringBuilder("d.deleted_at IS NULL");
    if (filter.demand()) {
      sql.append(" AND d.ended_at IS NULL");
    }
    if (filter.dealType() != null) {
      params.put("dealType", filter.dealType());
      sql.append(" AND d.deal_type = :dealType");
    }
    if (filter.categoryId() != null) {
      params.put("category", filter.categoryId());
      sql.append(" AND d.category_id = :category");
    }
    if (filter.region() != null) {
      params.put("region", like(filter.region()));
      sql.append(
          " AND EXISTS (SELECT 1 FROM customer_demand_region r WHERE r.demand_condition_id = d.id"
              + " AND r.region_name LIKE :region ESCAPE '\\')");
    }
    if (filter.budgetMin() != null) {
      params.put("budgetMin", filter.budgetMin());
      sql.append(
          " AND coalesce(CASE d.deal_type WHEN 'SALE' THEN d.price_max ELSE d.deposit_max END,"
              + " 9223372036854775807) >= :budgetMin");
    }
    if (filter.budgetMax() != null) {
      params.put("budgetMax", filter.budgetMax());
      sql.append(
          " AND coalesce(CASE d.deal_type WHEN 'SALE' THEN d.price_min ELSE d.deposit_min END, 0)"
              + " <= :budgetMax");
    }
    return sql.toString();
  }

  private static String like(String value) {
    return "%" + value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }
}
