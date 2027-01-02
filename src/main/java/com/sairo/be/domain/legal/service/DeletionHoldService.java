package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.AdvisoryLock;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class DeletionHoldService {

  private final AdvisoryLock advisoryLock;
  private final JdbcClient jdbcClient;

  public DeletionHoldService(AdvisoryLock advisoryLock, JdbcClient jdbcClient) {
    this.advisoryLock = advisoryLock;
    this.jdbcClient = jdbcClient;
  }

  /** 전역 보류와 사무소 보류가 겹칠 수 있어 큐 행을 변경하기 전에 같은 잠금을 잡는다. */
  public void lock() {
    advisoryLock.lockForTransaction("deletion-hold-scope");
  }

  public boolean fileDeletionInFlight(Long officeId) {
    if (officeId == null) {
      return false;
    }
    Boolean inFlight =
        jdbcClient
            .sql(
                "SELECT EXISTS (SELECT 1 FROM stored_file_retention WHERE office_id = :office AND"
                    + " status = 'PENDING' AND claimed_at IS NOT NULL AND claimed_at >"
                    + " clock_timestamp() - interval '30 minutes')")
            .param("office", officeId)
            .query(Boolean.class)
            .single();
    return Boolean.TRUE.equals(inFlight)
        || !advisoryLock.tryLockForTransaction(StoredFileDeletionLease.OFFICE_KEY + officeId);
  }

  public boolean registrationEvidenceDeletionInFlight(long registrationId) {
    return jdbcClient
        .sql(
            "SELECT id FROM stored_file_retention WHERE target_type = 'REGISTRATION_EVIDENCE' AND"
                + " target_id = :id")
        .param("id", registrationId)
        .query(Long.class)
        .optional()
        .map(this::storedFileDeletionInFlight)
        .orElse(false);
  }

  public boolean storedFileDeletionInFlight(long retentionId) {
    return !advisoryLock.tryLockSharedForTransaction(StoredFileDeletionLease.FILE_KEY + retentionId)
        || jdbcClient
                .sql(
                    "SELECT count(*) FROM stored_file_retention WHERE id = :id AND status = 'PENDING'"
                        + " AND claimed_at > clock_timestamp() - interval '30 minutes'")
                .param("id", retentionId)
                .query(Long.class)
                .single()
            > 0;
  }

  public record ActiveHold(long queueId, String reason, Instant expiresAt) {}

  public boolean hasActiveHold(
      String targetType, long targetId, Long officeId, long currentQueueId, Instant now) {
    return !activeHolds(targetType, targetId, officeId, currentQueueId, now).isEmpty();
  }

  public List<ActiveHold> activeHolds(
      String targetType, long targetId, Long officeId, long currentQueueId, Instant now) {
    return jdbcClient
        .sql(
            """
            WITH review_offices AS (
              SELECT r.applicant_office_id AS office_id FROM visit_review v
                JOIN visit_request r ON r.id = v.request_id
              UNION
              SELECT p.office_id FROM visit_preferred_broker b
                JOIN property_access_approval a ON a.id = b.approval_id
                JOIN property p ON p.id = a.property_id
              UNION
              SELECT r.applicant_office_id FROM visit_selection_trust_snapshot s
                JOIN visit_request_selection v ON v.id = s.selection_id
                JOIN visit_request r ON r.id = v.request_id OR r.id = s.compared_request_id
            )
            SELECT h.id, h.exclusion_reason, h.hold_expires_at FROM deletion_queue h
            WHERE h.id <> :queueId AND h.cancelled_at IS NULL
              AND (h.result = 'EXCLUDED' OR (h.result IS NULL AND h.executed_at IS NULL
                AND h.hold_request_version IS NOT NULL))
              AND h.hold_expires_at > :now
              AND (
                (h.target_type = :type AND h.target_id = :target)
                OR (:type = 'OFFICE_DATA' AND h.office_id = :office)
                OR (h.target_type = 'OFFICE_DATA' AND h.target_id = :office)
                OR (:type = 'OFFICE_DATA' AND h.target_type = 'REVIEW_RECORD' AND h.target_id = 0
                  AND EXISTS (
                    SELECT 1 FROM review_offices WHERE office_id = :office))
                OR (:type = 'REVIEW_RECORD' AND h.target_type = 'OFFICE_DATA'
                  AND EXISTS (
                    SELECT 1 FROM review_offices WHERE office_id = h.target_id))
              )
            ORDER BY h.id
            """)
        .param("type", targetType)
        .param("target", targetId)
        .param("office", officeId, java.sql.Types.BIGINT)
        .param("queueId", currentQueueId)
        .param("now", Timestamp.from(now))
        .query(
            (rs, row) ->
                new ActiveHold(
                    rs.getLong("id"),
                    rs.getString("exclusion_reason"),
                    rs.getTimestamp("hold_expires_at").toInstant()))
        .list();
  }
}
