package com.sairo.be.domain.support.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class EnterpriseLeadResponseRepository {
  private final JdbcClient jdbcClient;

  public EnterpriseLeadResponseRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean insert(
      long lead, long operator, String channel, Instant respondedAt, Instant recordedAt) {
    return jdbcClient
            .sql(
                """
                INSERT INTO enterprise_lead_response
                  (lead_id, responded_at, channel, recorded_by_operator_id, recorded_at)
                VALUES (:lead, :responded, :channel, :operator, :recorded)
                ON CONFLICT (lead_id, responded_at) DO NOTHING
                """)
            .param("lead", lead)
            .param("operator", operator)
            .param("channel", channel)
            .param("responded", Timestamp.from(respondedAt))
            .param("recorded", Timestamp.from(recordedAt))
            .update()
        == 1;
  }

  public boolean hasChannel(long lead, Instant respondedAt, String channel) {
    return jdbcClient
        .sql(
            """
            SELECT EXISTS (SELECT FROM enterprise_lead_response
              WHERE lead_id = :lead AND responded_at = :responded AND channel = :channel)
            """)
        .param("lead", lead)
        .param("responded", Timestamp.from(respondedAt))
        .param("channel", channel)
        .query(Boolean.class)
        .single();
  }

  public Optional<Instant> lastResponse(long lead) {
    return jdbcClient
        .sql(
            """
            SELECT responded_at FROM enterprise_lead_response WHERE lead_id = :lead
            ORDER BY responded_at DESC LIMIT 1
            """)
        .param("lead", lead)
        .query((row, number) -> row.getTimestamp("responded_at").toInstant())
        .optional();
  }
}
