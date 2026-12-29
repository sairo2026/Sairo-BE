package com.sairo.be.domain.customer.repository;

import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.global.support.KeywordPageProbe;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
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
public class DemandMatchRepository {

  private static final String LISTED =
      "p.office_id = :officeId AND p.deleted_at IS NULL AND p.registration_stage = 'ACTIVE'";
  private static final String OPEN_OFFER = "o.status IN ('AVAILABLE','NEGOTIATING')";
  private static final String ADDRESS_WORDS =
      "' ' || lower(translate(coalesce(p.address, ''), '(),', '   '))";

  private static final String CONDITION_OF_CUSTOMER_OFFICE =
      " OR (d.office_id IS NULL AND EXISTS (SELECT FROM customer c"
          + " WHERE c.id = d.customer_id AND c.office_id = :officeId))";

  private final JdbcClient jdbcClient;

  public DemandMatchRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public record PropertyKey(Instant updatedAt, long propertyId) {}

  public record PropertyRow(
      long propertyId,
      String name,
      String address,
      String addressDetail,
      long categoryId,
      String categoryName,
      BigDecimal exclusiveArea,
      BigDecimal supplyArea,
      LocalDate moveInDate,
      boolean moveInNegotiable,
      Instant updatedAt,
      String dealType,
      Long salePrice,
      Long depositAmount,
      Long monthlyRentAmount) {

    public PropertyKey key() {
      return new PropertyKey(updatedAt, propertyId);
    }
  }

  public record DemandRow(ConditionRow condition, String categoryName, PropertyRow property) {}

  public record FinalCustomer(long customerId, String name, String phone) {}

  public record RegionWord(String word, List<String> provinceAliases) {}

  public void useCustomPlans() {
    KeywordPageProbe.useCustomPlans(jdbcClient);
  }

  public Optional<PropertyKey> propertyWindowEnd(long officeId, PropertyKey after, int window) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("skip", window - 1);
    return jdbcClient
        .sql(
            "SELECT p.updated_at, p.id FROM property p WHERE "
                + LISTED
                + after(after, params)
                + " ORDER BY p.updated_at DESC, p.id DESC OFFSET :skip LIMIT 1")
        .params(params)
        .query((rs, i) -> new PropertyKey(instant(rs, "updated_at"), rs.getLong("id")))
        .optional();
  }

  public List<PropertyRow> findProperties(
      long officeId,
      ConditionRow condition,
      List<List<RegionWord>> regions,
      PropertyKey after,
      PropertyKey through,
      int limit,
      boolean includeExcluded) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("dealType", condition.dealType());
    params.put("limit", limit);
    StringBuilder where = new StringBuilder(LISTED).append(after(after, params));
    if (through != null) {
      params.put("throughAt", OffsetDateTime.ofInstant(through.updatedAt(), ZoneOffset.UTC));
      params.put("throughId", through.propertyId());
      where.append(" AND (p.updated_at, p.id) >= (:throughAt, :throughId)");
    }
    if (condition.categoryId() != null) {
      params.put("categoryId", condition.categoryId());
      where.append(" AND p.category_id = :categoryId");
    }
    range(where, params, "o.sale_price", "price", condition.priceMin(), condition.priceMax());
    range(
        where,
        params,
        "o.deposit_amount",
        "deposit",
        condition.depositMin(),
        condition.depositMax());
    range(where, params, "o.monthly_rent_amount", "rent", condition.rentMin(), condition.rentMax());
    range(where, params, "p.exclusive_area_sqm", "area", condition.areaMin(), condition.areaMax());
    if (condition.moveInDate() != null) {
      params.put("moveInDate", condition.moveInDate());
      where.append(
          " AND (p.move_in_date IS NULL OR p.move_in_negotiable"
              + " OR p.move_in_date <= :moveInDate)");
    }
    region(where, params, regions);
    if (!includeExcluded) {
      params.put("conditionId", condition.conditionId());
      where.append(DemandMatchExclusionRepository.NOT_EXCLUDED.formatted(":conditionId"));
    }
    return jdbcClient
        .sql(
            "SELECT p.id, p.name, p.address, p.address_detail, p.category_id,"
                + " pc.name AS category_name, p.exclusive_area_sqm, p.supply_area_sqm,"
                + " p.move_in_date, p.move_in_negotiable, p.updated_at, o.deal_type, o.sale_price,"
                + " o.deposit_amount, o.monthly_rent_amount FROM property p"
                + " JOIN property_offer o ON o.property_id = p.id AND o.deal_type = :dealType AND "
                + OPEN_OFFER
                + " JOIN property_category pc ON pc.id = p.category_id WHERE "
                + where
                + " ORDER BY p.updated_at DESC, p.id DESC LIMIT :limit")
        .params(params)
        .query(DemandMatchRepository::propertyRow)
        .list();
  }

  private static String after(PropertyKey after, Map<String, Object> params) {
    if (after == null) {
      return "";
    }
    params.put("afterAt", OffsetDateTime.ofInstant(after.updatedAt(), ZoneOffset.UTC));
    params.put("afterId", after.propertyId());
    return " AND (p.updated_at, p.id) < (:afterAt, :afterId)";
  }

  private static void range(
      StringBuilder where,
      Map<String, Object> params,
      String column,
      String key,
      Object min,
      Object max) {
    if (min != null) {
      params.put(key + "Min", min);
      where.append(" AND (%s IS NULL OR %s >= :%sMin)".formatted(column, column, key));
    }
    if (max != null) {
      params.put(key + "Max", max);
      where.append(" AND (%s IS NULL OR %s <= :%sMax)".formatted(column, column, key));
    }
  }

  private static void region(
      StringBuilder where, Map<String, Object> params, List<List<RegionWord>> regions) {
    if (regions.isEmpty()) {
      return;
    }
    where.append(" AND (btrim(coalesce(p.address, '')) = ''");
    int index = 0;
    for (List<RegionWord> words : regions) {
      where.append(" OR (true");
      for (RegionWord word : words) {
        String key = "region" + index++;
        params.put(key, "% " + escapeLike(word.word()) + "%");
        where.append(" AND (").append(ADDRESS_WORDS).append(" LIKE :").append(key);
        for (String alias : word.provinceAliases()) {
          String aliasKey = "region" + index++;
          params.put(aliasKey, alias + " %");
          where.append(" OR ltrim(lower(p.address)) LIKE :").append(aliasKey);
        }
        where.append(')');
      }
      where.append(')');
    }
    where.append(')');
  }

  public boolean hasOpenOffer(long propertyId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT FROM property_offer o WHERE o.property_id = :propertyId AND "
                + OPEN_OFFER
                + ")")
        .param("propertyId", propertyId)
        .query(Boolean.class)
        .single();
  }

  public boolean hasConditionsWithoutOffice() {
    return jdbcClient
        .sql("SELECT EXISTS (SELECT FROM customer_demand_condition WHERE office_id IS NULL)")
        .query(Boolean.class)
        .single();
  }

  public Optional<Long> conditionWindowEnd(
      long officeId, Long after, int window, boolean withoutOffice) {
    return jdbcClient
        .sql(
            "SELECT d.id FROM customer_demand_condition d WHERE (d.office_id = :officeId"
                + (withoutOffice ? " OR d.office_id IS NULL" : "")
                + ") AND d.id < :after ORDER BY d.id DESC OFFSET :skip LIMIT 1")
        .param("officeId", officeId)
        .param("after", after == null ? Long.MAX_VALUE : after)
        .param("skip", window - 1)
        .query(Long.class)
        .optional();
  }

  public List<DemandRow> findConditions(
      long officeId,
      long propertyId,
      String addressWords,
      Long after,
      Long through,
      int limit,
      boolean withoutOffice,
      boolean includeExcluded) {
    return jdbcClient
        .sql(
            """
            SELECT d.id AS condition_id, d.customer_id, d.category_id AS wanted_category_id,
                   wanted.name AS wanted_category_name, d.price_min, d.price_max, d.deposit_min,
                   d.deposit_max, d.rent_min, d.rent_max, d.area_min, d.area_max,
                   d.move_in_date AS wanted_move_in_date, d.created_at,
                   p.id, p.name, p.address, p.address_detail, p.category_id,
                   pc.name AS category_name, p.exclusive_area_sqm, p.supply_area_sqm,
                   p.move_in_date, p.move_in_negotiable, p.updated_at, o.deal_type, o.sale_price,
                   o.deposit_amount, o.monthly_rent_amount
            FROM customer_demand_condition d
            JOIN property p ON p.id = :propertyId AND p.office_id = :officeId
                AND p.deleted_at IS NULL AND p.registration_stage = 'ACTIVE'
            JOIN property_offer o ON o.property_id = p.id AND o.deal_type = d.deal_type
                AND o.status IN ('AVAILABLE','NEGOTIATING')
            JOIN property_category pc ON pc.id = p.category_id
            LEFT JOIN property_category wanted ON wanted.id = d.category_id
            WHERE (d.office_id = :officeId%s) AND d.id < :after AND d.id >= :through
              AND (d.category_id IS NULL OR d.category_id = p.category_id)
              AND (o.sale_price IS NULL
                   OR (o.sale_price >= coalesce(d.price_min, o.sale_price)
                       AND o.sale_price <= coalesce(d.price_max, o.sale_price)))
              AND (o.deposit_amount IS NULL
                   OR (o.deposit_amount >= coalesce(d.deposit_min, o.deposit_amount)
                       AND o.deposit_amount <= coalesce(d.deposit_max, o.deposit_amount)))
              AND (o.monthly_rent_amount IS NULL
                   OR (o.monthly_rent_amount >= coalesce(d.rent_min, o.monthly_rent_amount)
                       AND o.monthly_rent_amount <= coalesce(d.rent_max, o.monthly_rent_amount)))
              AND (p.exclusive_area_sqm IS NULL
                   OR (p.exclusive_area_sqm >= coalesce(d.area_min, p.exclusive_area_sqm)
                       AND p.exclusive_area_sqm <= coalesce(d.area_max, p.exclusive_area_sqm)))
              AND (d.move_in_date IS NULL OR p.move_in_date IS NULL OR p.move_in_negotiable
                   OR p.move_in_date <= d.move_in_date)
              AND (:addressWords = ''
                   OR NOT EXISTS (
                       SELECT FROM customer_demand_region r WHERE r.demand_condition_id = d.id)
                   OR EXISTS (
                       SELECT FROM customer_demand_region r
                       WHERE r.demand_condition_id = d.id
                         AND NOT EXISTS (
                             SELECT FROM regexp_split_to_table(
                                 lower(btrim(r.region_name)), '\\s+') word
                             WHERE position(' ' || word IN :addressWords) = 0)))%s
            ORDER BY d.id DESC LIMIT :limit
            """
                .formatted(
                    withoutOffice ? CONDITION_OF_CUSTOMER_OFFICE : "",
                    includeExcluded
                        ? ""
                        : DemandMatchExclusionRepository.NOT_EXCLUDED.formatted("d.id")))
        .param("officeId", officeId)
        .param("propertyId", propertyId)
        .param("addressWords", addressWords)
        .param("after", after == null ? Long.MAX_VALUE : after)
        .param("through", through == null ? 0L : through)
        .param("limit", limit)
        .query(
            (rs, i) ->
                new DemandRow(
                    new ConditionRow(
                        rs.getLong("condition_id"),
                        rs.getLong("customer_id"),
                        rs.getString("deal_type"),
                        (Long) rs.getObject("wanted_category_id"),
                        (Long) rs.getObject("price_min"),
                        (Long) rs.getObject("price_max"),
                        (Long) rs.getObject("deposit_min"),
                        (Long) rs.getObject("deposit_max"),
                        (Long) rs.getObject("rent_min"),
                        (Long) rs.getObject("rent_max"),
                        rs.getBigDecimal("area_min"),
                        rs.getBigDecimal("area_max"),
                        rs.getObject("wanted_move_in_date", LocalDate.class),
                        instant(rs, "created_at")),
                    rs.getString("wanted_category_name"),
                    propertyRow(rs, i)))
        .list();
  }

  public Map<Long, FinalCustomer> findActiveFinalCustomers(
      long officeId, Collection<Long> customerIds) {
    if (customerIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, FinalCustomer> found = new HashMap<>();
    jdbcClient
        .sql(
            """
            WITH RECURSIVE chain(origin, id) AS (
                SELECT c.id, c.id FROM customer c WHERE c.office_id = :officeId AND c.id IN (:ids)
                UNION
                SELECT chain.origin, target.id FROM chain
                JOIN customer_merge_log edge ON edge.merged_customer_id = chain.id
                JOIN customer target ON target.id = edge.primary_customer_id
                    AND target.office_id = :officeId
            )
            SELECT chain.origin, c.id, c.name, c.phone FROM chain
            JOIN customer c ON c.id = chain.id
            WHERE c.deleted_at IS NULL
              AND NOT EXISTS (
                  SELECT FROM customer_merge_log edge WHERE edge.merged_customer_id = chain.id)
            """)
        .param("officeId", officeId)
        .param("ids", customerIds)
        .query(
            (rs, i) ->
                Map.entry(
                    rs.getLong("origin"),
                    new FinalCustomer(
                        rs.getLong("id"), rs.getString("name"), rs.getString("phone"))))
        .list()
        .forEach(entry -> found.put(entry.getKey(), entry.getValue()));
    return found;
  }

  private static PropertyRow propertyRow(ResultSet rs, int rowNum) throws SQLException {
    return new PropertyRow(
        rs.getLong("id"),
        rs.getString("name"),
        rs.getString("address"),
        rs.getString("address_detail"),
        rs.getLong("category_id"),
        rs.getString("category_name"),
        rs.getBigDecimal("exclusive_area_sqm"),
        rs.getBigDecimal("supply_area_sqm"),
        rs.getObject("move_in_date", LocalDate.class),
        rs.getBoolean("move_in_negotiable"),
        instant(rs, "updated_at"),
        rs.getString("deal_type"),
        (Long) rs.getObject("sale_price"),
        (Long) rs.getObject("deposit_amount"),
        (Long) rs.getObject("monthly_rent_amount"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    return rs.getObject(column, OffsetDateTime.class).toInstant();
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }
}
