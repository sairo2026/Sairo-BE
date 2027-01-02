package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ImportSessionRepository {

  public static final String EXECUTE = "EXECUTE";
  public static final String RETRY = "RETRY";

  public record Session(
      long id,
      long officeId,
      long createdByMembershipId,
      String name,
      String status,
      String runMode,
      Long runMembershipId,
      Long runManagingMembershipId,
      Instant runRequestedAt,
      long runGeneration,
      int runPosition,
      int runFiles,
      String stoppedReason,
      Long stoppedBatchId,
      List<SkippedFile> skippedFiles,
      Instant createdAt,
      Instant updatedAt) {

    public boolean running() {
      return "RUNNING".equals(status);
    }
  }

  public record SkippedFile(long batchId, String reason) {}

  public record Totals(
      int files,
      int waitingMapping,
      int ready,
      int executing,
      int completed,
      int failed,
      int cancelled,
      long rows,
      long succeededRows,
      long failedRows,
      long skippedRows) {

    public static final Totals EMPTY = new Totals(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
  }

  public record Next(long batchId, long version, ImportTargetType targetType) {}

  public record StoppedFile(long batchId, String failureReason, boolean last) {}

  public record Target(long batchId, long version, boolean runnable) {}

  private static final String COLUMNS =
      "id, office_id, created_by_membership_id, name, status, run_mode, run_membership_id,"
          + " run_managing_membership_id, run_requested_at, run_generation, run_position,"
          + " COALESCE(cardinality(run_batch_ids), 0) AS run_files, stopped_reason,"
          + " stopped_batch_id, created_at, updated_at,"
          + " CASE WHEN run_skip_generation = run_generation THEN run_skipped_batch_ids END"
          + " AS skipped_ids,"
          + " CASE WHEN run_skip_generation = run_generation THEN run_skip_reasons END"
          + " AS skip_reasons";
  private static final String READY = "b.status IN ('MAPPING', 'PREVIEW')";
  private static final String RETRYABLE =
      "b.status IN ('COMPLETED', 'FAILED')"
          + " AND COALESCE(b.row_count, 0) > COALESCE(b.succeeded_count, 0)"
          + " + COALESCE(b.skipped_duplicate_count, 0)";

  private static final String UNFINISHED =
      """
      SELECT w.id AS batch_id, CAST(NULL AS bigint) AS upload_id, 'NOT_STARTED' AS reason
        FROM import_batch w
       WHERE w.session_id = :session AND w.target_type IN ('CUSTOMER', 'PROPERTY')
         AND w.status IN ('UPLOADED', 'MAPPING', 'PREVIEW') AND w.file_deleted_at IS NULL
      UNION ALL
      SELECT NULL, u.id, CASE u.status WHEN 'FAILED' THEN 'UPLOAD_FAILED' ELSE u.status END
        FROM import_upload u
       WHERE u.session_id = :session AND u.target_type IN ('CUSTOMER', 'PROPERTY')
         AND (u.status IN ('UPLOADING', 'SPLITTING')
              OR u.status = 'FAILED' AND u.failure_code IN ('INTERNAL_ERROR', 'SHEET_REQUIRED'))
      """;
  private static final String NOT_WAITING =
      " (CAST(:since AS timestamptz) IS NULL OR s.updated_at < :since"
          + " OR NOT EXISTS (SELECT 1 FROM import_batch c"
          + " WHERE c.id = s.run_batch_ids[s.run_position + 1] AND c.target_type = 'CONTRACT')"
          + " OR NOT EXISTS ("
          + UNFINISHED.replace(":session", "s.id")
          + ")) ";

  private final JdbcClient jdbc;

  public ImportSessionRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public long insert(long officeId, long membershipId, String name, Instant now) {
    return insert(officeId, membershipId, name, false, now);
  }

  public long insertForUpload(long officeId, long membershipId, String name, Instant now) {
    return insert(officeId, membershipId, name, true, now);
  }

  private long insert(
      long officeId, long membershipId, String name, boolean autoCreated, Instant now) {
    return jdbc.sql(
            """
            INSERT INTO import_session (office_id, created_by_membership_id, name, auto_created,
                created_at, updated_at)
            VALUES (:office, :member, :name, :auto, :now, :now)
            RETURNING id
            """)
        .param("office", officeId)
        .param("member", membershipId)
        .param("name", name)
        .param("auto", autoCreated)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Optional<Session> find(long officeId, long id, boolean lock) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_session WHERE id = :id AND office_id = :office"
                + (lock ? " FOR UPDATE" : ""))
        .param("id", id)
        .param("office", officeId)
        .query(ImportSessionRepository::map)
        .optional();
  }

  public Optional<Session> lockRunning(long id) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_session WHERE id = :id AND status = 'RUNNING' FOR UPDATE")
        .param("id", id)
        .query(ImportSessionRepository::map)
        .optional();
  }

  public List<Session> list(long officeId, Long membershipId, int limit, long offset) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_session WHERE office_id = :office"
                + (membershipId == null ? "" : " AND created_by_membership_id = :member")
                + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
        .param("office", officeId)
        .param("member", membershipId)
        .param("limit", limit)
        .param("offset", offset)
        .query(ImportSessionRepository::map)
        .list();
  }

  public List<Long> withContracts(List<Long> sessionIds) {
    if (sessionIds.isEmpty()) {
      return List.of();
    }
    return jdbc.sql(
            """
            SELECT session_id FROM import_batch
             WHERE session_id IN (:ids) AND target_type = 'CONTRACT'
            UNION
            SELECT session_id FROM import_upload
             WHERE session_id IN (:ids) AND target_type = 'CONTRACT'
            """)
        .param("ids", sessionIds)
        .query(Long.class)
        .list();
  }

  public Map<Long, Totals> totals(List<Long> sessionIds) {
    return totals(sessionIds, false);
  }

  public Map<Long, Totals> totals(List<Long> sessionIds, boolean excludeContracts) {
    if (sessionIds.isEmpty()) {
      return Map.of();
    }
    Map<Long, Totals> totals = new HashMap<>();
    jdbc.sql(
            """
            SELECT b.session_id, count(*),
                   count(*) FILTER (WHERE status = 'UPLOADED'),
                   count(*) FILTER (WHERE status IN ('MAPPING', 'PREVIEW')),
                   count(*) FILTER (WHERE status = 'EXECUTING'),
                   count(*) FILTER (WHERE status = 'COMPLETED'),
                   count(*) FILTER (WHERE status = 'FAILED'),
                   count(*) FILTER (WHERE status = 'CANCELLED'),
                   COALESCE(sum(row_count), 0),
                   COALESCE(sum(CASE WHEN status = 'EXECUTING' THEN r.succeeded
                                     ELSE succeeded_count END), 0),
                   COALESCE(sum(CASE WHEN status = 'EXECUTING' THEN r.failed
                                     ELSE failed_count END), 0),
                   COALESCE(sum(CASE WHEN status = 'EXECUTING' THEN r.skipped
                                     ELSE skipped_duplicate_count END), 0)
              FROM import_batch b
              LEFT JOIN LATERAL (
                SELECT count(*) FILTER (WHERE result = 'SUCCEEDED') AS succeeded,
                       count(*) FILTER (WHERE result = 'FAILED') AS failed,
                       count(*) FILTER (WHERE result = 'SKIPPED') AS skipped
                  FROM import_row_result WHERE batch_id = b.id AND b.status = 'EXECUTING'
              ) r ON TRUE
             WHERE b.session_id IN (:ids) AND (NOT :exclude OR b.target_type <> 'CONTRACT')
             GROUP BY b.session_id
            """)
        .param("exclude", excludeContracts)
        .param("ids", sessionIds)
        .query(
            (rs, n) ->
                totals.put(
                    rs.getLong(1),
                    new Totals(
                        rs.getInt(2),
                        rs.getInt(3),
                        rs.getInt(4),
                        rs.getInt(5),
                        rs.getInt(6),
                        rs.getInt(7),
                        rs.getInt(8),
                        rs.getLong(9),
                        rs.getLong(10),
                        rs.getLong(11),
                        rs.getLong(12))))
        .list();
    return totals;
  }

  public List<Long> fileIds(long sessionId, boolean excludeContracts) {
    return jdbc.sql(
            "SELECT id FROM import_batch WHERE session_id = :id"
                + (excludeContracts ? " AND target_type <> 'CONTRACT'" : "")
                + " ORDER BY id")
        .param("id", sessionId)
        .query(Long.class)
        .list();
  }

  public int countFiles(long sessionId) {
    return jdbc.sql("SELECT count(*) FROM import_batch WHERE session_id = :id")
        .param("id", sessionId)
        .query(Integer.class)
        .single();
  }

  public boolean approvedMember(long officeId, long membershipId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM office_membership WHERE id = :id AND office_id = :office"
                + " AND status = 'APPROVED')")
        .param("id", membershipId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public void start(
      long id, String mode, long membershipId, Long managingId, List<Target> targets, Instant now) {
    jdbc.sql(
            """
            UPDATE import_session
               SET status = 'RUNNING', run_mode = :mode, run_membership_id = :member,
                   run_managing_membership_id = :managing, run_requested_at = :now,
                   run_generation = run_generation + 1,
                   run_batch_ids = :batches, run_batch_versions = :versions, run_position = 0,
                   stopped_reason = NULL, stopped_batch_id = NULL, updated_at = :now
             WHERE id = :id
            """)
        .param("mode", mode)
        .param("member", membershipId)
        .param("managing", managingId)
        .param("batches", targets.stream().map(Target::batchId).toArray(Long[]::new))
        .param("versions", targets.stream().map(Target::version).toArray(Long[]::new))
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void stop(Session run, String reason, Long batchId, Instant now) {
    jdbc.sql(
            """
            UPDATE import_session
               SET status = 'IDLE', stopped_reason = :reason, stopped_batch_id = :batch,
                   updated_at = :now
             WHERE id = :id AND status = 'RUNNING' AND run_generation = :generation
               AND run_position = :position
            """)
        .param("generation", run.runGeneration())
        .param("position", run.runPosition())
        .param("reason", reason)
        .param("batch", batchId)
        .param("now", Timestamp.from(now))
        .param("id", run.id())
        .update();
  }

  public boolean hasExecuting(long sessionId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM import_batch WHERE session_id = :id"
                + " AND status = 'EXECUTING')")
        .param("id", sessionId)
        .query(Boolean.class)
        .single();
  }

  public List<Target> targets(
      long sessionId, String mode, List<Long> batchIds, boolean excludeContracts) {
    return jdbc.sql(
            "SELECT b.id, b.version, ("
                + (RETRY.equals(mode) ? RETRYABLE : READY)
                + " AND b.file_deleted_at IS NULL"
                + " AND NOT EXISTS (SELECT 1 FROM import_support_request r"
                + " WHERE r.import_batch_id = b.id AND r.status NOT IN ('CANCELLED','REJECTED')))"
                + " FROM import_batch b WHERE b.id = ANY(:batches) AND b.session_id = :id"
                + (excludeContracts ? " AND b.target_type <> 'CONTRACT'" : "")
                + " ORDER BY CASE b.target_type WHEN 'CUSTOMER' THEN 1 WHEN 'PROPERTY' THEN 2"
                + " ELSE 3 END, b.id")
        .param("batches", batchIds.toArray(Long[]::new))
        .param("id", sessionId)
        .query((rs, n) -> new Target(rs.getLong(1), rs.getLong(2), rs.getBoolean(3)))
        .list();
  }

  public Optional<Next> next(long sessionId) {
    return jdbc.sql(
            """
            SELECT b.id, s.run_batch_versions[s.run_position + 1], b.target_type
              FROM import_session s
              JOIN import_batch b ON b.id = s.run_batch_ids[s.run_position + 1]
             WHERE s.id = :id
            """)
        .param("id", sessionId)
        .query(
            (rs, n) ->
                new Next(rs.getLong(1), rs.getLong(2), ImportTargetType.valueOf(rs.getString(3))))
        .optional();
  }

  public Optional<StoppedFile> stoppedFile(long sessionId, Collection<String> reasons) {
    return jdbc.sql(
            """
            SELECT b.id, b.failure_reason, f.place = s.run_position
              FROM import_session s
             CROSS JOIN LATERAL unnest(s.run_batch_ids) WITH ORDINALITY AS f(batch_id, place)
              JOIN import_batch b ON b.id = f.batch_id
             WHERE s.id = :id AND b.status = 'FAILED' AND b.failure_reason IN (:reasons)
             ORDER BY f.place DESC LIMIT 1
            """)
        .param("id", sessionId)
        .param("reasons", reasons)
        .query((rs, n) -> new StoppedFile(rs.getLong(1), rs.getString(2), rs.getBoolean(3)))
        .optional();
  }

  public void advance(Session run) {
    jdbc.sql(
            """
            UPDATE import_session SET run_position = run_position + 1
             WHERE id = :id AND status = 'RUNNING' AND run_generation = :generation
               AND run_position = :position
            """)
        .param("id", run.id())
        .param("generation", run.runGeneration())
        .param("position", run.runPosition())
        .update();
  }

  public void skip(Session run, Next file, String reason) {
    jdbc.sql(
            """
            UPDATE import_session
               SET run_position = run_position + 1,
                   run_skipped_batch_ids = array_append(
                       CASE WHEN run_skip_generation = run_generation
                            THEN run_skipped_batch_ids END, CAST(:batch AS bigint)),
                   run_skip_reasons = array_append(
                       CASE WHEN run_skip_generation = run_generation
                            THEN run_skip_reasons END, CAST(:reason AS text)),
                   run_skip_generation = run_generation
             WHERE id = :id AND status = 'RUNNING' AND run_generation = :generation
               AND run_position = :position
               AND run_batch_ids[run_position + 1] = :batch
               AND run_batch_versions[run_position + 1] = :version
            """)
        .param("id", run.id())
        .param("generation", run.runGeneration())
        .param("position", run.runPosition())
        .param("batch", file.batchId())
        .param("version", file.version())
        .param("reason", reason)
        .update();
  }

  public List<Target> queued(long sessionId) {
    return jdbc.sql(
            """
            SELECT f.batch_id, f.version
              FROM import_session s
             CROSS JOIN LATERAL unnest(s.run_batch_ids, s.run_batch_versions)
                   WITH ORDINALITY AS f(batch_id, version, place)
             WHERE s.id = :id AND f.place > s.run_position
             ORDER BY f.place
            """)
        .param("id", sessionId)
        .query((rs, n) -> new Target(rs.getLong(1), rs.getLong(2), true))
        .list();
  }

  public void requeue(
      Session run, List<Target> queue, List<SkippedFile> skippedFiles, Instant now) {
    jdbc.sql(
            """
            UPDATE import_session
               SET run_batch_ids = trim_array(run_batch_ids,
                       cardinality(run_batch_ids) - run_position) || :batches,
                   run_batch_versions = trim_array(run_batch_versions,
                       cardinality(run_batch_versions) - run_position) || :versions,
                   run_skipped_batch_ids = :skipped, run_skip_reasons = :reasons,
                   run_skip_generation = run_generation, updated_at = :now
             WHERE id = :id AND status = 'RUNNING' AND run_generation = :generation
               AND run_position = :position
            """)
        .param("batches", queue.stream().map(Target::batchId).toArray(Long[]::new))
        .param("versions", queue.stream().map(Target::version).toArray(Long[]::new))
        .param("skipped", skippedFiles.stream().map(SkippedFile::batchId).toArray(Long[]::new))
        .param("reasons", skippedFiles.stream().map(SkippedFile::reason).toArray(String[]::new))
        .param("now", Timestamp.from(now))
        .param("id", run.id())
        .param("generation", run.runGeneration())
        .param("position", run.runPosition())
        .update();
  }

  public record WaitingFile(Long batchId, Long uploadId, String reason) {}

  public List<WaitingFile> waitingFor(long sessionId, int limit) {
    return jdbc.sql(
            "SELECT batch_id, upload_id, reason FROM ("
                + UNFINISHED
                + ") f ORDER BY 1, 2 LIMIT :limit")
        .param("session", sessionId)
        .param("limit", limit)
        .query(
            (rs, n) ->
                new WaitingFile(
                    rs.getObject(1, Long.class), rs.getObject(2, Long.class), rs.getString(3)))
        .list();
  }

  public List<Long> runningInOfficeOf(long batchId, int limit, Instant waitingSince) {
    return jdbc.sql(
            "SELECT s.id FROM import_session s JOIN import_batch b ON b.office_id = s.office_id"
                + " WHERE b.id = :id AND s.status = 'RUNNING' AND "
                + NOT_WAITING
                + " ORDER BY s.id LIMIT :limit")
        .param("id", batchId)
        .param("since", waitingSince == null ? null : Timestamp.from(waitingSince))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public List<Long> runningIdle(int limit, Instant waitingSince) {
    return jdbc.sql(
            """
            SELECT s.id FROM import_session s
             WHERE s.status = 'RUNNING'
               AND NOT EXISTS (SELECT 1 FROM import_batch b
                                WHERE b.session_id = s.id AND b.status = 'EXECUTING')
               AND
            """
                + NOT_WAITING
                + " ORDER BY s.run_requested_at LIMIT :limit")
        .param("since", waitingSince == null ? null : Timestamp.from(waitingSince))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public int copyMapping(long fromVersionId, long toVersionId) {
    return jdbc.sql(
            """
            INSERT INTO import_mapping_item (mapping_version_id, source_column, target_field,
                confidence)
            SELECT :target, source_column, target_field, confidence
              FROM import_mapping_item
             WHERE mapping_version_id = :source AND target_field <> 'EXCLUDED:EMPTY'
             ORDER BY id
            """)
        .param("target", toVersionId)
        .param("source", fromVersionId)
        .update();
  }

  private static Session map(ResultSet rs, int rowNum) throws SQLException {
    return new Session(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getLong("created_by_membership_id"),
        rs.getString("name"),
        rs.getString("status"),
        rs.getString("run_mode"),
        rs.getObject("run_membership_id", Long.class),
        rs.getObject("run_managing_membership_id", Long.class),
        instant(rs, "run_requested_at"),
        rs.getLong("run_generation"),
        rs.getInt("run_position"),
        rs.getInt("run_files"),
        rs.getString("stopped_reason"),
        rs.getObject("stopped_batch_id", Long.class),
        skippedFiles(rs),
        instant(rs, "created_at"),
        instant(rs, "updated_at"));
  }

  private static List<SkippedFile> skippedFiles(ResultSet rs) throws SQLException {
    Array ids = rs.getArray("skipped_ids");
    Array reasons = rs.getArray("skip_reasons");
    if (ids == null || reasons == null) {
      return List.of();
    }
    Long[] batchIds = (Long[]) ids.getArray();
    String[] texts = (String[]) reasons.getArray();
    return IntStream.range(0, Math.min(batchIds.length, texts.length))
        .mapToObj(index -> new SkippedFile(batchIds[index], texts[index]))
        .toList();
  }

  private static Instant instant(ResultSet rs, String column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
