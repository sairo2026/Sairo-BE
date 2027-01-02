package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.global.port.PartUploads.Kind;
import com.sairo.be.global.support.CleanupTimeLimit;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import java.sql.Array;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Repository
public class ImportUploadRepository {

  public static final String INTERNAL_ERROR = "INTERNAL_ERROR";
  public static final String SHEET_REQUIRED = "SHEET_REQUIRED";
  private static final int CANCEL_LIMIT = 500;

  public record Upload(
      long id,
      long officeId,
      long membershipId,
      long sessionId,
      ImportTargetType targetType,
      String fileName,
      long fileSize,
      String fileSha256,
      int partBytes,
      int partCount,
      String status,
      String failureCode,
      Integer totalRows,
      Integer totalFiles,
      int createdFiles,
      int createdRows,
      int runAttempts,
      Instant createdAt,
      Instant updatedAt,
      String selectedSheet,
      List<String> sheetNames) {

    public boolean uploading() {
      return "UPLOADING".equals(status);
    }

    public boolean retryable() {
      return "FAILED".equals(status) && keepsParts(failureCode);
    }

    public boolean sheetRequired() {
      return "FAILED".equals(status) && SHEET_REQUIRED.equals(failureCode);
    }

    public String newObjectKey() {
      return "import-batches/" + officeId + "/uploads/" + id + "/" + UUID.randomUUID();
    }

    public int sizeOf(int partNo) {
      return partNo < partCount - 1
          ? partBytes
          : (int) (fileSize - (long) partBytes * (partCount - 1));
    }
  }

  public record NewUpload(
      long officeId,
      long membershipId,
      long sessionId,
      ImportTargetType targetType,
      String fileName,
      long fileSize,
      String fileSha256,
      int partBytes,
      int partCount) {}

  public static boolean keepsParts(String failureCode) {
    return INTERNAL_ERROR.equals(failureCode) || SHEET_REQUIRED.equals(failureCode);
  }

  public record Part(int partNo, String objectKey, String sha256) {}

  private static final String COLUMNS =
      "id, office_id, membership_id, session_id, target_type, file_name, file_size, file_sha256,"
          + " part_bytes, part_count, status, failure_code, total_rows, total_files,"
          + " created_files, created_rows, run_attempts, created_at, updated_at,"
          + " selected_sheet_name, sheet_names";
  private static final String CLAIMED =
      " WHERE id = :id AND status = 'SPLITTING' AND run_token = :token";

  private final JdbcClient jdbc;

  public ImportUploadRepository(JdbcClient jdbc) {
    this.jdbc = jdbc;
  }

  public long insert(NewUpload upload, Instant now) {
    return jdbc.sql(
            """
            INSERT INTO import_upload (office_id, membership_id, session_id, target_type,
                file_name, file_size, file_sha256, part_bytes, part_count, created_at,
                updated_at)
            VALUES (:office, :member, :session, :type, :name, :size, :sha, :partBytes, :parts,
                :now, :now)
            RETURNING id
            """)
        .param("office", upload.officeId())
        .param("member", upload.membershipId())
        .param("session", upload.sessionId())
        .param("type", upload.targetType().name())
        .param("name", upload.fileName())
        .param("size", upload.fileSize())
        .param("sha", upload.fileSha256())
        .param("partBytes", upload.partBytes())
        .param("parts", upload.partCount())
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Optional<Upload> find(long officeId, long membershipId, long id, boolean lock) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_upload WHERE id = :id AND office_id = :office"
                + " AND membership_id = :member AND kind = 'IMPORT'"
                + (lock ? " FOR UPDATE" : ""))
        .param("id", id)
        .param("office", officeId)
        .param("member", membershipId)
        .query(ImportUploadRepository::map)
        .optional();
  }

  public Optional<Upload> findById(long id) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM import_upload WHERE id = :id")
        .param("id", id)
        .query(ImportUploadRepository::map)
        .optional();
  }

  public Optional<Upload> findResumable(
      long officeId,
      long membershipId,
      ImportTargetType type,
      long size,
      String sha256,
      Long sessionId) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_upload u WHERE office_id = :office AND membership_id = :member"
                + " AND status = 'UPLOADING' AND target_type = :type AND file_size = :size"
                + " AND file_sha256 = :sha"
                + (sessionId == null
                    ? " AND EXISTS (SELECT 1 FROM import_session s WHERE s.id = u.session_id"
                        + " AND s.auto_created)"
                    : " AND session_id = :session")
                + " ORDER BY id DESC LIMIT 1")
        .param("office", officeId)
        .param("member", membershipId)
        .param("type", type.name())
        .param("size", size)
        .param("sha", sha256)
        .param("session", sessionId)
        .query(ImportUploadRepository::map)
        .optional();
  }

  public Optional<Upload> findDuplicate(
      long officeId,
      long membershipId,
      ImportTargetType type,
      long size,
      String sha256,
      Long sessionId) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_upload u WHERE office_id = :office AND membership_id = :member"
                + " AND (status IN ('SPLITTING', 'COMPLETED') OR created_files > 0"
                + " OR status = 'FAILED' AND failure_code IN ('INTERNAL_ERROR', 'SHEET_REQUIRED'))"
                + " AND target_type = :type AND file_size = :size AND file_sha256 = :sha"
                + (sessionId == null
                    ? " AND EXISTS (SELECT 1 FROM import_session s WHERE s.id = u.session_id"
                        + " AND s.auto_created)"
                    : " AND session_id = :session")
                + " ORDER BY id DESC LIMIT 1")
        .param("office", officeId)
        .param("member", membershipId)
        .param("type", type.name())
        .param("size", size)
        .param("sha", sha256)
        .param("session", sessionId)
        .query(ImportUploadRepository::map)
        .optional();
  }

  public List<Upload> findBySession(long sessionId, int limit, boolean excludeContracts) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM import_upload WHERE session_id = :session"
                + (excludeContracts ? " AND target_type <> 'CONTRACT'" : "")
                + " ORDER BY id DESC LIMIT :limit")
        .param("session", sessionId)
        .param("limit", limit)
        .query(ImportUploadRepository::map)
        .list();
  }

  public int countActive(long officeId) {
    return jdbc.sql(
            "SELECT count(*) FROM import_upload WHERE office_id = :office AND kind = 'IMPORT'"
                + " AND status IN ('UPLOADING', 'SPLITTING')")
        .param("office", officeId)
        .query(Integer.class)
        .single();
  }

  public List<Part> parts(long uploadId) {
    return jdbc.sql(
            "SELECT part_no, object_key, part_sha256 FROM import_upload_part"
                + " WHERE upload_id = :id ORDER BY part_no")
        .param("id", uploadId)
        .query((rs, n) -> new Part(rs.getInt(1), rs.getString(2), rs.getString(3)))
        .list();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
  public List<Part> leftoverParts(long uploadId) {
    CleanupTimeLimit.apply(jdbc);
    return parts(uploadId);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void deletePartRows(long uploadId, List<Integer> partNos) {
    if (partNos.isEmpty()) {
      return;
    }
    CleanupTimeLimit.apply(jdbc);
    jdbc.sql("DELETE FROM import_upload_part WHERE upload_id = :id AND part_no IN (:parts)")
        .param("id", uploadId)
        .param("parts", partNos)
        .update();
  }

  public void insertPart(long uploadId, Part part, Instant now) {
    jdbc.sql(
            """
            INSERT INTO import_upload_part (upload_id, part_no, object_key, part_sha256, created_at)
            VALUES (:id, :part, :key, :sha, :now)
            """)
        .param("id", uploadId)
        .param("part", part.partNo())
        .param("key", part.objectKey())
        .param("sha", part.sha256())
        .param("now", Timestamp.from(now))
        .update();
    touch(uploadId, now);
  }

  public void insertOperatorAttachmentPart(long uploadId, Part part, Instant now) {
    boolean added =
        jdbc.sql("SELECT public.sairo_add_operator_attachment_part(:id, :part, :key, :sha, :now)")
            .param("id", uploadId)
            .param("part", part.partNo())
            .param("key", part.objectKey())
            .param("sha", part.sha256())
            .param("now", Timestamp.from(now))
            .query((rs, n) -> rs.getObject(1) != null)
            .single();
    if (!added) {
      throw new IllegalStateException("운영자 첨부의 조각을 기록하지 못했습니다.");
    }
    touch(uploadId, now);
  }

  private void touch(long uploadId, Instant now) {
    jdbc.sql("UPDATE import_upload SET updated_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", uploadId)
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<PendingFile> releaseParts(long uploadId) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            WITH released AS (
                DELETE FROM import_upload_part
                 WHERE upload_id = :id AND object_key ~ :owned RETURNING object_key)
            INSERT INTO deletion_pending_object (target_type, target_id, object_key)
            SELECT :type, :id, object_key FROM released
            ON CONFLICT DO NOTHING RETURNING object_key
            """)
        .param("id", uploadId)
        .param("type", PendingFiles.Kind.UPLOAD_PART.name())
        .param("owned", PendingFiles.Kind.UPLOAD_PART.wholeKey())
        .query(
            (rs, n) ->
                new PendingFile(
                    PendingFiles.Kind.UPLOAD_PART, uploadId, rs.getString("object_key")))
        .list();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void postponeCleanup(long uploadId, Instant now) {
    CleanupTimeLimit.apply(jdbc);
    touch(uploadId, now);
  }

  public boolean selectSheet(long id, String sheetName) {
    return jdbc.sql(
                "UPDATE import_upload SET selected_sheet_name = :sheet WHERE id = :id"
                    + " AND status IN ('UPLOADING', 'FAILED') AND total_files IS NULL")
            .param("sheet", sheetName)
            .param("id", id)
            .update()
        == 1;
  }

  public boolean saveSheets(long id, int token, List<String> names, Instant now) {
    return jdbc.sql(
                "UPDATE import_upload SET sheet_names = :names, heartbeat_at = :now,"
                    + " updated_at = :now"
                    + CLAIMED)
            .param("names", names.toArray(String[]::new))
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public void startSplitting(long id, Instant now) {
    jdbc.sql(
            "UPDATE import_upload SET status = 'SPLITTING', failure_code = NULL, run_attempts = 0,"
                + " heartbeat_at = NULL, updated_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void cancel(long id, Instant now) {
    jdbc.sql(
            "UPDATE import_upload SET status = 'CANCELLED', run_token = run_token + 1,"
                + " updated_at = :now WHERE id = :id AND status <> 'COMPLETED'")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public Optional<Integer> claim(long id, Instant now, Instant staleBefore) {
    return jdbc.sql(
            """
            UPDATE import_upload
               SET run_token = run_token + 1, run_attempts = run_attempts + 1, heartbeat_at = :now
             WHERE id = :id AND status = 'SPLITTING'
               AND (heartbeat_at IS NULL OR heartbeat_at < :stale)
            RETURNING run_token
            """)
        .param("now", Timestamp.from(now))
        .param("stale", Timestamp.from(staleBefore))
        .param("id", id)
        .query(Integer.class)
        .optional();
  }

  public boolean beat(long id, int token, Instant now) {
    return jdbc.sql("UPDATE import_upload SET heartbeat_at = :now" + CLAIMED)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public boolean saveTotals(
      long id, int token, String sheetName, int rows, int files, Instant now) {
    return jdbc.sql(
                "UPDATE import_upload SET total_rows = :rows, total_files = :files,"
                    + " selected_sheet_name = :sheet,"
                    + " heartbeat_at = :now, updated_at = :now"
                    + CLAIMED)
            .param("rows", rows)
            .param("files", files)
            .param("sheet", sheetName)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public boolean advance(long id, int token, int fileNo, int rows, Instant now) {
    return jdbc.sql(
                "UPDATE import_upload SET created_files = :file,"
                    + " created_rows = created_rows + :rows, heartbeat_at = :now,"
                    + " updated_at = :now"
                    + CLAIMED
                    + " AND created_files = :file - 1")
            .param("file", fileNo)
            .param("rows", rows)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public boolean complete(long id, int token, Instant now) {
    return jdbc.sql(
                "UPDATE import_upload SET status = 'COMPLETED', failure_code = NULL,"
                    + " updated_at = :now"
                    + CLAIMED
                    + " AND created_files = total_files AND created_rows = total_rows")
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public boolean fail(long id, int token, String failureCode, Instant now) {
    return jdbc.sql(
                "UPDATE import_upload SET status = 'FAILED', failure_code = :code,"
                    + " updated_at = :now"
                    + CLAIMED)
            .param("code", failureCode)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public List<Long> findStalled(Instant staleBefore, int limit) {
    return jdbc.sql(
            """
            SELECT id FROM import_upload
             WHERE status = 'SPLITTING' AND COALESCE(heartbeat_at, updated_at) < :stale
             ORDER BY id LIMIT :limit
            """)
        .param("stale", Timestamp.from(staleBefore))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int cancelIdle(Instant before, Instant now) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            UPDATE import_upload SET status = 'CANCELLED', updated_at = :now
             WHERE id IN (SELECT id FROM import_upload
                           WHERE status = 'UPLOADING' AND updated_at < :before
                           ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED)
            """)
        .param("limit", CANCEL_LIMIT)
        .param("now", Timestamp.from(now))
        .param("before", Timestamp.from(before))
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int cancelIdle(Kind kind, Instant before, Instant now) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            UPDATE import_upload SET status = 'CANCELLED', updated_at = :now
             WHERE id IN (SELECT id FROM import_upload
                           WHERE kind = :kind AND status = 'UPLOADING' AND updated_at < :before
                           ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED)
            """)
        .param("limit", CANCEL_LIMIT)
        .param("kind", kind.name())
        .param("now", Timestamp.from(now))
        .param("before", Timestamp.from(before))
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int expireFailed(Instant before, Instant now) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            "UPDATE import_upload SET failure_code = 'EXPIRED', updated_at = :now WHERE status ="
                + " 'FAILED' AND failure_code IN ('INTERNAL_ERROR', 'SHEET_REQUIRED') AND"
                + " updated_at < :before")
        .param("now", Timestamp.from(now))
        .param("before", Timestamp.from(before))
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public int deleteFinishedDocuments(Instant before) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            DELETE FROM import_upload u
             WHERE u.kind <> 'IMPORT' AND u.status <> 'UPLOADING' AND u.updated_at < :before
               AND NOT EXISTS (SELECT FROM import_upload_part p WHERE p.upload_id = u.id)
            """)
        .param("before", Timestamp.from(before))
        .update();
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<Long> findWithLeftoverParts(int limit) {
    CleanupTimeLimit.apply(jdbc);
    return jdbc.sql(
            """
            SELECT u.id FROM import_upload u
             WHERE u.id IN (SELECT upload_id FROM import_upload_part)
               AND (u.status IN ('COMPLETED', 'CANCELLED')
                    OR (u.status = 'FAILED' AND u.failure_code NOT IN ('INTERNAL_ERROR', 'SHEET_REQUIRED')))
             ORDER BY u.updated_at, u.id LIMIT :limit
            """)
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  private static Upload map(ResultSet rs, int rowNum) throws SQLException {
    return new Upload(
        rs.getLong("id"),
        rs.getLong("office_id"),
        rs.getLong("membership_id"),
        rs.getLong("session_id"),
        ImportTargetType.valueOf(rs.getString("target_type")),
        rs.getString("file_name"),
        rs.getLong("file_size"),
        rs.getString("file_sha256"),
        rs.getInt("part_bytes"),
        rs.getInt("part_count"),
        rs.getString("status"),
        rs.getString("failure_code"),
        rs.getObject("total_rows", Integer.class),
        rs.getObject("total_files", Integer.class),
        rs.getInt("created_files"),
        rs.getInt("created_rows"),
        rs.getInt("run_attempts"),
        rs.getTimestamp("created_at").toInstant(),
        rs.getTimestamp("updated_at").toInstant(),
        rs.getString("selected_sheet_name"),
        names(rs.getArray("sheet_names")));
  }

  private static List<String> names(Array names) throws SQLException {
    return names == null ? null : List.of((String[]) names.getArray());
  }
}
