package com.sairo.be.domain.legal.repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class DeletionEffectRepository {

  public record Target(long version, boolean archived, boolean draft, boolean merged) {}

  private final JdbcClient jdbcClient;

  public DeletionEffectRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Target> findProperty(long officeId, long propertyId) {
    return find(
        "SELECT version, deleted_at IS NOT NULL AS archived, registration_stage = 'DRAFT' AS draft,"
            + " false AS merged FROM property WHERE id = :id AND office_id = :officeId",
        officeId,
        propertyId);
  }

  public Optional<Target> findCustomer(long officeId, long customerId) {
    return find(
        "SELECT c.version, c.deleted_at IS NOT NULL AS archived, false AS draft, EXISTS (SELECT 1"
            + " FROM customer_merge_log l WHERE l.merged_customer_id = c.id) AS merged FROM"
            + " customer c WHERE c.id = :id AND c.office_id = :officeId",
        officeId,
        customerId);
  }

  public List<Long> customerWithMerged(long officeId, long customerId) {
    return jdbcClient
        .sql(
            "WITH RECURSIVE members(id) AS (SELECT c.id FROM customer c WHERE c.id = :id AND"
                + " c.office_id = :officeId UNION SELECT child.id FROM members JOIN"
                + " customer_merge_log edge ON edge.primary_customer_id = members.id JOIN customer"
                + " child ON child.id = edge.merged_customer_id AND child.office_id = :officeId)"
                + " SELECT id FROM members")
        .param("officeId", officeId)
        .param("id", customerId)
        .query(Long.class)
        .list();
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
                    rs.getBoolean("archived"),
                    rs.getBoolean("draft"),
                    rs.getBoolean("merged")))
        .optional();
  }
}
