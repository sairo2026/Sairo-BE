package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.BulkItemResult;
import com.sairo.be.domain.migration.entity.BulkJobStatus;
import com.sairo.be.domain.migration.repository.BulkJobRepository.ReasonCount;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Recipient;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Viewer;
import com.sairo.be.global.support.VersionedId;
import com.sairo.be.global.support.WorkEditPolicy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PropertyActivationRepository {

  public static final String SESSION = "IMPORT_SESSION";
  public static final String BATCH = "IMPORT_BATCH";
  public static final String FILTER = "FILTER";
  public static final String ITEMS = "ITEMS";

  public record Activation(
      long id,
      long officeId,
      String kind,
      String status,
      String scope,
      Long sessionId,
      Long batchId,
      String filter,
      Long sourceId,
      Long managingMembershipId,
      Long unresolvedManagerId,
      boolean afterImport,
      boolean filesListed,
      long createdByMembershipId,
      Integer total,
      long afterTargetId,
      long succeeded,
      long unchanged,
      long failed,
      String stopReason,
      Instant waitingSince,
      Instant createdAt,
      Instant startedAt,
      Instant finishedAt) {

    public boolean active() {
      return finishedAt == null;
    }

    public boolean undo() {
      return "UNDO".equals(kind);
    }

    public boolean imported() {
      return SESSION.equals(scope) || BATCH.equals(scope);
    }

    @Override
    public String toString() {
      return "Activation[" + id + "]";
    }
  }

  public record NewActivation(
      long officeId,
      String kind,
      String status,
      String scope,
      Long sessionId,
      Long batchId,
      String filter,
      Long sourceId,
      Long managingMembershipId,
      Long unresolvedManagerId,
      boolean afterImport,
      long membershipId,
      Integer total) {
    @Override
    public String toString() {
      return "NewActivation[" + scope + "]";
    }
  }

  public record Child(
      long id, BulkJobStatus status, String failureReason, Long batchId, boolean settled) {}

  public record File(long batchId, long afterTargetId) {}

  public record Counts(long succeeded, long unchanged, long failed) {
    public static final Counts NONE = new Counts(0, 0, 0);
  }

  public record FileCounts(long listed, long finished, long waiting, long total, long added) {
    public static final FileCounts NONE = new FileCounts(0, 0, 0, 0, 0);
  }

  public record FileRow(
      long batchId,
      String name,
      String status,
      long total,
      long succeeded,
      long unchanged,
      long failed) {
    @Override
    public String toString() {
      return "FileRow[" + batchId + "]";
    }
  }

  public record ItemRow(
      long jobId,
      int itemNo,
      long propertyId,
      String name,
      long version,
      Long batchId,
      String result,
      String reason) {
    @Override
    public String toString() {
      return "ItemRow[redacted]";
    }
  }

  public record Listed(long id, long version, String address, String duplicateOverrideReason) {
    @Override
    public String toString() {
      return "Listed[redacted]";
    }
  }

  public record Waiting(boolean importing, boolean unstarted) {}

  public record Draft(String reason, String managerIssue, long count, long unassigned) {}

  public record Member(long id, String name) {
    @Override
    public String toString() {
      return "Member[" + id + "]";
    }
  }

  public record UndoItem(
      long jobId,
      int itemNo,
      long propertyId,
      long targetVersion,
      Long fileId,
      Long linkId,
      Long linkBatchId) {}

  private static final String COLUMNS =
      "a.id, a.office_id, a.kind, a.status, a.scope, a.session_id, a.batch_id, CAST(a.filter AS"
          + " text), a.source_activation_id, a.managing_membership_id, a.unresolved_manager_id,"
          + " a.after_import, a.files_listed, a.created_by_membership_id, a.total_count,"
          + " a.after_target_id, a.succeeded_count, a.unchanged_count, a.failed_count,"
          + " a.stop_reason, a.waiting_since, a.created_at, a.started_at, a.finished_at";

  private static final String MINE =
      """
      (a.created_by_membership_id = :viewer
        OR EXISTS (SELECT FROM import_batch b
                    WHERE b.id = a.batch_id AND b.uploaded_by_membership_id = :viewer)
        OR EXISTS (SELECT FROM import_session s
                    WHERE s.id = a.session_id AND s.created_by_membership_id = :viewer))
      """;

  private static final String IMPORTED = "a.scope IN ('IMPORT_SESSION', 'IMPORT_BATCH')";

  private static final String UNFINISHED =
      "b.target_type = 'PROPERTY' AND b.status NOT IN ('COMPLETED', 'FAILED', 'CANCELLED')";

  private static final String SUPPORTED =
      "EXISTS (SELECT FROM import_support_request r WHERE r.import_batch_id = b.id"
          + " AND r.status NOT IN ('CANCELLED', 'REJECTED'))";

  private static final String UNDOABLE =
      "i.result = 'SUCCEEDED' AND (i.undo_result IS NULL OR i.undo_result = 'FAILED')";

  private final JdbcClient jdbc;
  private final WorkEditPolicy editPolicy;

  public PropertyActivationRepository(JdbcClient jdbc, WorkEditPolicy editPolicy) {
    this.jdbc = jdbc;
    this.editPolicy = editPolicy;
  }

  public long insert(NewActivation activation, Instant now) {
    return jdbc.sql(
            """
            INSERT INTO property_activation (office_id, kind, status, scope, session_id, batch_id,
                filter, source_activation_id, managing_membership_id, unresolved_manager_id,
                after_import, created_by_membership_id, total_count, created_at, updated_at)
            VALUES (:office, :kind, :status, :scope, :session, :batch, CAST(:filter AS jsonb),
                :source, :manager, :unresolved, :after, :member, :total, :now, :now)
            RETURNING id
            """)
        .param("office", activation.officeId())
        .param("kind", activation.kind())
        .param("status", activation.status())
        .param("scope", activation.scope())
        .param("session", activation.sessionId())
        .param("batch", activation.batchId())
        .param("filter", activation.filter())
        .param("source", activation.sourceId())
        .param("manager", activation.managingMembershipId())
        .param("unresolved", activation.unresolvedManagerId())
        .param("after", activation.afterImport())
        .param("member", activation.membershipId())
        .param("total", activation.total())
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  public Optional<Activation> find(long officeId, long id) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM property_activation a WHERE a.id = :id AND a.office_id = :office")
        .param("id", id)
        .param("office", officeId)
        .query(PropertyActivationRepository::map)
        .optional();
  }

  public Optional<Activation> findActive(long id) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM property_activation a WHERE a.id = :id AND a.finished_at IS NULL")
        .param("id", id)
        .query(PropertyActivationRepository::map)
        .optional();
  }

  public Optional<Activation> lock(long id) {
    return jdbc.sql(
            "SELECT " + COLUMNS + " FROM property_activation a WHERE a.id = :id FOR UPDATE OF a")
        .param("id", id)
        .query(PropertyActivationRepository::map)
        .optional();
  }

  public boolean mine(long id, long membershipId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM property_activation a WHERE a.id = :id AND " + MINE + ")")
        .param("id", id)
        .param("viewer", membershipId)
        .query(Boolean.class)
        .single();
  }

  public List<Activation> list(
      long officeId,
      Viewer viewer,
      Long sessionId,
      Long batchId,
      Instant keptSince,
      int limit,
      long offset) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM property_activation a WHERE a.office_id = :office"
                + " AND (a.finished_at IS NULL OR a.finished_at >= :kept)"
                + (sessionId == null ? "" : " AND a.session_id = :session")
                + (batchId == null ? "" : " AND a.batch_id = :batch")
                + (viewer == null
                    ? ""
                    : " AND "
                        + MINE
                        + " AND (:assigns OR "
                        + IMPORTED
                        + ") AND (:imports OR NOT "
                        + IMPORTED
                        + ")")
                + " ORDER BY a.id DESC LIMIT :limit OFFSET :offset")
        .param("office", officeId)
        .param("kept", Timestamp.from(keptSince))
        .param("session", sessionId)
        .param("batch", batchId)
        .param("viewer", viewer == null ? null : viewer.membershipId())
        .param("assigns", viewer != null && viewer.assigns())
        .param("imports", viewer != null && viewer.imports())
        .param("limit", limit)
        .param("offset", offset)
        .query(PropertyActivationRepository::map)
        .list();
  }

  public Optional<Long> findRunning(
      long officeId, long membershipId, String scope, Long sessionId, Long batchId, String filter) {
    String same =
        switch (scope) {
          case SESSION -> " AND session_id = :session";
          case BATCH -> " AND batch_id = :batch";
          case FILTER ->
              " AND scope = 'FILTER' AND created_by_membership_id = :member"
                  + " AND filter = CAST(:filter AS jsonb)";
          default -> " AND false";
        };
    return jdbc.sql(
            "SELECT id FROM property_activation WHERE office_id = :office AND kind = 'ACTIVATE'"
                + " AND finished_at IS NULL"
                + same
                + " ORDER BY id LIMIT 1")
        .param("office", officeId)
        .param("member", membershipId)
        .param("session", sessionId)
        .param("batch", batchId)
        .param("filter", filter)
        .query(Long.class)
        .optional();
  }

  public Optional<Long> findRunningUndo(long sourceId) {
    return jdbc.sql(
            "SELECT id FROM property_activation WHERE source_activation_id = :source"
                + " AND finished_at IS NULL")
        .param("source", sourceId)
        .query(Long.class)
        .optional();
  }

  public int countActive(long officeId) {
    return jdbc.sql(
            "SELECT count(*) FROM property_activation WHERE office_id = :office"
                + " AND finished_at IS NULL")
        .param("office", officeId)
        .query(Integer.class)
        .single();
  }

  public List<Long> idle(Instant before, int limit) {
    return jdbc.sql(
            """
            SELECT a.id FROM property_activation a
             WHERE a.finished_at IS NULL AND a.updated_at < :before
               AND NOT EXISTS (SELECT FROM bulk_job j
                                WHERE j.activation_id = a.id AND j.status IN ('PENDING', 'RUNNING'))
             ORDER BY a.updated_at, a.id LIMIT :limit
            """)
        .param("before", Timestamp.from(before))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public List<Long> waitingFor(long batchId) {
    return jdbc.sql(
            """
            SELECT a.id FROM property_activation a
             WHERE a.batch_id = :batch AND a.finished_at IS NULL
            UNION
            SELECT a.id FROM import_batch b JOIN property_activation a ON a.session_id = b.session_id
             WHERE b.id = :batch AND a.finished_at IS NULL
            """)
        .param("batch", batchId)
        .query(Long.class)
        .list();
  }

  public List<Long> queuedInOfficeOf(long id, int limit) {
    return jdbc.sql(
            """
            SELECT a.id FROM property_activation me
              JOIN property_activation a ON a.office_id = me.office_id
             WHERE me.id = :id AND a.id <> me.id AND a.finished_at IS NULL AND a.status = 'RUNNING'
               AND NOT EXISTS (SELECT FROM bulk_job j
                                WHERE j.activation_id = a.id AND j.status IN ('PENDING', 'RUNNING'))
             ORDER BY a.id LIMIT :limit
            """)
        .param("id", id)
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public long importer(Activation activation) {
    String sql =
        activation.sessionId() != null
            ? "SELECT created_by_membership_id FROM import_session WHERE id = :id"
            : "SELECT uploaded_by_membership_id FROM import_batch WHERE id = :id";
    Long id = activation.sessionId() != null ? activation.sessionId() : activation.batchId();
    if (id == null) {
      return activation.createdByMembershipId();
    }
    return jdbc.sql(sql)
        .param("id", id)
        .query(Long.class)
        .optional()
        .orElse(activation.createdByMembershipId());
  }

  public Optional<Member> member(long officeId, long membershipId) {
    return jdbc.sql(
            "SELECT m.id, u.name FROM office_membership m JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :id AND m.office_id = :office")
        .param("id", membershipId)
        .param("office", officeId)
        .query((rs, n) -> new Member(rs.getLong(1), rs.getString(2)))
        .optional();
  }

  public int listFinishedFiles(Activation activation, boolean owner, int limit) {
    return jdbc.sql(
            """
            WITH found AS (
              SELECT b.id,
                     (b.status = 'COMPLETED' OR (b.status = 'FAILED' AND :first))
                       AND NOT %s
                       AND (:owner OR b.uploaded_by_membership_id = :member) AS usable
                FROM import_batch b
               WHERE b.office_id = :office AND (b.id = :batch OR b.session_id = :session)
                 AND b.target_type = 'PROPERTY'
                 AND b.status IN ('COMPLETED', 'FAILED', 'CANCELLED')
                 AND NOT EXISTS (SELECT FROM property_activation_file f
                                  WHERE f.activation_id = :id AND f.batch_id = b.id)
               ORDER BY b.id LIMIT :limit
            )
            INSERT INTO property_activation_file (activation_id, batch_id, status, total_count)
            SELECT :id, found.id, CASE WHEN usable THEN 'PENDING' ELSE 'SKIPPED' END,
                   CASE WHEN usable THEN (
                     SELECT count(*) FROM import_record_link l
                       JOIN property p ON p.id = l.target_entity_id AND p.office_id = l.office_id
                      WHERE l.batch_id = found.id AND l.target_entity_type = 'PROPERTY'
                        AND p.deleted_at IS NULL AND p.registration_stage = 'DRAFT') ELSE 0 END
              FROM found
            """
                .formatted(SUPPORTED))
        .param("first", !activation.filesListed())
        .param("owner", owner)
        .param("member", activation.createdByMembershipId())
        .param("office", activation.officeId())
        .param("batch", activation.batchId(), Types.BIGINT)
        .param("session", activation.sessionId(), Types.BIGINT)
        .param("id", activation.id())
        .param("limit", limit)
        .update();
  }

  public void markFilesListed(long id) {
    jdbc.sql("UPDATE property_activation SET files_listed = true WHERE id = :id")
        .param("id", id)
        .update();
  }

  public boolean hasUnlistedFile(Activation activation) {
    return jdbc.sql(
            """
            SELECT EXISTS (
              SELECT FROM import_batch b
               WHERE b.office_id = :office AND (b.id = :batch OR b.session_id = :session)
                 AND b.target_type = 'PROPERTY'
                 AND b.status IN ('COMPLETED', 'FAILED', 'CANCELLED')
                 AND NOT EXISTS (SELECT FROM property_activation_file f
                                  WHERE f.activation_id = :id AND f.batch_id = b.id))
            """)
        .param("office", activation.officeId())
        .param("batch", activation.batchId(), Types.BIGINT)
        .param("session", activation.sessionId(), Types.BIGINT)
        .param("id", activation.id())
        .query(Boolean.class)
        .single();
  }

  public Waiting waiting(Activation activation) {
    return jdbc.sql(
            """
            SELECT EXISTS (SELECT FROM import_session s
                            WHERE s.id = :session AND s.status = 'RUNNING')
                   OR EXISTS (SELECT FROM import_upload u
                               WHERE u.session_id = :session AND u.status = 'SPLITTING')
                   OR coalesce(bool_or(b.status = 'EXECUTING'), false),
                   EXISTS (SELECT FROM import_upload u
                            WHERE u.session_id = :session AND u.target_type = 'PROPERTY'
                              AND u.status = 'UPLOADING')
                   OR coalesce(bool_or(%s), false)
                   OR count(b.id) FILTER (WHERE b.target_type = 'PROPERTY') = 0
              FROM import_batch b
             WHERE b.office_id = :office AND (b.id = :batch OR b.session_id = :session)
            """
                .formatted(UNFINISHED))
        .param("office", activation.officeId())
        .param("batch", activation.batchId(), Types.BIGINT)
        .param("session", activation.sessionId(), Types.BIGINT)
        .query((rs, n) -> new Waiting(rs.getBoolean(1), rs.getBoolean(2)))
        .single();
  }

  public boolean hasFinishedFile(long officeId, long sessionId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM import_batch WHERE office_id = :office"
                + " AND session_id = :session AND target_type = 'PROPERTY'"
                + " AND status IN ('COMPLETED', 'FAILED'))")
        .param("office", officeId)
        .param("session", sessionId)
        .query(Boolean.class)
        .single();
  }

  public Optional<File> nextFile(long id) {
    return jdbc.sql(
            """
            SELECT batch_id, after_target_id FROM property_activation_file
             WHERE activation_id = :id AND status IN ('RUNNING', 'PENDING')
             ORDER BY status = 'RUNNING' DESC, batch_id LIMIT 1
            """)
        .param("id", id)
        .query((rs, n) -> new File(rs.getLong(1), rs.getLong(2)))
        .optional();
  }

  public List<VersionedId> drafts(long officeId, long batchId, long after, int limit) {
    return jdbc.sql(
            """
            SELECT DISTINCT p.id, p.version FROM import_record_link l
              JOIN property p ON p.id = l.target_entity_id AND p.office_id = l.office_id
             WHERE l.batch_id = :batch AND l.office_id = :office
               AND l.target_entity_type = 'PROPERTY' AND p.deleted_at IS NULL
               AND p.registration_stage = 'DRAFT' AND p.id > :after
             ORDER BY p.id LIMIT :limit
            """)
        .param("batch", batchId)
        .param("office", officeId)
        .param("after", after)
        .param("limit", limit)
        .query((rs, n) -> new VersionedId(rs.getLong(1), rs.getLong(2)))
        .list();
  }

  public void startFile(long id, long batchId, long after) {
    jdbc.sql(
            "UPDATE property_activation_file SET status = 'RUNNING', after_target_id = :after"
                + " WHERE activation_id = :id AND batch_id = :batch")
        .param("after", after)
        .param("id", id)
        .param("batch", batchId)
        .update();
  }

  public void closeFile(long id, long batchId, String status) {
    jdbc.sql(
            """
            UPDATE property_activation_file f
               SET status = :status,
                   total_count = coalesce((SELECT sum(j.total_count) FROM bulk_job j
                                            WHERE j.activation_id = f.activation_id
                                              AND j.source_batch_id = f.batch_id), 0)
             WHERE f.activation_id = :id AND f.batch_id = :batch
            """)
        .param("status", status)
        .param("id", id)
        .param("batch", batchId)
        .update();
  }

  public boolean skipped(long id, long batchId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM property_activation_file WHERE activation_id = :id"
                + " AND batch_id = :batch AND status = 'SKIPPED')")
        .param("id", id)
        .param("batch", batchId)
        .query(Boolean.class)
        .single();
  }

  public void attach(long jobId, long activationId) {
    jdbc.sql("UPDATE bulk_job SET activation_id = :activation WHERE id = :job")
        .param("activation", activationId)
        .param("job", jobId)
        .update();
  }

  public void addAddresses(long jobId, List<Listed> items) {
    List<Listed> filled = items.stream().filter(item -> item.address() != null).toList();
    if (filled.isEmpty()) {
      return;
    }
    jdbc.sql(
            """
            UPDATE bulk_job_item i
               SET address = given.address, duplicate_override_reason = given.reason
              FROM unnest(CAST(:ids AS bigint[]), CAST(:addresses AS text[]),
                          CAST(:reasons AS text[])) AS given(id, address, reason)
             WHERE i.job_id = :job AND i.target_id = given.id AND i.result = 'PENDING'
            """)
        .param("ids", filled.stream().map(Listed::id).toArray(Long[]::new))
        .param("addresses", filled.stream().map(Listed::address).toArray(String[]::new))
        .param(
            "reasons", filled.stream().map(Listed::duplicateOverrideReason).toArray(String[]::new))
        .param("job", jobId)
        .update();
  }

  public boolean childRunningInOffice(long officeId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM bulk_job WHERE office_id = :office"
                + " AND status IN ('PENDING', 'RUNNING') AND activation_id IS NOT NULL)")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public Optional<Child> lastChild(long id) {
    return jdbc.sql(
            "SELECT id, status, failure_reason, source_batch_id, reason_counts IS NOT NULL"
                + " FROM bulk_job WHERE activation_id = :id ORDER BY id DESC LIMIT 1")
        .param("id", id)
        .query(
            (rs, n) ->
                new Child(
                    rs.getLong(1),
                    BulkJobStatus.valueOf(rs.getString(2)),
                    rs.getString(3),
                    (Long) rs.getObject(4),
                    rs.getBoolean(5)))
        .optional();
  }

  public void settleChild(long jobId) {
    jdbc.sql(
            """
            UPDATE bulk_job SET reason_counts = coalesce((
                     SELECT jsonb_object_agg(reason, count) FROM (
                       SELECT coalesce(reason, 'INVALID_REQUEST') AS reason, count(*) AS count
                         FROM bulk_job_item WHERE job_id = :job AND result = 'FAILED'
                        GROUP BY 1) grouped), CAST('{}' AS jsonb))
             WHERE id = :job
            """)
        .param("job", jobId)
        .update();
  }

  public void run(long id, long after, Instant now) {
    jdbc.sql(
            "UPDATE property_activation SET status = 'RUNNING', waiting_since = NULL,"
                + " started_at = coalesce(started_at, :now), after_target_id = :after,"
                + " updated_at = :now WHERE id = :id")
        .param("after", after)
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void setTotal(long id, long total) {
    jdbc.sql("UPDATE property_activation SET total_count = :total WHERE id = :id")
        .param("total", total)
        .param("id", id)
        .update();
  }

  public void touch(long id, Instant now) {
    jdbc.sql("UPDATE property_activation SET updated_at = :now WHERE id = :id")
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void await(long id, Instant since, Instant now) {
    jdbc.sql(
            "UPDATE property_activation SET status = 'WAITING', waiting_since = CAST(:since AS"
                + " timestamptz), updated_at = :now WHERE id = :id")
        .param("since", since == null ? null : Timestamp.from(since))
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public void finish(long id, String status, String reason, Instant now) {
    jdbc.sql(
            """
            UPDATE property_activation a
               SET status = :status, stop_reason = :reason, finished_at = :now, updated_at = :now,
                   waiting_since = NULL, filter = NULL,
                   total_count = CASE WHEN a.kind = 'ACTIVATE' AND a.scope IN ('FILTER', 'ITEMS')
                                       AND :status = 'COMPLETED'
                     THEN coalesce((SELECT sum(j.total_count) FROM bulk_job j
                                     WHERE j.activation_id = a.id), 0)
                     ELSE a.total_count END
             WHERE a.id = :id
            """)
        .param("status", status)
        .param("reason", reason)
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public List<Recipient> recipients(long id) {
    return jdbc.sql(
            """
            SELECT i.assigned_membership_id, count(*) FROM bulk_job j
              JOIN bulk_job_item i ON i.job_id = j.id
             WHERE j.activation_id = :id AND i.assigned_membership_id IS NOT NULL
               AND i.run_token > j.announced_token
             GROUP BY i.assigned_membership_id ORDER BY i.assigned_membership_id
            """)
        .param("id", id)
        .query((rs, n) -> new Recipient(rs.getLong(1), rs.getInt(2)))
        .list();
  }

  public Map<Long, Counts> counts(List<Long> ids) {
    Map<Long, Counts> found = new HashMap<>();
    if (ids.isEmpty()) {
      return found;
    }
    jdbc.sql(
            "SELECT activation_id, sum(succeeded_count), sum(unchanged_count), sum(failed_count)"
                + " FROM bulk_job WHERE activation_id IN (:ids) GROUP BY activation_id")
        .param("ids", ids)
        .query(
            rs -> {
              found.put(rs.getLong(1), new Counts(rs.getLong(2), rs.getLong(3), rs.getLong(4)));
            });
    return found;
  }

  public Map<Long, FileCounts> fileCounts(List<Long> ids) {
    Map<Long, FileCounts> found = new HashMap<>();
    if (ids.isEmpty()) {
      return found;
    }
    jdbc.sql(
            """
            SELECT a.id, listed.files, listed.finished, listed.total, waiting.files, added.files
              FROM property_activation a
             CROSS JOIN LATERAL (
               SELECT count(*) AS files, coalesce(sum(f.total_count), 0) AS total,
                      count(*) FILTER (WHERE f.status IN ('COMPLETED', 'SKIPPED')
                        OR (a.kind = 'UNDO'
                          AND f.succeeded_count + f.unchanged_count + f.failed_count
                              >= f.total_count)) AS finished
                 FROM property_activation_file f WHERE f.activation_id = a.id) listed
             CROSS JOIN LATERAL (
               SELECT count(*) AS files FROM import_batch b
                WHERE a.kind = 'ACTIVATE' AND a.finished_at IS NULL AND a.after_import
                  AND (b.id = a.batch_id OR b.session_id = a.session_id) AND %s
                  AND NOT EXISTS (SELECT FROM property_activation_file f
                                   WHERE f.activation_id = a.id AND f.batch_id = b.id)) waiting
             CROSS JOIN LATERAL (
               SELECT count(*) AS files FROM import_batch b
                WHERE a.kind = 'ACTIVATE' AND a.finished_at IS NOT NULL
                  AND b.session_id = a.session_id AND b.target_type = 'PROPERTY'
                  AND b.status <> 'CANCELLED'
                  AND NOT EXISTS (SELECT FROM property_activation_file f
                                   WHERE f.activation_id = a.id AND f.batch_id = b.id)) added
             WHERE a.id IN (:ids)
            """
                .formatted(UNFINISHED))
        .param("ids", ids)
        .query(
            rs -> {
              found.put(
                  rs.getLong(1),
                  new FileCounts(
                      rs.getLong(2), rs.getLong(3), rs.getLong(5), rs.getLong(4), rs.getLong(6)));
            });
    return found;
  }

  public Map<Long, List<ReasonCount>> reasons(List<Long> ids) {
    if (ids.isEmpty()) {
      return Map.of();
    }
    return grouped(
        jdbc.sql(
                """
                SELECT id, reason, sum(count) FROM (
                  SELECT j.activation_id AS id, e.key AS reason, CAST(e.value AS bigint) AS count
                    FROM bulk_job j CROSS JOIN LATERAL jsonb_each_text(j.reason_counts) e
                   WHERE j.activation_id IN (:ids)
                  UNION ALL
                  SELECT j.activation_id, coalesce(i.reason, 'INVALID_REQUEST'), count(*)
                    FROM bulk_job j JOIN bulk_job_item i ON i.job_id = j.id AND i.result = 'FAILED'
                   WHERE j.activation_id IN (:ids) AND j.reason_counts IS NULL
                   GROUP BY 1, 2
                  UNION ALL
                  SELECT a.id, e.key, CAST(e.value AS bigint)
                    FROM property_activation a CROSS JOIN LATERAL jsonb_each_text(a.reason_counts) e
                   WHERE a.id IN (:ids)
                ) found GROUP BY id, reason ORDER BY id, sum(count) DESC, reason
                """)
            .param("ids", ids));
  }

  public Map<Long, List<ReasonCount>> fileReasons(long id, List<Long> batchIds) {
    if (batchIds.isEmpty()) {
      return Map.of();
    }
    return grouped(
        jdbc.sql(
                """
                SELECT batch, reason, sum(count) FROM (
                  SELECT j.source_batch_id AS batch, e.key AS reason, CAST(e.value AS bigint) AS count
                    FROM bulk_job j CROSS JOIN LATERAL jsonb_each_text(j.reason_counts) e
                   WHERE j.activation_id = :id AND j.source_batch_id IN (:batches)
                  UNION ALL
                  SELECT j.source_batch_id, coalesce(i.reason, 'INVALID_REQUEST'), count(*)
                    FROM bulk_job j JOIN bulk_job_item i ON i.job_id = j.id AND i.result = 'FAILED'
                   WHERE j.activation_id = :id AND j.source_batch_id IN (:batches)
                     AND j.reason_counts IS NULL
                   GROUP BY 1, 2
                  UNION ALL
                  SELECT f.batch_id, e.key, CAST(e.value AS bigint)
                    FROM property_activation_file f
                   CROSS JOIN LATERAL jsonb_each_text(f.reason_counts) e
                   WHERE f.activation_id = :id AND f.batch_id IN (:batches)
                ) found GROUP BY batch, reason ORDER BY batch, sum(count) DESC, reason
                """)
            .param("id", id)
            .param("batches", batchIds));
  }

  private static Map<Long, List<ReasonCount>> grouped(JdbcClient.StatementSpec statement) {
    Map<Long, List<ReasonCount>> found = new HashMap<>();
    statement.query(
        rs -> {
          found
              .computeIfAbsent(rs.getLong(1), key -> new ArrayList<>())
              .add(new ReasonCount(rs.getString(2), rs.getLong(3)));
        });
    return found;
  }

  public List<FileRow> files(Activation activation, int limit, long offset) {
    return jdbc.sql(
            """
            SELECT b.id, b.file_name,
                   CASE WHEN f.batch_id IS NULL THEN 'WAITING'
                        WHEN :undo AND f.succeeded_count + f.unchanged_count + f.failed_count
                             >= f.total_count THEN 'COMPLETED'
                        WHEN :undo AND f.succeeded_count + f.unchanged_count + f.failed_count > 0
                          THEN 'RUNNING'
                        ELSE f.status END,
                   coalesce(f.total_count, 0),
                   coalesce(f.succeeded_count, 0) + coalesce(done.succeeded, 0),
                   coalesce(f.unchanged_count, 0) + coalesce(done.unchanged, 0),
                   coalesce(f.failed_count, 0) + coalesce(done.failed, 0)
              FROM import_batch b
              LEFT JOIN property_activation_file f ON f.activation_id = :id AND f.batch_id = b.id
              LEFT JOIN LATERAL (
                SELECT sum(j.succeeded_count) AS succeeded, sum(j.unchanged_count) AS unchanged,
                       sum(j.failed_count) AS failed
                  FROM bulk_job j
                 WHERE j.activation_id = :id AND j.source_batch_id = b.id) done ON TRUE
             WHERE b.office_id = :office
               AND b.id IN (
                 SELECT batch_id FROM property_activation_file WHERE activation_id = :id
                 UNION
                 SELECT b.id FROM import_batch b
                  WHERE :awaits AND b.office_id = :office
                    AND (b.id = :batch OR b.session_id = :session) AND %s)
             ORDER BY b.id LIMIT :limit OFFSET :offset
            """
                .formatted(UNFINISHED))
        .param("undo", activation.undo())
        .param("id", activation.id())
        .param("office", activation.officeId())
        .param("awaits", activation.active() && activation.afterImport() && !activation.undo())
        .param("batch", activation.batchId(), Types.BIGINT)
        .param("session", activation.sessionId(), Types.BIGINT)
        .param("limit", limit)
        .param("offset", offset)
        .query(
            (rs, n) ->
                new FileRow(
                    rs.getLong(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getLong(4),
                    rs.getLong(5),
                    rs.getLong(6),
                    rs.getLong(7)))
        .list();
  }

  public List<ItemRow> items(
      Activation activation,
      BulkItemResult result,
      String reason,
      Long batchId,
      long afterJob,
      int afterItem,
      int limit) {
    String shown = activation.undo() ? "coalesce(i.undo_result, 'PENDING')" : "i.result";
    String why = activation.undo() ? "i.undo_reason" : "i.reason";
    return jdbc.sql(
            "SELECT i.job_id, i.item_no, i.target_id, p.name, coalesce(p.version,"
                + " i.target_version), j.source_batch_id, "
                + shown
                + ", "
                + why
                + " FROM bulk_job j JOIN bulk_job_item i ON i.job_id = j.id"
                + " LEFT JOIN property p ON p.id = i.target_id AND p.office_id = :office"
                + " WHERE j.activation_id = :id AND (i.job_id, i.item_no) > (:job, :item)"
                + (activation.undo() ? " AND i.result = 'SUCCEEDED'" : "")
                + (result == null ? "" : " AND " + shown + " = :result")
                + (reason == null ? "" : " AND " + why + " = :reason")
                + (batchId == null ? "" : " AND j.source_batch_id = :batch")
                + " ORDER BY i.job_id, i.item_no LIMIT :limit")
        .param("office", activation.officeId())
        .param("id", activation.undo() ? activation.sourceId() : Long.valueOf(activation.id()))
        .param("job", afterJob)
        .param("item", afterItem)
        .param("result", result == null ? null : result.name())
        .param("reason", reason)
        .param("batch", batchId)
        .param("limit", limit)
        .query(
            (rs, n) ->
                new ItemRow(
                    rs.getLong(1),
                    rs.getInt(2),
                    rs.getLong(3),
                    rs.getString(4),
                    rs.getLong(5),
                    (Long) rs.getObject(6),
                    rs.getString(7),
                    rs.getString(8)))
        .list();
  }

  public List<Draft> importedDrafts(
      long officeId,
      long membershipId,
      Long sessionId,
      Long batchId,
      boolean managerAvailable,
      boolean unresolvedFilled) {
    return judged(
            "l.saved_values->>'managerIssue'",
            """
              FROM import_batch b
              JOIN import_record_link l ON l.batch_id = b.id AND l.target_entity_type = 'PROPERTY'
              JOIN property p ON p.id = l.target_entity_id AND p.office_id = b.office_id
             WHERE b.office_id = :office AND (b.id = :batch OR b.session_id = :session)
               AND b.target_type = 'PROPERTY' AND b.status IN ('COMPLETED', 'FAILED')
               AND NOT\s\
            """
                + SUPPORTED,
            officeId,
            membershipId,
            true,
            managerAvailable,
            unresolvedFilled)
        .param("batch", batchId, Types.BIGINT)
        .param("session", sessionId, Types.BIGINT)
        .param("addressed", new Long[0])
        .query((rs, n) -> new Draft(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)))
        .list();
  }

  public List<Draft> listedDrafts(
      long officeId,
      long membershipId,
      List<Long> ids,
      List<Long> addressed,
      boolean managerAvailable,
      boolean unresolvedFilled) {
    return judged(
            "marked.issue",
            """
              FROM unnest(CAST(:ids AS bigint[])) AS target(id)
              JOIN property p ON p.id = target.id AND p.office_id = :office
              LEFT JOIN (SELECT target_entity_id AS id, min(saved_values->>'managerIssue') AS issue
                           FROM import_record_link
                          WHERE office_id = :office AND source_type = 'PROPERTY'
                            AND target_entity_type = 'PROPERTY'
                            AND saved_values->>'managerIssue' IS NOT NULL
                          GROUP BY target_entity_id) marked ON marked.id = p.id
             WHERE true
            """,
            officeId,
            membershipId,
            false,
            managerAvailable,
            unresolvedFilled)
        .param("ids", ids.toArray(Long[]::new))
        .param("addressed", addressed.toArray(Long[]::new))
        .query((rs, n) -> new Draft(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)))
        .list();
  }

  private JdbcClient.StatementSpec judged(
      String issue,
      String source,
      long officeId,
      long membershipId,
      boolean importing,
      boolean available,
      boolean unresolvedFilled) {
    return jdbc.sql(
            """
            SELECT reason, issue, count(*), count(*) FILTER (WHERE unassigned) FROM (
              SELECT p.managing_membership_id IS NULL AS unassigned,
                     CASE WHEN p.managing_membership_id IS NULL THEN %s END AS issue,
                     CASE
                       WHEN NOT %s THEN 'EDIT_NOT_ALLOWED'
                       WHEN p.managing_membership_id IS NULL AND NOT :unresolvedFilled
                        AND %s IS NOT NULL THEN 'MANAGER_UNRESOLVED'
                       WHEN nullif(btrim(p.address), '') IS NULL
                        AND p.id <> ALL (CAST(:addressed AS bigint[])) THEN 'ADDRESS_REQUIRED'
                       WHEN p.managing_membership_id IS NULL AND NOT :managerAvailable
                        AND %s IS NULL THEN 'MANAGER_UNAVAILABLE'
                       WHEN p.managing_membership_id IS NOT NULL
                        AND p.managing_membership_id NOT IN (
                            SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id
                             WHERE m.office_id = :office AND m.status = 'APPROVED'
                               AND m.role IN ('OWNER', 'AGENT') AND u.account_status = 'ACTIVE')
                         THEN 'MANAGER_UNAVAILABLE'
                       ELSE 'READY' END AS reason
            %s
               AND p.deleted_at IS NULL AND p.registration_stage = 'DRAFT'
            ) judged GROUP BY reason, issue ORDER BY reason, issue
            """
                .formatted(
                    issue, PropertyEditorSql.editable("true", ":importing"), issue, issue, source))
        .param("office", officeId)
        .param("member", membershipId)
        .param("importing", importing)
        .param("assignedOnly", editPolicy.assignedOnly())
        .param("managerAvailable", available)
        .param("unresolvedFilled", unresolvedFilled);
  }

  public FileCounts previewFiles(long officeId, Long sessionId, Long batchId) {
    return jdbc.sql(
            "SELECT count(*), count(*) FILTER (WHERE "
                + UNFINISHED
                + ") FROM import_batch b WHERE b.office_id = :office"
                + " AND (b.id = :batch OR b.session_id = :session) AND b.target_type = 'PROPERTY'")
        .param("office", officeId)
        .param("batch", batchId, Types.BIGINT)
        .param("session", sessionId, Types.BIGINT)
        .query((rs, n) -> new FileCounts(rs.getLong(1), 0, rs.getLong(2), 0, 0))
        .single();
  }

  public long countUndoable(long sourceId) {
    return jdbc.sql(
            "SELECT count(*) FROM bulk_job j JOIN bulk_job_item i ON i.job_id = j.id"
                + " WHERE j.activation_id = :source AND "
                + UNDOABLE)
        .param("source", sourceId)
        .query(Long.class)
        .single();
  }

  public void prepareUndo(long id, long sourceId) {
    jdbc.sql(
            "INSERT INTO property_activation_file (activation_id, batch_id, status, total_count)"
                + " SELECT :id, j.source_batch_id, 'PENDING', count(*)"
                + " FROM bulk_job j JOIN bulk_job_item i ON i.job_id = j.id"
                + " WHERE j.activation_id = :source AND j.source_batch_id IS NOT NULL AND "
                + UNDOABLE
                + " GROUP BY j.source_batch_id")
        .param("id", id)
        .param("source", sourceId)
        .update();
    jdbc.sql(
            """
            UPDATE bulk_job_item i SET undo_result = NULL, undo_reason = NULL
              FROM bulk_job j
             WHERE j.activation_id = :source AND i.job_id = j.id AND i.result = 'SUCCEEDED'
               AND i.undo_result = 'FAILED'
            """)
        .param("source", sourceId)
        .update();
  }

  public List<UndoItem> undoItems(long sourceId, int limit) {
    return jdbc.sql(
            """
            SELECT i.job_id, i.item_no, i.target_id, i.target_version, j.source_batch_id,
                   l.id, l.batch_id
              FROM bulk_job j
              JOIN bulk_job_item i ON i.job_id = j.id
              LEFT JOIN import_record_link l ON l.id = i.import_link_id AND l.office_id = j.office_id
             WHERE j.activation_id = :source AND i.result = 'SUCCEEDED' AND i.undo_result IS NULL
             ORDER BY i.job_id, i.item_no LIMIT :limit
            """)
        .param("source", sourceId)
        .param("limit", limit)
        .query(
            (rs, n) ->
                new UndoItem(
                    rs.getLong(1),
                    rs.getInt(2),
                    rs.getLong(3),
                    rs.getLong(4),
                    (Long) rs.getObject(5),
                    (Long) rs.getObject(6),
                    (Long) rs.getObject(7)))
        .list();
  }

  public boolean recordUndo(
      long id, UndoItem item, BulkItemResult result, String reason, Instant now) {
    int changed =
        jdbc.sql(
                "UPDATE bulk_job_item SET undo_result = :result, undo_reason = :reason"
                    + " WHERE job_id = :job AND item_no = :no AND undo_result IS NULL")
            .param("result", result.name())
            .param("reason", reason)
            .param("job", item.jobId())
            .param("no", item.itemNo())
            .update();
    if (changed != 1) {
      return false;
    }
    String column =
        switch (result) {
          case SUCCEEDED -> "succeeded_count";
          case UNCHANGED -> "unchanged_count";
          case FAILED -> "failed_count";
          case PENDING -> throw new IllegalArgumentException(result.name());
        };
    String counted =
        " SET "
            + column
            + " = "
            + column
            + " + 1"
            + (result == BulkItemResult.FAILED
                ? ", reason_counts = reason_counts || jsonb_build_object(CAST(:reason AS text),"
                    + " coalesce(CAST(reason_counts->>CAST(:reason AS text) AS bigint), 0) + 1)"
                : "");
    jdbc.sql("UPDATE property_activation" + counted + ", updated_at = :now WHERE id = :id")
        .param("reason", reason)
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
    if (item.fileId() != null) {
      jdbc.sql(
              "UPDATE property_activation_file"
                  + counted
                  + " WHERE activation_id = :id AND batch_id = :batch")
          .param("reason", reason)
          .param("id", id)
          .param("batch", item.fileId())
          .update();
    }
    return true;
  }

  public int deleteExpired(Instant before, int limit) {
    return jdbc.sql(
            """
            DELETE FROM property_activation WHERE id IN (
              SELECT a.id FROM property_activation a
               WHERE a.finished_at < :before
                 AND NOT EXISTS (SELECT FROM bulk_job j WHERE j.activation_id = a.id)
               ORDER BY a.finished_at, a.id LIMIT :limit)
            """)
        .param("before", Timestamp.from(before))
        .param("limit", limit)
        .update();
  }

  private static Activation map(ResultSet rs, int row) throws SQLException {
    return new Activation(
        rs.getLong(1),
        rs.getLong(2),
        rs.getString(3),
        rs.getString(4),
        rs.getString(5),
        (Long) rs.getObject(6),
        (Long) rs.getObject(7),
        rs.getString(8),
        (Long) rs.getObject(9),
        (Long) rs.getObject(10),
        (Long) rs.getObject(11),
        rs.getBoolean(12),
        rs.getBoolean(13),
        rs.getLong(14),
        (Integer) rs.getObject(15),
        rs.getLong(16),
        rs.getLong(17),
        rs.getLong(18),
        rs.getLong(19),
        rs.getString(20),
        instant(rs, 21),
        instant(rs, 22),
        instant(rs, 23),
        instant(rs, 24));
  }

  private static Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
