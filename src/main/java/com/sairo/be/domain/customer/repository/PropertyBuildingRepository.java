package com.sairo.be.domain.customer.repository;

import java.math.BigDecimal;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyBuildingRepository {

  private static final String ADDRESS_KEY =
      "lower(regexp_replace(coalesce(p.address, ''), '\\s+', '', 'g'))";

  private final JdbcClient jdbcClient;

  public PropertyBuildingRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public record BuildingRow(String key, String address, int count) {}

  public record UnitRow(
      long propertyId,
      String name,
      String addressDetail,
      String registrationStage,
      String occupancyStatus,
      BigDecimal exclusiveArea) {}

  public List<BuildingRow> findBuildings(long officeId, String afterKey, int limit, int countCap) {
    return jdbcClient
        .sql(
            """
            WITH RECURSIVE building(key, address, step) AS (
                (SELECT %1$s, p.address, 1 FROM property p
                 WHERE p.office_id = :officeId AND p.deleted_at IS NULL AND %1$s > :afterKey
                 ORDER BY %1$s LIMIT 1)
                UNION ALL
                SELECT later.key, later.address, building.step + 1 FROM building
                CROSS JOIN LATERAL (
                    SELECT %1$s AS key, p.address FROM property p
                    WHERE p.office_id = :officeId AND p.deleted_at IS NULL AND %1$s > building.key
                    ORDER BY %1$s LIMIT 1
                ) later
                WHERE building.step < :limit
            )
            SELECT building.key, building.address, counted.total FROM building
            CROSS JOIN LATERAL (
                SELECT count(*) AS total FROM (
                    SELECT 1 FROM property p
                    WHERE p.office_id = :officeId AND p.deleted_at IS NULL AND %1$s = building.key
                    LIMIT :countCap
                ) capped
            ) counted
            ORDER BY building.step
            """
                .formatted(ADDRESS_KEY))
        .param("officeId", officeId)
        .param("afterKey", afterKey)
        .param("limit", limit)
        .param("countCap", countCap)
        .query(
            (rs, i) ->
                new BuildingRow(rs.getString("key"), rs.getString("address"), rs.getInt("total")))
        .list();
  }

  public List<UnitRow> findUnits(long officeId, String address, int limit) {
    return jdbcClient
        .sql(
            """
            WITH hits AS MATERIALIZED (
                SELECT p.id, p.updated_at FROM property p
                WHERE p.office_id = :officeId AND p.deleted_at IS NULL
                  AND %s = lower(regexp_replace(CAST(:address AS text), '\\s+', '', 'g'))
            ), recent AS MATERIALIZED (
                SELECT id FROM hits ORDER BY updated_at DESC, id DESC LIMIT :limit
            )
            SELECT p.id, p.name, p.address_detail, p.registration_stage, p.occupancy_status,
                   p.exclusive_area_sqm
            FROM recent JOIN property p ON p.id = recent.id
            """
                .formatted(ADDRESS_KEY))
        .param("officeId", officeId)
        .param("address", address.replace("\0", ""))
        .param("limit", limit)
        .query(
            (rs, i) ->
                new UnitRow(
                    rs.getLong("id"),
                    rs.getString("name"),
                    rs.getString("address_detail"),
                    rs.getString("registration_stage"),
                    rs.getString("occupancy_status"),
                    rs.getBigDecimal("exclusive_area_sqm")))
        .list();
  }
}
