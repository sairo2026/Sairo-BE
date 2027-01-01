package com.sairo.be.domain.legal.repository;

import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class DeletionEffectRepository {

  public record Target(
      long version,
      Long managerId,
      boolean archived,
      boolean draft,
      boolean merged,
      boolean mergedInOffice) {}

  private final JdbcClient jdbcClient;

  public DeletionEffectRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Target> findProperty(long officeId, long propertyId) {
    return find(
        "SELECT version, managing_membership_id, deleted_at IS NOT NULL AS archived, registration_stage = 'DRAFT' AS draft,"
            + " false AS merged, false AS merged_in_office FROM property WHERE id = :id"
            + " AND office_id = :officeId",
        officeId,
        propertyId);
  }

  public Optional<Target> findCustomer(long officeId, long customerId) {
    return find(
        "SELECT c.version, c.managing_membership_id, c.deleted_at IS NOT NULL AS archived, false AS draft, EXISTS (SELECT 1"
            + " FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AS merged, EXISTS"
            + " (SELECT 1 FROM customer_merge_log l WHERE l.merged_customer_id = c.id AND"
            + " l.office_id = :officeId AND l.merged_office_id = :officeId) AS merged_in_office FROM"
            + " customer c WHERE c.id = :id AND c.office_id = :officeId",
        officeId,
        customerId);
  }

  public int count(String rows, Map<String, ?> params, int limit) {
    return jdbcClient
        .sql("SELECT count(*) FROM (" + rows + " LIMIT " + limit + ") linked")
        .params(params)
        .query(Integer.class)
        .single();
  }

  private Optional<Target> find(String sql, long officeId, long id) {
    return jdbcClient
        .sql(sql)
        .param("officeId", officeId)
        .param("id", id)
        .query(
            (rs, rowNum) ->
                new Target(
                    rs.getLong("version"),
                    rs.getObject("managing_membership_id", Long.class),
                    rs.getBoolean("archived"),
                    rs.getBoolean("draft"),
                    rs.getBoolean("merged"),
                    rs.getBoolean("merged_in_office")))
        .optional();
  }
}
