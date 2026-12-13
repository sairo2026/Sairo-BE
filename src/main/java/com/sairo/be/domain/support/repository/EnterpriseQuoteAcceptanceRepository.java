package com.sairo.be.domain.support.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class EnterpriseQuoteAcceptanceRepository {

  public record Receipt(String termsHash, Instant acknowledgedAt, long leadDecisionVersion) {}

  private final JdbcClient jdbc;

  public EnterpriseQuoteAcceptanceRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Optional<Receipt> find(long quoteId) {
    return jdbc.sql(
            """
            SELECT terms_hash, acknowledged_at, lead_decision_version
            FROM public.enterprise_quote_acceptance_evidence WHERE quote_id = :quote
            """)
        .param("quote", quoteId)
        .query(
            (rs, index) ->
                new Receipt(
                    rs.getString("terms_hash"),
                    rs.getTimestamp("acknowledged_at").toInstant(),
                    rs.getLong("lead_decision_version")))
        .optional();
  }

  public void record(
      long quoteId, String termsCopyVersion, String termsHash, Instant at, long leadVersion) {
    jdbc.sql(
            """
            INSERT INTO public.enterprise_quote_acceptance_evidence (
                quote_id, terms_copy_version, terms_hash, service_scope_confirmed,
                refund_terms_acknowledged, acknowledged_at, lead_decision_version
            ) VALUES (:quote, :copyVersion, :hash, true, true, :at, :leadVersion)
            """)
        .param("quote", quoteId)
        .param("copyVersion", termsCopyVersion)
        .param("hash", termsHash)
        .param("at", Timestamp.from(at))
        .param("leadVersion", leadVersion)
        .update();
  }
}
