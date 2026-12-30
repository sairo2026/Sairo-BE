package com.sairo.be.domain.legal.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class StoredFileRetentionRepository {

  public static final String REGISTRATION_EVIDENCE = "REGISTRATION_EVIDENCE";
  public static final String IMPORT_SOURCE_FILE = "IMPORT_SOURCE_FILE";
  public static final String REGISTRATION_RULE = "OFFICE_REGISTRATION_EVIDENCE";
  public static final String IMPORT_RULE = "IMPORT_SOURCE_FILE";

  private static final String REGISTRATION_SOURCE =
      """
      SELECT r.id AS target_id, r.resulting_office_id AS office_id,
             CASE r.status WHEN 'APPROVED' THEN r.reviewed_at WHEN 'REJECTED' THEN r.reviewed_at
                           WHEN 'REVOKED' THEN r.revoked_at WHEN 'CANCELLED' THEN r.cancelled_at END AS anchor
      FROM office_registration r
      WHERE r.status IN ('APPROVED','REJECTED','REVOKED','CANCELLED')
        AND r.created_at >= (SELECT protect_before FROM stored_file_retention_scope
                             WHERE target_type = 'REGISTRATION_EVIDENCE')
        AND EXISTS (
          SELECT 1 FROM office_registration_evidence e
          JOIN office_registration_revision v ON v.id = e.revision_id
          WHERE v.registration_id = r.id)
      """;

  private static final String IMPORT_SOURCE =
      """
      SELECT b.id AS target_id, b.office_id AS office_id,
             GREATEST(b.updated_at, COALESCE(b.executed_at, b.updated_at),
                      COALESCE(b.cancelled_at, b.updated_at),
                      COALESCE((SELECT max(GREATEST(s2.updated_at,
                                                    COALESCE(s2.delivered_at, s2.updated_at),
                                                    COALESCE(s2.cancelled_at, s2.updated_at),
                                                    COALESCE(s2.rejected_at, s2.updated_at),
                                                    COALESCE(s2.approved_at, s2.updated_at)))
                                FROM import_support_request s2
                                WHERE s2.import_batch_id = b.id), b.updated_at)) AS anchor
      FROM import_batch b
      WHERE b.status <> 'EXECUTING'
        AND b.created_at >= (SELECT protect_before FROM stored_file_retention_scope
                             WHERE target_type = 'IMPORT_SOURCE_FILE')
        AND NOT EXISTS (
          SELECT 1 FROM import_support_request s
          WHERE s.import_batch_id = b.id
            AND s.status IN ('REQUESTED','QUOTED','ACCEPTED','PAID','PROCESSING','REVIEW','APPROVED'))
      """;

  public record Item(long id, String targetType, long targetId, Long officeId, int attemptCount) {}

  public record Summary(
      long pending, long overdue, long held, long deleted, Instant oldestOverdueDueAt) {}

  public record Row(
      long id,
      String targetType,
      long targetId,
      Long officeId,
      String ruleCode,
      Instant anchorAt,
      Instant dueAt,
      String status,
      int objectCount,
      int attemptCount,
      Instant lastAttemptAt,
      String lastErrorCode,
      Instant deletedAt,
      Instant holdUntil,
      String holdReason,
      long holdVersion) {}

  static final String LEASE_JOB = "stored-file-deletion-lease";

  private final JdbcClient jdbc;
  private final JdbcConnectionDetails connectionDetails;

  public StoredFileRetentionRepository(JdbcClient jdbc, JdbcConnectionDetails connectionDetails) {
    this.jdbc = jdbc;
    this.connectionDetails = connectionDetails;
  }

  Optional<StoredFileDeletionLease> tryDeletionLease(long id) {
    return StoredFileDeletionLease.tryOpen(connectionDetails, id);
  }

  public int sync(String targetType) {
    String source = REGISTRATION_EVIDENCE.equals(targetType) ? REGISTRATION_SOURCE : IMPORT_SOURCE;
    String rule = REGISTRATION_EVIDENCE.equals(targetType) ? REGISTRATION_RULE : IMPORT_RULE;
    int inserted =
        jdbc.sql(
                "INSERT INTO stored_file_retention (target_type, target_id, office_id, rule_code,"
                    + " anchor_at, due_at) SELECT :type, src.target_id, src.office_id, lr.rule_code,"
                    + " src.anchor, src.anchor + make_interval(days => lr.retention_days) FROM ("
                    + source
                    + ") src JOIN legal_retention_rule lr ON lr.rule_code = :rule WHERE src.anchor"
                    + " IS NOT NULL ON CONFLICT (target_type, target_id) DO NOTHING")
            .param("type", targetType)
            .param("rule", rule)
            .update();
    jdbc.sql(
            "UPDATE stored_file_retention s SET anchor_at = src.anchor, due_at = src.anchor +"
                + " make_interval(days => lr.retention_days), office_id = src.office_id, updated_at ="
                + " now() FROM ("
                + source
                + ") src, legal_retention_rule lr WHERE lr.rule_code = :rule AND s.target_type ="
                + " :type AND s.target_id = src.target_id AND s.status = 'PENDING' AND src.anchor IS"
                + " NOT NULL AND s.anchor_at <> src.anchor")
        .param("type", targetType)
        .param("rule", rule)
        .update();
    jdbc.sql(
            "UPDATE stored_file_retention s SET due_at = 'infinity', updated_at = now() WHERE"
                + " s.target_type = :type AND s.status = 'PENDING' AND s.due_at <> 'infinity' AND"
                + " NOT EXISTS (SELECT 1 FROM ("
                + source
                + ") src WHERE src.target_id = s.target_id AND src.anchor IS NOT NULL)")
        .param("type", targetType)
        .update();
    return inserted;
  }

  public boolean sourceStillDue(Item item, Instant now) {
    boolean registration = REGISTRATION_EVIDENCE.equals(item.targetType());
    return jdbc.sql(
            "SELECT EXISTS (SELECT 1 FROM ("
                + (registration ? REGISTRATION_SOURCE : IMPORT_SOURCE)
                + ") src JOIN stored_file_retention s ON s.target_type = :type AND s.target_id ="
                + " src.target_id WHERE src.target_id = :id AND src.anchor IS NOT NULL AND"
                + " src.anchor = s.anchor_at AND s.due_at <= :now)")
        .param("type", item.targetType())
        .param("id", item.targetId())
        .param("now", Timestamp.from(now))
        .query(Boolean.class)
        .single();
  }

  public List<Long> findDueIds(Instant now, int limit) {
    return jdbc.sql(
            "SELECT id FROM stored_file_retention WHERE status = 'PENDING' AND due_at <= :now AND"
                + " (hold_until IS NULL OR hold_until <= :now) AND (claimed_at IS NULL OR"
                + " claimed_at < clock_timestamp() - interval '30 minutes') ORDER BY"
                + " last_attempt_at NULLS FIRST,"
                + " due_at, id LIMIT :limit")
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public void lockHoldScope() {
    jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('deletion-hold-scope', 0))")
        .query()
        .listOfRows();
  }

  public Optional<Item> lockDue(long id, Instant now) {
    return lockDue(id, now, false);
  }

  public Optional<Item> lockDue(long id, Instant now, boolean includeClaimed) {
    return jdbc.sql(
            "SELECT id, target_type, target_id, office_id, attempt_count FROM"
                + " stored_file_retention WHERE id = :id AND status = 'PENDING' AND due_at <= :now"
                + " AND (hold_until IS NULL OR hold_until <= :now) AND (:includeClaimed OR"
                + " claimed_at IS NULL OR claimed_at < clock_timestamp() - interval '30 minutes')"
                + " FOR UPDATE SKIP LOCKED")
        .param("includeClaimed", includeClaimed)
        .param("id", id)
        .param("now", Timestamp.from(now))
        .query(
            (rs, n) ->
                new Item(
                    rs.getLong("id"),
                    rs.getString("target_type"),
                    rs.getLong("target_id"),
                    (Long) rs.getObject("office_id"),
                    rs.getInt("attempt_count")))
        .optional();
  }

  public int totalKeyCount(String targetType, long targetId) {
    if (REGISTRATION_EVIDENCE.equals(targetType)) {
      return jdbc.sql(
              "SELECT count(DISTINCT e.object_key) FROM office_registration_evidence e JOIN"
                  + " office_registration_revision v ON v.id = e.revision_id WHERE"
                  + " v.registration_id = :id")
          .param("id", targetId)
          .query(Integer.class)
          .single();
    }
    return jdbc.sql("SELECT count(*) FROM import_batch WHERE id = :id")
        .param("id", targetId)
        .query(Integer.class)
        .single();
  }

  public List<String> allObjectKeys(String targetType, long targetId) {
    return jdbc.sql(
            REGISTRATION_EVIDENCE.equals(targetType)
                ? "SELECT DISTINCT e.object_key FROM office_registration_evidence e JOIN"
                    + " office_registration_revision v ON v.id = e.revision_id WHERE"
                    + " v.registration_id = :id ORDER BY e.object_key"
                : "SELECT file_object_key FROM import_batch WHERE id = :id")
        .param("id", targetId)
        .query(String.class)
        .list();
  }

  public void lockSource(Item item) {
    String table =
        REGISTRATION_EVIDENCE.equals(item.targetType()) ? "office_registration" : "import_batch";
    jdbc.sql("SELECT id FROM " + table + " WHERE id = :id FOR UPDATE")
        .param("id", item.targetId())
        .query(Long.class)
        .optional();
  }

  public List<String> objectKeys(String targetType, long targetId) {
    if (REGISTRATION_EVIDENCE.equals(targetType)) {
      return jdbc.sql(
              "SELECT DISTINCT e.object_key FROM office_registration_evidence e JOIN"
                  + " office_registration_revision v ON v.id = e.revision_id WHERE"
                  + " v.registration_id = :id AND NOT EXISTS (SELECT 1 FROM"
                  + " office_registration_evidence e2 JOIN office_registration_revision v2 ON"
                  + " v2.id = e2.revision_id WHERE e2.object_key = e.object_key AND"
                  + " v2.registration_id <> :id) AND NOT EXISTS (SELECT 1 FROM import_batch b"
                  + " WHERE b.file_object_key = e.object_key) ORDER BY e.object_key")
          .param("id", targetId)
          .query(String.class)
          .list();
    }
    return jdbc.sql(
            "SELECT b.file_object_key FROM import_batch b WHERE b.id = :id AND NOT EXISTS (SELECT"
                + " 1 FROM import_batch b2 WHERE b2.file_object_key = b.file_object_key AND b2.id"
                + " <> b.id) AND NOT EXISTS (SELECT 1 FROM office_registration_evidence e WHERE"
                + " e.object_key = b.file_object_key)")
        .param("id", targetId)
        .query(String.class)
        .list();
  }

  public Timestamp claim(Item item, Instant now) {
    return jdbc.sql(
            "UPDATE stored_file_retention SET last_attempt_at = clock_timestamp(), claimed_at ="
                + " clock_timestamp() WHERE id = :id RETURNING claimed_at")
        .param("id", item.id())
        .query(Timestamp.class)
        .single();
  }

  public boolean officeHoldActive(Long officeId) {
    if (officeId == null) {
      return false;
    }
    Boolean held =
        jdbc.sql(
                "SELECT EXISTS (SELECT 1 FROM deletion_queue h WHERE h.cancelled_at IS NULL AND"
                    + " (h.result = 'EXCLUDED' OR (h.result IS NULL AND h.executed_at IS NULL AND"
                    + " h.hold_request_version IS NOT NULL)) AND h.hold_expires_at >"
                    + " clock_timestamp() AND ((h.target_type = 'OFFICE_DATA' AND h.target_id ="
                    + " :office) OR h.office_id = :office))")
            .param("office", officeId)
            .query(Boolean.class)
            .single();
    return Boolean.TRUE.equals(held);
  }

  public boolean claimStillValid(long id, Timestamp claimToken) {
    return claimStillValid(jdbc, id, claimToken);
  }

  boolean claimStillValid(JdbcClient client, long id, Timestamp claimToken) {
    Integer count =
        client
            .sql(
                "SELECT count(*) FROM stored_file_retention WHERE id = :id AND status = 'PENDING'"
                    + " AND claimed_at = :token AND claimed_at > clock_timestamp() - interval"
                    + " '20 minutes' AND (hold_until IS NULL OR hold_until <= clock_timestamp())")
            .param("id", id)
            .param("token", claimToken)
            .query(Integer.class)
            .single();
    return count != null && count > 0;
  }

  public Optional<Item> lockClaimed(long id, Timestamp claimToken) {
    return jdbc.sql(
            "SELECT id, target_type, target_id, office_id, attempt_count FROM"
                + " stored_file_retention WHERE id = :id AND status = 'PENDING' AND claimed_at ="
                + " :token FOR UPDATE")
        .param("id", id)
        .param("token", claimToken)
        .query(
            (rs, n) ->
                new Item(
                    rs.getLong("id"),
                    rs.getString("target_type"),
                    rs.getLong("target_id"),
                    (Long) rs.getObject("office_id"),
                    rs.getInt("attempt_count")))
        .optional();
  }

  public void hideSourceFile(Item item, Instant now) {
    if (IMPORT_SOURCE_FILE.equals(item.targetType())) {
      jdbc.sql(
              "UPDATE import_batch SET file_deleted_at = :now WHERE id = :id AND file_deleted_at"
                  + " IS NULL")
          .param("now", Timestamp.from(now))
          .param("id", item.targetId())
          .update();
    }
  }

  public void markDeleted(Item item, int objectCount, Instant now) {
    jdbc.sql(
            "UPDATE stored_file_retention SET status = 'DELETED', deleted_at = :now, object_count"
                + " = :count, attempt_count = attempt_count + 1, last_attempt_at = :now,"
                + " claimed_at = NULL, last_error_code = NULL, updated_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("count", objectCount)
        .param("id", item.id())
        .update();
    if (IMPORT_SOURCE_FILE.equals(item.targetType())) {
      jdbc.sql(
              "UPDATE import_batch SET file_deleted_at = :now WHERE id = :id AND file_deleted_at"
                  + " IS NULL")
          .param("now", Timestamp.from(now))
          .param("id", item.targetId())
          .update();
    }
    insertEvent(item.id(), "DELETED", objectCount, null, null, now);
  }

  public void markFailed(Item item, String errorCode, Instant now, boolean releaseClaim) {
    jdbc.sql(
            "UPDATE stored_file_retention SET attempt_count = attempt_count + 1, last_attempt_at ="
                + " :now, claimed_at = CASE WHEN :release THEN NULL ELSE claimed_at END,"
                + " last_error_code = :error, updated_at = :now WHERE id = :id")
        .param("release", releaseClaim)
        .param("now", Timestamp.from(now))
        .param("error", errorCode)
        .param("id", item.id())
        .update();
    insertEvent(item.id(), "FAILED", 0, errorCode, null, now);
  }

  public void insertEvent(
      long retentionId,
      String eventType,
      int objectCount,
      String errorCode,
      Long operatorId,
      Instant now) {
    jdbc.sql(
            "INSERT INTO stored_file_retention_event (retention_id, event_type, object_count,"
                + " error_code, operator_id, created_at) VALUES (:rid, :type, :count, :error,"
                + " :operator, :now)")
        .param("rid", retentionId)
        .param("type", eventType)
        .param("count", objectCount)
        .param("error", errorCode, java.sql.Types.VARCHAR)
        .param("operator", operatorId, java.sql.Types.BIGINT)
        .param("now", Timestamp.from(now))
        .update();
  }

  int recordLeaseMiss(Instant now) {
    return jdbc.sql(
            """
            INSERT INTO system_job_run
              (job_name, idempotency_key, status, started_at, finished_at, error_code)
            VALUES (:job, :job, 'FAILED', :now, :now, 'CONNECTION_UNAVAILABLE')
            ON CONFLICT (idempotency_key) DO UPDATE SET
              attempt_count = CASE WHEN system_job_run.status = 'FAILED'
                THEN system_job_run.attempt_count + 1 ELSE 1 END,
              status = 'FAILED', started_at = :now, finished_at = :now,
              error_code = 'CONNECTION_UNAVAILABLE'
            RETURNING attempt_count
            """)
        .param("job", LEASE_JOB)
        .param("now", Timestamp.from(now))
        .query(Integer.class)
        .single();
  }

  void clearLeaseMisses(Instant now) {
    jdbc.sql(
            "UPDATE system_job_run SET status = 'SUCCESS', finished_at = :now, error_code = NULL"
                + " WHERE idempotency_key = :job AND status = 'FAILED'")
        .param("job", LEASE_JOB)
        .param("now", Timestamp.from(now))
        .update();
  }

  public long countFailing(Instant now) {
    return jdbc.sql(
            "SELECT count(*) FROM stored_file_retention WHERE status = 'PENDING' AND due_at <= :now"
                + " AND last_error_code IS NOT NULL")
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public long countOverdue(Instant now, java.time.Duration grace) {
    return jdbc.sql(
            "SELECT count(*) FROM stored_file_retention WHERE status = 'PENDING' AND due_at <="
                + " :limit AND (hold_until IS NULL OR hold_until <= :now)")
        .param("limit", Timestamp.from(now.minus(grace)))
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Summary summary(Instant now) {
    return jdbc.sql(
            "SELECT count(*) FILTER (WHERE status = 'PENDING') AS pending, count(*) FILTER (WHERE"
                + " status = 'PENDING' AND due_at <= :now AND (hold_until IS NULL OR hold_until <="
                + " :now)) AS overdue, count(*) FILTER (WHERE status = 'PENDING' AND hold_until >"
                + " :now) AS held, count(*) FILTER (WHERE status = 'DELETED') AS deleted,"
                + " min(due_at) FILTER (WHERE status = 'PENDING' AND due_at <= :now AND"
                + " (hold_until IS NULL OR hold_until <= :now)) AS oldest FROM"
                + " stored_file_retention")
        .param("now", Timestamp.from(now))
        .query(
            (rs, n) ->
                new Summary(
                    rs.getLong("pending"),
                    rs.getLong("overdue"),
                    rs.getLong("held"),
                    rs.getLong("deleted"),
                    rs.getTimestamp("oldest") == null
                        ? null
                        : rs.getTimestamp("oldest").toInstant()))
        .single();
  }

  private static final String SELECT_ROW =
      "SELECT stored_file_retention.*, COALESCE((SELECT e.id FROM stored_file_retention_event e"
          + " WHERE e.retention_id = stored_file_retention.id AND e.event_type IN ('HELD',"
          + " 'RELEASED') ORDER BY e.id DESC LIMIT 1), 0) AS hold_version FROM"
          + " stored_file_retention";

  private static final String FILTER =
      " WHERE (CAST(:type AS varchar) IS NULL OR target_type = :type) AND (CAST(:state AS varchar)"
          + " IS NULL OR (:state = 'DELETED' AND status = 'DELETED') OR (:state = 'PENDING' AND"
          + " status = 'PENDING') OR (:state = 'OVERDUE' AND status = 'PENDING' AND due_at <="
          + " :now) OR (:state = 'HELD' AND status = 'PENDING' AND hold_until > :now) OR (:state ="
          + " 'FAILED' AND status = 'PENDING' AND last_error_code IS NOT NULL))";

  public List<Row> list(String targetType, String state, Instant now, int limit, long offset) {
    return jdbc.sql(SELECT_ROW + FILTER + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
        .param("type", targetType, java.sql.Types.VARCHAR)
        .param("state", state, java.sql.Types.VARCHAR)
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .param("offset", offset)
        .query(StoredFileRetentionRepository::map)
        .list();
  }

  public long count(String targetType, String state, Instant now) {
    return jdbc.sql("SELECT count(*) FROM stored_file_retention" + FILTER)
        .param("type", targetType, java.sql.Types.VARCHAR)
        .param("state", state, java.sql.Types.VARCHAR)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Optional<Row> find(long id) {
    return jdbc.sql(SELECT_ROW + " WHERE id = :id")
        .param("id", id)
        .query(StoredFileRetentionRepository::map)
        .optional();
  }

  public void lockRow(long id) {
    jdbc.sql("SELECT id FROM stored_file_retention WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query(Long.class)
        .optional();
  }

  record DeletionTrace(Timestamp claim, boolean claimSettled, int attempts) {}

  Optional<DeletionTrace> deletionTrace(long id) {
    return jdbc.sql(
            "SELECT claimed_at, attempt_count, claimed_at IS NULL OR claimed_at < clock_timestamp()"
                + " - interval '30 minutes' AS settled FROM stored_file_retention WHERE id = :id AND"
                + " status = 'PENDING'")
        .param("id", id)
        .query(
            (rs, n) ->
                new DeletionTrace(
                    rs.getTimestamp("claimed_at"),
                    rs.getBoolean("settled"),
                    rs.getInt("attempt_count")))
        .optional();
  }

  public int hold(long id, Instant until, String reason, long operatorId, Instant now) {
    return hold(id, until, reason, operatorId, now, null, null);
  }

  public int hold(
      long id,
      Instant until,
      String reason,
      long operatorId,
      Instant now,
      Timestamp claimWithOriginals,
      Integer attempts) {
    int updated =
        jdbc.sql(
                "UPDATE stored_file_retention SET hold_until = :until, hold_reason = :reason,"
                    + " hold_operator_id = :operator, claimed_at = NULL, updated_at = :now WHERE id"
                    + " = :id AND status = 'PENDING' AND (claimed_at IS NULL OR claimed_at ="
                    + " CAST(:claim AS timestamptz)) AND (CAST(:attempts AS int) IS NULL OR"
                    + " attempt_count = :attempts) AND ((target_type = 'IMPORT_SOURCE_FILE' AND"
                    + " EXISTS"
                    + " (SELECT 1 FROM import_batch b WHERE b.id = target_id)) OR (target_type ="
                    + " 'REGISTRATION_EVIDENCE' AND EXISTS (SELECT 1 FROM office_registration r"
                    + " WHERE r.id = target_id)))")
            .param("until", Timestamp.from(until))
            .param("claim", claimWithOriginals, java.sql.Types.TIMESTAMP)
            .param("attempts", attempts, java.sql.Types.INTEGER)
            .param("reason", reason)
            .param("operator", operatorId)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .update();
    if (updated > 0) {
      insertEvent(id, "HELD", 0, null, operatorId, now);
    }
    return updated;
  }

  public int release(long id, long operatorId, Instant now) {
    int updated =
        jdbc.sql(
                "UPDATE stored_file_retention SET hold_until = NULL, hold_reason = NULL,"
                    + " hold_operator_id = NULL, updated_at = :now WHERE id = :id AND status ="
                    + " 'PENDING' AND hold_until IS NOT NULL")
            .param("now", Timestamp.from(now))
            .param("id", id)
            .update();
    if (updated > 0) {
      insertEvent(id, "RELEASED", 0, null, operatorId, now);
    }
    return updated;
  }

  private static Row map(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
    return new Row(
        rs.getLong("id"),
        rs.getString("target_type"),
        rs.getLong("target_id"),
        (Long) rs.getObject("office_id"),
        rs.getString("rule_code"),
        instant(rs, "anchor_at"),
        instant(rs, "due_at"),
        rs.getString("status"),
        rs.getInt("object_count"),
        rs.getInt("attempt_count"),
        instant(rs, "last_attempt_at"),
        rs.getString("last_error_code"),
        instant(rs, "deleted_at"),
        instant(rs, "hold_until"),
        rs.getString("hold_reason"),
        rs.getLong("hold_version"));
  }

  private static Instant instant(java.sql.ResultSet rs, String column)
      throws java.sql.SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
