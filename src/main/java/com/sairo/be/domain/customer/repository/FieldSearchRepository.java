package com.sairo.be.domain.customer.repository;

import com.sairo.be.domain.property.repository.UnitSpelling;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class FieldSearchRepository {

  private static final String DETAIL_KEY =
      "lower(regexp_replace(coalesce(p.address_detail, ''), '\\s+', '', 'g'))";
  private static final String CURRENT_LINK =
      "oo.start_date <= :today AND (oo.end_date IS NULL OR oo.end_date >= :today)";
  private static final int INDEXED_WORD_LENGTH = 3;
  private static final int SHORT_NUMBER_LENGTH = 2;

  private final JdbcClient jdbcClient;

  public FieldSearchRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public record PropertyRow(
      long propertyId,
      String name,
      String address,
      String addressDetail,
      String buildingName,
      String registrationStage,
      BigDecimal exclusiveArea) {}

  public record PersonLink(long propertyId, long customerId, String role) {}

  public record PropertyLink(
      long customerId, long propertyId, String name, String addressDetail, String role) {}

  public record ContractRow(
      long contractId,
      long propertyId,
      String propertyName,
      String addressDetail,
      String dealType,
      String contractStatus,
      LocalDate signedDate,
      LocalDate leaseEndDate,
      boolean assigned,
      String sellerLandlordName,
      String buyerTenantName) {}

  public void limitTime(long millis) {
    jdbcClient
        .sql(
            "SELECT set_config('statement_timeout', :timeout, true),"
                + " set_config('plan_cache_mode', 'force_custom_plan', true)")
        .param("timeout", millis + "ms")
        .query((rs, i) -> rs.getString(1))
        .single();
  }

  public List<Long> findByWordsAndUnit(
      long officeId, List<String> words, String dong, String ho, int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("limit", limit);
    StringBuilder where = new StringBuilder("p.office_id = :officeId AND p.deleted_at IS NULL");
    int index = 0;
    boolean indexed = false;
    for (String word : words) {
      String key = "word" + index++;
      params.put(key, "%" + escapeLike(word) + "%");
      indexed |= word.length() >= INDEXED_WORD_LENGTH;
      where.append(
          (" AND (lower(p.name) LIKE :%s OR lower(coalesce(p.address, '')) LIKE :%s"
                  + " OR lower(p.building_name) LIKE :%s)")
              .formatted(key, key, key));
    }
    if (dong != null || ho != null) {
      params.put("unitPattern", UnitSpelling.pattern(dong, ho));
      where.append(" AND ((").append(unitLike(dong, ho, words.isEmpty(), params)).append(") AND ");
      where.append(UnitSpelling.matches("p.address_detail"));
      if (dong != null && !indexed) {
        params.put("unitDong", "%" + dong + "동%");
      }
      if (dong != null || indexed) {
        for (String column : List.of("p.name", "p.building_name")) {
          where.append(" OR (").append(UnitSpelling.matches(column));
          where.append(indexed ? ")" : " AND lower(" + column + ") LIKE :unitDong)");
        }
      }
      where.append(')');
    }
    return jdbcClient
        .sql(
            "WITH matched AS MATERIALIZED (SELECT p.id, p.updated_at FROM property p WHERE "
                + where
                + ") SELECT id FROM matched ORDER BY updated_at DESC, id DESC LIMIT :limit")
        .params(params)
        .query(Long.class)
        .list();
  }

  private static String unitLike(
      String dong, String ho, boolean alone, Map<String, Object> params) {
    if (dong == null) {
      if (alone && ho.length() == SHORT_NUMBER_LENGTH) {
        params.put("unitNumber", "%" + ho + "호%");
        params.put("unitEnd", "%" + ho);
        return DETAIL_KEY + " LIKE :unitNumber OR " + DETAIL_KEY + " LIKE :unitEnd";
      }
      params.put("unitNumber", "%" + ho + "%");
      return DETAIL_KEY + " LIKE :unitNumber";
    }
    params.put("unitNamed", "%" + dong + "동%" + (ho == null ? "" : ho + "%"));
    params.put("unitDashed", "%" + dong + "-%" + (ho == null ? "" : ho + "%"));
    return DETAIL_KEY + " LIKE :unitNamed OR " + DETAIL_KEY + " LIKE :unitDashed";
  }

  public List<Long> findByLastDigits(long officeId, String digits, String name, int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("digits", "%" + digits);
    params.put("limit", limit);
    String nameMatch = "";
    if (name != null) {
      params.put("name", "%" + escapeLike(name) + "%");
      nameMatch = " AND lower(c.name) LIKE :name";
    }
    return jdbcClient
        .sql(
            "SELECT id FROM (SELECT c.id, c.updated_at FROM customer c"
                + " WHERE c.office_id = :officeId AND c.deleted_at IS NULL"
                + " AND regexp_replace(coalesce(c.phone, ''), '\\D', '', 'g') LIKE :digits"
                + nameMatch
                + " UNION SELECT c.id, c.updated_at FROM customer c"
                + " WHERE c.office_id = :officeId AND c.deleted_at IS NULL"
                + " AND regexp_replace(coalesce(c.secondary_phone, ''), '\\D', '', 'g')"
                + " LIKE :digits"
                + nameMatch
                + ") matched ORDER BY updated_at DESC, id DESC LIMIT :limit")
        .params(params)
        .query(Long.class)
        .list();
  }

  public Map<Long, PropertyRow> findProperties(long officeId, Collection<Long> ids) {
    Map<Long, PropertyRow> rows = new HashMap<>();
    if (ids.isEmpty()) {
      return rows;
    }
    jdbcClient
        .sql(
            "SELECT id, name, address, address_detail, building_name, registration_stage,"
                + " exclusive_area_sqm"
                + " FROM property WHERE office_id = :officeId AND deleted_at IS NULL"
                + " AND id IN (:ids)")
        .param("officeId", officeId)
        .param("ids", ids)
        .query(
            (rs, i) ->
                new PropertyRow(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("address"),
                    rs.getString("address_detail"),
                    rs.getString("building_name"),
                    rs.getString("registration_stage"),
                    rs.getBigDecimal("exclusive_area_sqm")))
        .list()
        .forEach(row -> rows.put(row.propertyId(), row));
    return rows;
  }

  public Set<Long> findListed(long officeId, Collection<Long> ids) {
    if (ids.isEmpty()) {
      return Set.of();
    }
    return new HashSet<>(
        jdbcClient
            .sql(
                "SELECT id FROM property WHERE office_id = :officeId AND deleted_at IS NULL"
                    + " AND id IN (:ids)")
            .param("officeId", officeId)
            .param("ids", ids)
            .query(Long.class)
            .list());
  }

  public List<PersonLink> findPeople(Collection<Long> propertyIds, LocalDate today, int limit) {
    if (propertyIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            "SELECT p.id AS property_id, link.customer_id, link.role FROM property p"
                + " CROSS JOIN LATERAL (SELECT oo.customer_id, oo.role, oo.start_date, oo.id"
                + " FROM property_owner_occupant oo WHERE oo.property_id = p.id AND "
                + CURRENT_LINK
                + " ORDER BY oo.start_date DESC, oo.id LIMIT :limit) link WHERE p.id IN (:ids)"
                + " ORDER BY p.id, link.start_date DESC, link.id")
        .param("ids", propertyIds)
        .param("today", today)
        .param("limit", limit)
        .query(
            (rs, i) ->
                new PersonLink(
                    rs.getLong("property_id"), rs.getLong("customer_id"), rs.getString("role")))
        .list();
  }

  public List<PropertyLink> findLinkedProperties(
      long officeId, Collection<Long> customerIds, LocalDate today, int limit) {
    if (customerIds.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            WITH RECURSIVE members(root, id) AS (
                SELECT c.id, c.id FROM customer c
                WHERE c.office_id = :officeId AND c.id IN (:ids)
                UNION
                SELECT members.root, child.id FROM members
                JOIN customer_merge_log edge ON edge.primary_customer_id = members.id
                JOIN customer child ON child.id = edge.merged_customer_id
                    AND child.office_id = :officeId
            )
            SELECT * FROM (
              SELECT members.root, link.*, row_number() OVER (
                  PARTITION BY members.root ORDER BY link.start_date DESC, link.id) AS place
              FROM members CROSS JOIN LATERAL (
                SELECT oo.property_id, p.name, p.address_detail, oo.role, oo.start_date, oo.id
                FROM property_owner_occupant oo
                JOIN property p ON p.id = oo.property_id AND p.office_id = :officeId
                    AND p.deleted_at IS NULL
                WHERE oo.customer_id = members.id AND %s
                ORDER BY oo.start_date DESC, oo.id LIMIT :limit
              ) link
            ) ranked
            WHERE place <= :limit ORDER BY root, place
            """
                .formatted(CURRENT_LINK))
        .param("officeId", officeId)
        .param("ids", customerIds)
        .param("today", today)
        .param("limit", limit)
        .query(
            (rs, i) ->
                new PropertyLink(
                    rs.getLong("root"),
                    rs.getLong("property_id"),
                    rs.getString("name"),
                    rs.getString("address_detail"),
                    rs.getString("role")))
        .list();
  }

  public List<ContractRow> findContracts(
      long officeId,
      long membershipId,
      Collection<Long> propertyIds,
      String partyName,
      String phonePattern,
      int limit) {
    Map<String, Object> params = new HashMap<>();
    params.put("officeId", officeId);
    params.put("me", membershipId);
    params.put("limit", limit);
    List<String> hits = new ArrayList<>();
    if (!propertyIds.isEmpty()) {
      params.put("propertyIds", propertyIds);
      hits.add(
          "SELECT c.id FROM contract c JOIN property listed ON listed.id = c.property_id"
              + " AND listed.deleted_at IS NULL WHERE c.office_id = :officeId"
              + " AND c.property_id IN (:propertyIds)");
    }
    if (partyName != null || phonePattern != null) {
      StringBuilder party =
          new StringBuilder(
              "SELECT DISTINCT c.id FROM contract c JOIN contract_party cp ON cp.contract_id = c.id"
                  + " AND cp.removed_at IS NULL WHERE c.office_id = :officeId"
                  + " AND c.managing_membership_id = :me");
      if (partyName != null) {
        params.put("partyName", "%" + escapeLike(partyName) + "%");
        party.append(" AND lower(cp.name) LIKE :partyName");
      }
      if (phonePattern != null) {
        params.put("phone", phonePattern);
        party.append(" AND regexp_replace(coalesce(cp.phone, ''), '\\D', '', 'g') LIKE :phone");
      }
      hits.add(party.toString());
    }
    if (hits.isEmpty()) {
      return List.of();
    }
    return jdbcClient
        .sql(
            """
            WITH hits AS MATERIALIZED (%s)
            SELECT c.id, c.property_id, p.name, p.address_detail, c.deal_type, c.contract_status,
                   c.signed_date, c.lease_end_date,
                   c.managing_membership_id = :me AS mine,
                   CASE WHEN c.managing_membership_id = :me THEN c.seller_landlord_name END
                       AS seller,
                   CASE WHEN c.managing_membership_id = :me THEN c.buyer_tenant_name END AS buyer
            FROM hits JOIN contract c ON c.id = hits.id
            JOIN property p ON p.id = c.property_id
            WHERE c.duplicate_excluded_at IS NULL
            ORDER BY c.created_at DESC, c.id DESC LIMIT :limit
            """
                .formatted(String.join(" UNION ", hits)))
        .params(params)
        .query(
            (rs, i) ->
                new ContractRow(
                    rs.getLong("id"),
                    rs.getLong("property_id"),
                    rs.getString("name"),
                    rs.getString("address_detail"),
                    rs.getString("deal_type"),
                    rs.getString("contract_status"),
                    rs.getObject("signed_date", LocalDate.class),
                    rs.getObject("lease_end_date", LocalDate.class),
                    rs.getBoolean("mine"),
                    rs.getString("seller"),
                    rs.getString("buyer")))
        .list();
  }

  private static String escapeLike(String value) {
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
  }
}
