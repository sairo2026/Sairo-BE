package com.sairo.be.domain.customer.repository;

import static com.sairo.be.domain.property.repository.PropertyReadRepository.OPEN_OFFER;

import com.sairo.be.domain.customer.repository.CustomerReadRepository.ConditionRow;
import com.sairo.be.domain.property.service.PropertySearchRegion;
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
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class DemandMatchRepository {

  private static final String LISTED =
      "p.office_id = :officeId AND p.deleted_at IS NULL AND p.registration_stage = 'ACTIVE'";
  private static final String SPACES =
      "\t\n\13\f\r\u0085\u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007"
          + "\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000";
  private static final String WORD_BREAKS = "()," + SPACES;
  private static final String ADDRESS_WORDS =
      """
       CROSS JOIN LATERAL (
          SELECT lower(translate(coalesce(p.address, ''), '%s', '%s')) AS spelled OFFSET 0) written
       CROSS JOIN LATERAL (
          SELECT ' ' || written.spelled || CASE split_part(ltrim(written.spelled), ' ', 1)%s
              ELSE '' END AS words OFFSET 0) place
      """
          .formatted(WORD_BREAKS, " ".repeat(WORD_BREAKS.length()), provinceNames());
  private static final String REGION_MATCHES =
      """
      (btrim(place.words) = '' OR coalesce((
          SELECT bool_or(NOT EXISTS (
              SELECT FROM regexp_split_to_table(
                  lower(btrim(translate(region.name, '%s', '%s'))), ' +') word
              WHERE position(' ' || word IN place.words) = 0))
          FROM unnest(ARRAY(
              SELECT r.region_name FROM customer_demand_region r
              WHERE r.demand_condition_id = %%s)) region(name)), true))
      """
          .formatted(SPACES, " ".repeat(SPACES.length()));
  // 조건마다 같은 매물과 분류를 다시 읽지 않도록 대상 매물의 열린 거래만 먼저 구한다.
  private static final String MATCHED_PROPERTY =
      """
      WITH target AS MATERIALIZED (
          SELECT p.id, p.name, p.address, p.address_detail, p.category_id,
                 pc.name AS category_name, p.exclusive_area_sqm, p.supply_area_sqm,
                 p.move_in_date, p.move_in_negotiable, p.updated_at, o.deal_type,
                 o.sale_price, o.deposit_amount, o.monthly_rent_amount
          FROM property p
          JOIN property_category pc ON pc.id = p.category_id
          JOIN property_offer o ON o.property_id = p.id AND %s
          WHERE p.id = :propertyId AND %s
      )
      """
          .formatted(OPEN_OFFER, LISTED);
  private static final String CONDITION_MATCHES =
      """
      d.ended_at IS NULL AND d.deleted_at IS NULL
      AND (d.category_id IS NULL OR d.category_id = p.category_id)
      AND (p.sale_price IS NULL
           OR (p.sale_price >= coalesce(d.price_min, p.sale_price)
           AND p.sale_price <= coalesce(d.price_max, p.sale_price)))
      AND (p.deposit_amount IS NULL
           OR (p.deposit_amount >= coalesce(d.deposit_min, p.deposit_amount)
           AND p.deposit_amount <= coalesce(d.deposit_max, p.deposit_amount)))
      AND (p.monthly_rent_amount IS NULL
           OR (p.monthly_rent_amount >= coalesce(d.rent_min, p.monthly_rent_amount)
           AND p.monthly_rent_amount <= coalesce(d.rent_max, p.monthly_rent_amount)))
      AND (p.exclusive_area_sqm IS NULL
           OR (p.exclusive_area_sqm >= coalesce(d.area_min, p.exclusive_area_sqm)
           AND p.exclusive_area_sqm <= coalesce(d.area_max, p.exclusive_area_sqm)))
      AND (d.move_in_date IS NULL OR p.move_in_date IS NULL OR p.move_in_negotiable
           OR p.move_in_date <= d.move_in_date)
      AND %s
      """
          .formatted(REGION_MATCHES.formatted("d.id"));

  private static final String OFFICE_CONDITIONS =
      "(SELECT filled.* FROM customer_demand_condition filled WHERE filled.office_id = :officeId)";
  private static final String OFFICE_CONDITIONS_WITH_UNFILLED =
      "(SELECT filled.* FROM customer_demand_condition filled WHERE filled.office_id = :officeId"
          + " UNION ALL SELECT unfilled.* FROM customer c"
          + " JOIN customer_demand_condition unfilled ON unfilled.customer_id = c.id"
          + " AND unfilled.office_id IS NULL WHERE c.office_id = :officeId)";

  private final JdbcClient jdbcClient;

  public DemandMatchRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  private static String provinceNames() {
    return PropertySearchRegion.provinces().stream()
        .flatMap(
            names ->
                names.stream()
                    .map(name -> " WHEN '" + name + "' THEN ' " + String.join(" ", names) + "'"))
        .collect(Collectors.joining());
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
      Long monthlyRentAmount,
      boolean addressKnown) {

    public PropertyKey key() {
      return new PropertyKey(updatedAt, propertyId);
    }
  }

  public record DemandRow(ConditionRow condition, String categoryName, PropertyRow property) {}

  public record FinalCustomer(
      long customerId, String name, String phone, long managingMembershipId) {}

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
    params.put("conditionId", condition.conditionId());
    where.append(" AND ").append(REGION_MATCHES.formatted(":conditionId"));
    if (!includeExcluded) {
      where.append(DemandMatchExclusionRepository.NOT_EXCLUDED.formatted(":conditionId", "p.id"));
    }
    return jdbcClient
        .sql(
            "SELECT p.id, p.name, p.address, p.address_detail, p.category_id,"
                + " pc.name AS category_name, p.exclusive_area_sqm, p.supply_area_sqm,"
                + " p.move_in_date, p.move_in_negotiable, p.updated_at, o.deal_type, o.sale_price,"
                + " o.deposit_amount, o.monthly_rent_amount,"
                + " btrim(place.words) <> '' AS address_known FROM property p"
                + ADDRESS_WORDS
                + " CROSS JOIN LATERAL (SELECT o.* FROM property_offer o WHERE o.property_id = p.id"
                + " AND o.deal_type = :dealType AND "
                + OPEN_OFFER
                + " OFFSET 0) o JOIN property_category pc ON pc.id = p.category_id WHERE "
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

  public boolean hasOpenOffer(long officeId, long propertyId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT FROM property_offer o WHERE o.property_id = :propertyId AND "
                + OPEN_OFFER
                + ")")
        .param("officeId", officeId)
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

  private static String conditions(boolean withoutOffice) {
    return withoutOffice ? OFFICE_CONDITIONS_WITH_UNFILLED : OFFICE_CONDITIONS;
  }

  public Optional<Long> conditionWindowEnd(
      long officeId, Long after, int window, boolean withoutOffice) {
    return jdbcClient
        .sql(
            "SELECT d.id FROM "
                + conditions(withoutOffice)
                + " d WHERE d.id < :after ORDER BY d.id DESC OFFSET :skip LIMIT 1")
        .param("officeId", officeId)
        .param("after", after == null ? Long.MAX_VALUE : after)
        .param("skip", window - 1)
        .query(Long.class)
        .optional();
  }

  public List<DemandRow> findConditions(
      long officeId,
      long propertyId,
      Long after,
      Long through,
      int limit,
      boolean withoutOffice,
      boolean includeExcluded) {
    // 희망 분류는 미지정이거나 매물과 같은 번호일 때만 매칭된다. 미지정이면 이름도 비워 둔다.
    return jdbcClient
        .sql(
            """
            %s
            SELECT d.id AS condition_id, d.customer_id, d.category_id AS wanted_category_id,
                   CASE WHEN d.category_id = p.category_id THEN p.category_name END
                       AS wanted_category_name,
                   d.price_min, d.price_max, d.deposit_min, d.deposit_max, d.rent_min, d.rent_max,
                   d.area_min, d.area_max, d.move_in_date AS wanted_move_in_date, d.created_at,
                   p.id, p.name, p.address, p.address_detail, p.category_id, p.category_name,
                   p.exclusive_area_sqm, p.supply_area_sqm, p.move_in_date, p.move_in_negotiable,
                   p.updated_at, p.deal_type, p.sale_price, p.deposit_amount, p.monthly_rent_amount,
                   btrim(place.words) <> '' AS address_known
            FROM %s d JOIN target p ON p.deal_type = d.deal_type
            %s
            WHERE d.id < :after AND d.id >= :through AND %s
            ORDER BY d.id DESC LIMIT :limit
            """
                .formatted(
                    MATCHED_PROPERTY,
                    conditions(withoutOffice),
                    ADDRESS_WORDS,
                    includeExcluded
                        ? CONDITION_MATCHES
                        : CONDITION_MATCHES
                            + DemandMatchExclusionRepository.NOT_EXCLUDED.formatted(
                                "d.id", "p.id")))
        .param("officeId", officeId)
        .param("propertyId", propertyId)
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
                        instant(rs, "created_at"),
                        null,
                        null),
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
            SELECT chain.origin, c.id, c.name, c.phone, c.managing_membership_id FROM chain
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
                        rs.getLong("id"),
                        rs.getString("name"),
                        rs.getString("phone"),
                        rs.getLong("managing_membership_id"))))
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
        (Long) rs.getObject("monthly_rent_amount"),
        rs.getBoolean("address_known"));
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    return rs.getObject(column, OffsetDateTime.class).toInstant();
  }
}
