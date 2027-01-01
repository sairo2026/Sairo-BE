package com.sairo.be.domain.visit.repository;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class GuestRecipientGroupRepository {

  private final JdbcClient jdbcClient;

  public GuestRecipientGroupRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public List<Long> people(Long officeId, Long customerId) {
    return jdbcClient
        .sql(
            """
            WITH RECURSIVE same_person(id) AS (
              SELECT CAST(:customer AS bigint)
              UNION
              SELECT linked.id FROM same_person p JOIN (
                SELECT m.primary_customer_id AS near, m.merged_customer_id AS id
                FROM customer_merge_log m
                WHERE m.office_id = :office AND m.merged_office_id = :office
                UNION ALL
                SELECT m.merged_customer_id, m.primary_customer_id FROM customer_merge_log m
                WHERE m.office_id = :office AND m.merged_office_id = :office
              ) linked ON linked.near = p.id
            )
            SELECT id FROM same_person ORDER BY id
            """)
        .param("office", officeId)
        .param("customer", customerId)
        .query(Long.class)
        .list();
  }
}
