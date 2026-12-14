package com.sairo.be.domain.billing.repository;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@Profile("!migrate")
public class WithdrawalOriginalRepository {
  public enum Kind {
    RECEIPT,
    DECISION,
    CALENDAR
  }

  public enum Source {
    APP_RECEIPT(Kind.RECEIPT),
    WRITTEN_EXTRACT(Kind.RECEIPT),
    SUPPORT_EXTRACT(Kind.RECEIPT),
    SERVICE_AMOUNT_SNAPSHOT(Kind.DECISION),
    APPROVED_CALENDAR_VERSION(Kind.CALENDAR);

    private final Kind kind;

    Source(Kind kind) {
      this.kind = kind;
    }

    public Kind kind() {
      return kind;
    }
  }

  public enum RetentionClass {
    TRANSACTION,
    COMPLAINT,
    BUSINESS_DOCUMENTED
  }

  public enum HoldReason {
    LEGAL_DISPUTE,
    REGULATORY_REQUEST
  }

  public record Original(
      UUID id,
      Kind kind,
      Source source,
      Instant occurredAt,
      Instant recordedAt,
      long recordedBy,
      String digest,
      RetentionClass retentionClass,
      Instant retentionDueAt) {}

  public record Sealed(Original original, String ciphertext) {}

  private final JdbcClient jdbc;

  public WithdrawalOriginalRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public Original insert(long refundId, Original original, String ciphertext) {
    Optional<UUID> id =
        jdbc.sql(
                """
        INSERT INTO billing_withdrawal_original
            (id, refund_id, kind, source, occurred_at, recorded_at, recorded_by, digest,
             encrypted_original, retention_class, retention_due_at)
        VALUES (:id, :refund, :kind, :source, :occurred, :recorded, :actor, :digest,
                :sealed, :retention, :retentionDue)
        ON CONFLICT (refund_id, kind, source, occurred_at, digest) DO NOTHING
        RETURNING id
        """)
            .param("id", original.id())
            .param("refund", refundId)
            .param("kind", original.kind().name())
            .param("source", original.source().name())
            .param("occurred", Timestamp.from(original.occurredAt()))
            .param("recorded", Timestamp.from(original.recordedAt()))
            .param("actor", original.recordedBy())
            .param("digest", original.digest())
            .param("sealed", ciphertext)
            .param("retention", original.retentionClass().name())
            .param("retentionDue", Timestamp.from(original.retentionDueAt()))
            .query(UUID.class)
            .optional();
    if (id.isPresent()) {
      return original;
    }
    return jdbc.sql(
            """
        SELECT id FROM billing_withdrawal_original
        WHERE refund_id = :refund AND kind = :kind AND source = :source
            AND occurred_at = :occurred AND digest = :digest
        """)
        .param("refund", refundId)
        .param("kind", original.kind().name())
        .param("source", original.source().name())
        .param("occurred", Timestamp.from(original.occurredAt()))
        .param("digest", original.digest())
        .query(UUID.class)
        .optional()
        .flatMap(existing -> lockActive(refundId, existing))
        .map(Sealed::original)
        .filter(
            existing ->
                existing.retentionClass() == original.retentionClass()
                    && existing.retentionDueAt().equals(original.retentionDueAt()))
        .orElseThrow(() -> new BusinessException(ErrorCode.VERSION_CONFLICT));
  }

  public PageResponse<Original> list(long refundId, Instant now, PageQuery page) {
    String filter =
        """
        FROM billing_withdrawal_original
        WHERE refund_id = :refund AND revoked_at IS NULL AND purged_at IS NULL
          AND retention_due_at > :now
        """;
    List<Original> items =
        jdbc.sql(
                "SELECT id, kind, source, occurred_at, recorded_at, recorded_by, digest,"
                    + " retention_class, retention_due_at "
                    + filter
                    + " ORDER BY recorded_at DESC, id LIMIT :limit OFFSET :offset")
            .param("refund", refundId)
            .param("now", Timestamp.from(now))
            .param("limit", page.size())
            .param("offset", (long) page.page() * page.size())
            .query((rs, row) -> metadata(rs))
            .list();
    long total =
        jdbc.sql("SELECT count(*) " + filter)
            .param("refund", refundId)
            .param("now", Timestamp.from(now))
            .query(Long.class)
            .single();
    return PageResponse.of(items, page.page(), page.size(), total);
  }

  private static Original metadata(ResultSet rs) throws SQLException {
    return new Original(
        rs.getObject("id", UUID.class),
        Kind.valueOf(rs.getString("kind")),
        Source.valueOf(rs.getString("source")),
        rs.getTimestamp("occurred_at").toInstant(),
        rs.getTimestamp("recorded_at").toInstant(),
        rs.getLong("recorded_by"),
        rs.getString("digest"),
        RetentionClass.valueOf(rs.getString("retention_class")),
        rs.getTimestamp("retention_due_at").toInstant());
  }

  public Optional<Sealed> lockActive(long refundId, UUID id) {
    return jdbc.sql(
            """
        SELECT id, kind, source, occurred_at, recorded_at, recorded_by, digest,
               encrypted_original, retention_class, retention_due_at
        FROM billing_withdrawal_original
        WHERE refund_id = :refund AND id = :id AND revoked_at IS NULL AND purged_at IS NULL
        FOR UPDATE
        """)
        .param("refund", refundId)
        .param("id", id)
        .query((rs, row) -> new Sealed(metadata(rs), rs.getString("encrypted_original")))
        .optional();
  }

  public boolean review(long determinationId, long operatorId, String digest, Instant now) {
    return jdbc.sql(
                """
        INSERT INTO billing_withdrawal_original_review
            (determination_id, operator_id, evidence_digest, reviewed_at)
        VALUES (:determination, :operator, :digest, :now)
        ON CONFLICT (determination_id, operator_id) DO NOTHING
        """)
            .param("determination", determinationId)
            .param("operator", operatorId)
            .param("digest", digest)
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  public boolean hasReview(long determinationId, long operatorId, String digest) {
    return jdbc.sql(
            """
        SELECT EXISTS (SELECT 1 FROM billing_withdrawal_original_review
          WHERE determination_id = :determination AND operator_id = :operator
            AND evidence_digest = :digest)
        """)
        .param("determination", determinationId)
        .param("operator", operatorId)
        .param("digest", digest)
        .query(Boolean.class)
        .single();
  }

  public void revoke(UUID id, Instant now) {
    jdbc.sql("UPDATE billing_withdrawal_original SET revoked_at = :now WHERE id = :id")
        .param("id", id)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void hold(UUID id, long operator, HoldReason reason, Instant now, Instant until) {
    jdbc.sql(
            """
        INSERT INTO billing_withdrawal_original_hold (original_id, operator_id, reason, reviewed_at, hold_until)
        VALUES (:id, :operator, :reason, :now, :until)
        ON CONFLICT (original_id) DO UPDATE SET operator_id = excluded.operator_id,
            reason = excluded.reason, reviewed_at = excluded.reviewed_at, hold_until = excluded.hold_until
        """)
        .param("id", id)
        .param("operator", operator)
        .param("reason", reason.name())
        .param("now", Timestamp.from(now))
        .param("until", Timestamp.from(until))
        .update();
  }

  public int purgeDue(Instant now) {
    List<UUID> due =
        jdbc.sql(
                """
        SELECT original.id FROM billing_withdrawal_original original
        WHERE original.purged_at IS NULL AND original.retention_due_at <= :now
          AND NOT EXISTS (SELECT FROM billing_withdrawal_original_hold
            WHERE original_id = original.id AND hold_until > :now)
        ORDER BY original.retention_due_at, original.id LIMIT 100 FOR UPDATE SKIP LOCKED
        """)
            .param("now", Timestamp.from(now))
            .query(UUID.class)
            .list();
    if (due.isEmpty()) {
      return 0;
    }
    // Begin a new statement after acquiring the original rows so a just-committed hold is visible.
    return jdbc.sql(
            """
        UPDATE billing_withdrawal_original original
        SET encrypted_original = NULL, purged_at = :now
        WHERE original.id IN (:ids)
          AND NOT EXISTS (SELECT FROM billing_withdrawal_original_hold
            WHERE original_id = original.id AND hold_until > :now)
        """)
        .param("ids", due)
        .param("now", Timestamp.from(now))
        .update();
  }
}
