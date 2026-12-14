package com.sairo.be.domain.billing.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class LegalWithdrawalRepository {
  public enum Channel {
    APP,
    WRITTEN,
    CUSTOMER_SUPPORT
  }

  public enum Decision {
    FULL,
    DIVISIBLE_UNPROVIDED,
    NOT_APPLICABLE
  }

  public record Determination(
      Channel channel,
      LocalDate effectiveDate,
      UUID receiptEvidenceId,
      Decision decision,
      UUID decisionEvidenceId,
      LocalDate refundDueDate,
      UUID calendarEvidenceId,
      Long providedAmount,
      Long unprovidedAmount) {}

  public record RecordedDetermination(
      long id, long operatorId, Instant recordedAt, Determination determination) {}

  private final JdbcClient jdbcClient;

  public LegalWithdrawalRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean assign(long refundId, long operatorId, Instant assignedAt) {
    return jdbcClient
            .sql(
                """
                INSERT INTO billing_legal_withdrawal_case (refund_id, assignee_operator_id, assigned_at)
                VALUES (:refund, :operator, :assigned)
                ON CONFLICT (refund_id) DO UPDATE SET assignee_operator_id = EXCLUDED.assignee_operator_id,
                    assigned_at = EXCLUDED.assigned_at
                WHERE billing_legal_withdrawal_case.assignee_operator_id <> EXCLUDED.assignee_operator_id
                """)
            .param("refund", refundId)
            .param("operator", operatorId)
            .param("assigned", Timestamp.from(assignedAt))
            .update()
        == 1;
  }

  public Optional<Long> assignee(long refundId) {
    return jdbcClient
        .sql(
            "SELECT assignee_operator_id FROM billing_legal_withdrawal_case WHERE refund_id = :refund")
        .param("refund", refundId)
        .query(Long.class)
        .optional();
  }

  public void record(long refundId, long operatorId, Instant now, Determination evidence) {
    jdbcClient
        .sql(
            """
            INSERT INTO billing_legal_withdrawal_evidence
              (refund_id, recorded_by_operator_id, recorded_at, channel, effective_date,
               receipt_evidence_id, decision, decision_evidence_id, refund_due_date,
               calendar_evidence_id, provided_amount, unprovided_amount)
            VALUES (:refund, :operator, :recorded, :channel, :effective, :receipt,
                :decision, :basis, :due, :calendar, :provided, :unprovided)
            """)
        .param("refund", refundId)
        .param("operator", operatorId)
        .param("recorded", Timestamp.from(now))
        .param("channel", evidence.channel().name())
        .param("effective", evidence.effectiveDate())
        .param("receipt", evidence.receiptEvidenceId())
        .param("decision", evidence.decision().name())
        .param("basis", evidence.decisionEvidenceId())
        .param("due", evidence.refundDueDate())
        .param("calendar", evidence.calendarEvidenceId())
        .param("provided", evidence.providedAmount())
        .param("unprovided", evidence.unprovidedAmount())
        .update();
  }

  public Optional<RecordedDetermination> latest(long refundId) {
    return jdbcClient
        .sql(
            """
            SELECT id, recorded_by_operator_id, recorded_at, channel, effective_date,
                   receipt_evidence_id, decision, decision_evidence_id, refund_due_date,
                   calendar_evidence_id, provided_amount, unprovided_amount
            FROM billing_legal_withdrawal_evidence WHERE refund_id = :refund
            ORDER BY id DESC LIMIT 1
            """)
        .param("refund", refundId)
        .query((row, number) -> read(row))
        .optional();
  }

  private static RecordedDetermination read(ResultSet row) throws SQLException {
    return new RecordedDetermination(
        row.getLong("id"),
        row.getLong("recorded_by_operator_id"),
        row.getTimestamp("recorded_at").toInstant(),
        new Determination(
            Channel.valueOf(row.getString("channel")),
            row.getObject("effective_date", LocalDate.class),
            row.getObject("receipt_evidence_id", UUID.class),
            Decision.valueOf(row.getString("decision")),
            row.getObject("decision_evidence_id", UUID.class),
            row.getObject("refund_due_date", LocalDate.class),
            row.getObject("calendar_evidence_id", UUID.class),
            row.getObject("provided_amount", Long.class),
            row.getObject("unprovided_amount", Long.class)));
  }
}
