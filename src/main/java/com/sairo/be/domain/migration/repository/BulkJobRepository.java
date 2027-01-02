package com.sairo.be.domain.migration.repository;

import com.sairo.be.domain.migration.entity.BulkItemResult;
import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.entity.BulkJobStatus;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.VersionedId;
import com.sairo.be.global.support.WorkEditPolicy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class BulkJobRepository {

  public record Job(
      long id,
      long officeId,
      BulkJobKind kind,
      BulkJobStatus status,
      Long managingMembershipId,
      Long categoryId,
      boolean onlyUnassigned,
      Long sourceBatchId,
      long createdByMembershipId,
      long runByMembershipId,
      String runByRole,
      int runToken,
      int total,
      int succeeded,
      int unchanged,
      int failed,
      int conflicts,
      int announcedToken,
      String failureReason,
      Instant createdAt,
      Instant startedAt,
      Instant finishedAt,
      Long activationId,
      Long unresolvedManagerId) {

    public int processed() {
      return succeeded + unchanged + failed;
    }

    public boolean hasRetryableItems() {
      return total > succeeded + unchanged + conflicts && !IMPORT_CANCELLED.equals(failureReason);
    }
  }

  public record NewJob(
      long officeId,
      BulkJobKind kind,
      Long managingMembershipId,
      Long categoryId,
      boolean onlyUnassigned,
      Long sourceBatchId,
      long membershipId,
      String role) {}

  public record ImportLink(long id, long batchId, boolean managerUnresolved) {}

  public record Item(
      int itemNo,
      long targetId,
      long targetVersion,
      ImportLink importLink,
      String address,
      String duplicateOverrideReason) {

    public Item(int itemNo, long targetId, long targetVersion) {
      this(itemNo, targetId, targetVersion, null, null, null);
    }

    public Item importedBy(ImportLink link) {
      return new Item(itemNo, targetId, targetVersion, link, address, duplicateOverrideReason);
    }

    @Override
    public String toString() {
      return "Item[" + itemNo + "]";
    }
  }

  public record ItemView(
      int itemNo, long targetId, String name, String result, String reason, long version) {}

  public record Recipient(long membershipId, int count) {}

  public record Viewer(long membershipId, boolean assigns, boolean imports) {}

  public record ReasonCount(String reason, long count) {}

  public static final String IMPORT_CANCELLED = "IMPORT_CANCELLED";

  private static final String CONFLICT = "VERSION_CONFLICT";
  private static final String MISSING = "RESOURCE_NOT_FOUND";
  private static final List<String> FINAL_REASONS = List.of(CONFLICT, MISSING, IMPORT_CANCELLED);
  private static final String COLUMNS =
      "id, office_id, kind, status, managing_membership_id, category_id, only_unassigned,"
          + " source_batch_id, created_by_membership_id, run_by_membership_id, run_by_role,"
          + " run_token, total_count, succeeded_count, unchanged_count, failed_count,"
          + " conflict_count, announced_token, failure_reason, created_at, started_at, finished_at,"
          + " activation_id, (SELECT a.unresolved_manager_id FROM property_activation a"
          + " WHERE a.id = bulk_job.activation_id)";

  private static final String VISIBLE =
      """
       AND created_by_membership_id = :viewer
       AND (:assigns OR (source_batch_id IS NOT NULL AND kind = 'PROPERTY_ACTIVATE'))
       AND (source_batch_id IS NULL OR (:imports AND EXISTS (
             SELECT 1 FROM import_batch b WHERE b.id = bulk_job.source_batch_id
                AND b.uploaded_by_membership_id = :viewer)))
      """;
  private static final String EXPIRED =
      "finished_at < :before AND status IN ('COMPLETED', 'CANCELLED', 'FAILED')";

  private final JdbcClient jdbc;
  private final WorkEditPolicy editPolicy;

  public BulkJobRepository(JdbcClient jdbc, WorkEditPolicy editPolicy) {
    this.jdbc = jdbc;
    this.editPolicy = editPolicy;
  }

  public long insert(NewJob job, List<VersionedId> targets, Instant now) {
    long id =
        jdbc.sql(
                """
                INSERT INTO bulk_job (office_id, kind, managing_membership_id, category_id,
                    only_unassigned, source_batch_id, created_by_membership_id,
                    run_by_membership_id, run_by_role, total_count, created_at, updated_at)
                VALUES (:office, :kind, :manager, :category, :unassigned, :batch, :member, :member,
                    :role, :total, :now, :now)
                RETURNING id
                """)
            .param("office", job.officeId())
            .param("kind", job.kind().name())
            .param("manager", job.managingMembershipId())
            .param("category", job.categoryId())
            .param("unassigned", job.onlyUnassigned())
            .param("batch", job.sourceBatchId())
            .param("member", job.membershipId())
            .param("role", job.role())
            .param("total", targets.size())
            .param("now", Timestamp.from(now))
            .query(Long.class)
            .single();
    jdbc.sql(
            """
            INSERT INTO bulk_job_item (job_id, item_no, target_id, target_version)
            SELECT :job, t.no, t.id, t.version
              FROM unnest(CAST(:ids AS bigint[]), CAST(:versions AS bigint[]))
                   WITH ORDINALITY AS t(id, version, no)
            """)
        .param("job", id)
        .param("ids", array(targets.stream().map(VersionedId::id).toList()))
        .param("versions", array(targets.stream().map(VersionedId::version).toList()))
        .update();
    return id;
  }

  public void settleUnusableTargets(long officeId, long id, String targetType, Instant now) {
    String table = "CUSTOMER".equals(targetType) ? "customer" : "property";
    int settled =
        jdbc.sql(
                "UPDATE bulk_job_item i SET result = 'FAILED', processed_at = :now,"
                    + " reason = CASE WHEN t.id IS NULL THEN :missing ELSE :conflict END"
                    + " FROM bulk_job_item o LEFT JOIN "
                    + table
                    + " t ON t.id = o.target_id AND t.office_id = :office"
                    + " WHERE o.job_id = :job AND i.job_id = o.job_id AND i.item_no = o.item_no"
                    + " AND t.version IS DISTINCT FROM o.target_version")
            .param("conflict", CONFLICT)
            .param("missing", MISSING)
            .param("now", Timestamp.from(now))
            .param("job", id)
            .param("office", officeId)
            .update();
    if (settled > 0) {
      jdbc.sql(
              "UPDATE bulk_job SET failed_count = :settled, conflict_count = :settled"
                  + " WHERE id = :job")
          .param("settled", settled)
          .param("job", id)
          .update();
    }
  }

  public Optional<Job> find(long officeId, long id) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM bulk_job WHERE id = :id AND office_id = :office")
        .param("id", id)
        .param("office", officeId)
        .query(BulkJobRepository::map)
        .optional();
  }

  public Optional<Job> findById(long id) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM bulk_job WHERE id = :id")
        .param("id", id)
        .query(BulkJobRepository::map)
        .optional();
  }

  public Optional<StaffPrincipal> findActor(Job job) {
    return jdbc.sql(
            "SELECT m.user_id, u.name FROM office_membership m JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :member AND m.office_id = :office")
        .param("member", job.runByMembershipId())
        .param("office", job.officeId())
        .query(
            (rs, n) ->
                new StaffPrincipal(
                    rs.getLong(1),
                    job.runByMembershipId(),
                    job.officeId(),
                    rs.getString(2),
                    StaffRole.valueOf(job.runByRole())))
        .optional();
  }

  public Optional<Job> lock(long id) {
    return jdbc.sql("SELECT " + COLUMNS + " FROM bulk_job WHERE id = :id FOR UPDATE")
        .param("id", id)
        .query(BulkJobRepository::map)
        .optional();
  }

  public List<Job> list(long officeId, Viewer viewer, Instant keptSince, int limit, long offset) {
    return jdbc.sql(
            "SELECT "
                + COLUMNS
                + " FROM bulk_job WHERE office_id = :office AND activation_id IS NULL"
                + " AND (finished_at IS NULL OR finished_at >= :kept)"
                + (viewer == null ? "" : VISIBLE)
                + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
        .param("office", officeId)
        .param("kept", Timestamp.from(keptSince))
        .param("viewer", viewer == null ? null : viewer.membershipId())
        .param("assigns", viewer != null && viewer.assigns())
        .param("imports", viewer != null && viewer.imports())
        .param("limit", limit)
        .param("offset", offset)
        .query(BulkJobRepository::map)
        .list();
  }

  public int countActive(long officeId) {
    return jdbc.sql(
            "SELECT count(*) FROM bulk_job WHERE office_id = :office"
                + " AND status IN ('PENDING', 'RUNNING')")
        .param("office", officeId)
        .query(Integer.class)
        .single();
  }

  public Optional<Integer> claim(long id, Instant now, Instant staleBefore) {
    return jdbc.sql(
            """
            UPDATE bulk_job SET status = 'RUNNING', run_token = run_token + 1,
                   started_at = coalesce(started_at, :now), updated_at = :now
             WHERE id = :id
               AND (status = 'PENDING' OR (status = 'RUNNING' AND updated_at < :stale))
            RETURNING run_token
            """)
        .param("id", id)
        .param("now", Timestamp.from(now))
        .param("stale", Timestamp.from(staleBefore))
        .query(Integer.class)
        .optional();
  }

  public List<Long> findResumable(Instant pendingBefore, Instant staleBefore, int limit) {
    return jdbc.sql(
            """
            SELECT id FROM bulk_job
             WHERE status IN ('PENDING', 'RUNNING')
               AND ((status = 'PENDING' AND updated_at < :pending)
                 OR (status = 'RUNNING' AND updated_at < :stale))
             ORDER BY id LIMIT :limit
            """)
        .param("pending", Timestamp.from(pendingBefore))
        .param("stale", Timestamp.from(staleBefore))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public List<Item> pendingItems(long jobId, int limit) {
    return jdbc.sql(
            "SELECT item_no, target_id, target_version, address, duplicate_override_reason"
                + " FROM bulk_job_item"
                + " WHERE job_id = :job AND result = 'PENDING' ORDER BY item_no LIMIT :limit")
        .param("job", jobId)
        .param("limit", limit)
        .query(
            (rs, n) ->
                new Item(
                    rs.getInt(1),
                    rs.getLong(2),
                    rs.getLong(3),
                    null,
                    rs.getString(4),
                    rs.getString(5)))
        .list();
  }

  public Map<Long, ImportLink> importLinksOfBatch(long officeId, long batchId) {
    return links(
        jdbc.sql(
                """
                SELECT target_entity_id, id, batch_id, saved_values->>'managerIssue' IS NOT NULL
                  FROM import_record_link
                 WHERE batch_id = :batch AND office_id = :office
                   AND source_type = 'PROPERTY' AND target_entity_type = 'PROPERTY'
                """)
            .param("batch", batchId)
            .param("office", officeId));
  }

  public Map<Long, ImportLink> importLinks(long officeId, long jobId) {
    return links(
        jdbc.sql(
                """
                SELECT l.target_entity_id, l.id, l.batch_id,
                       l.saved_values->>'managerIssue' IS NOT NULL
                  FROM bulk_job_item i
                  JOIN import_record_link l ON l.target_entity_id = i.target_id
                 WHERE i.job_id = :job AND i.result = 'PENDING' AND l.office_id = :office
                   AND l.source_type = 'PROPERTY' AND l.target_entity_type = 'PROPERTY'
                """)
            .param("job", jobId)
            .param("office", officeId));
  }

  private static Map<Long, ImportLink> links(JdbcClient.StatementSpec statement) {
    return statement
        .query(
            (rs, n) ->
                Map.entry(
                    rs.getLong(1), new ImportLink(rs.getLong(2), rs.getLong(3), rs.getBoolean(4))))
        .list()
        .stream()
        .collect(
            Collectors.toMap(
                Map.Entry::getKey,
                Map.Entry::getValue,
                (first, next) -> next.managerUnresolved() ? next : first));
  }

  public void lockImportBatch(long officeId, long batchId) {
    jdbc.sql("SELECT id FROM import_batch WHERE id = :batch AND office_id = :office FOR SHARE")
        .param("batch", batchId)
        .param("office", officeId)
        .query(Long.class)
        .optional();
  }

  public boolean importCancelled(long officeId, long batchId) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM import_batch WHERE id = :batch AND office_id = :office"
                + " AND status = 'CANCELLED')")
        .param("batch", batchId)
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean importCancelledSince(long officeId, long batchId, Instant since) {
    return jdbc.sql(
            "SELECT EXISTS (SELECT FROM import_batch WHERE id = :batch AND office_id = :office"
                + " AND status = 'CANCELLED' AND cancelled_at >= :since)")
        .param("batch", batchId)
        .param("office", officeId)
        .param("since", Timestamp.from(since))
        .query(Boolean.class)
        .single();
  }

  public void record(
      long jobId,
      int token,
      int itemNo,
      BulkItemResult result,
      String reason,
      Long assignedMembershipId,
      Long importLinkId,
      Instant now) {
    int changed =
        jdbc.sql(
                "UPDATE bulk_job_item SET result = :result, reason = :reason, processed_at = :now,"
                    + " run_token = :token, assigned_membership_id = :assigned,"
                    + " address = NULL, duplicate_override_reason = NULL, import_link_id = :link"
                    + " WHERE job_id = :job AND item_no = :no AND result = 'PENDING'")
            .param("result", result.name())
            .param("reason", reason)
            .param("now", Timestamp.from(now))
            .param("token", token)
            .param("assigned", assignedMembershipId)
            .param("link", importLinkId)
            .param("job", jobId)
            .param("no", itemNo)
            .update();
    if (changed != 1) {
      return;
    }
    String column =
        switch (result) {
          case SUCCEEDED -> "succeeded_count";
          case UNCHANGED -> "unchanged_count";
          case FAILED -> "failed_count";
          case PENDING -> throw new IllegalArgumentException(result.name());
        };
    jdbc.sql(
            "UPDATE bulk_job SET "
                + column
                + " = "
                + column
                + " + 1, conflict_count = conflict_count + :conflict, updated_at = :now"
                + " WHERE id = :job")
        .param("conflict", reason != null && FINAL_REASONS.contains(reason) ? 1 : 0)
        .param("now", Timestamp.from(now))
        .param("job", jobId)
        .update();
  }

  public void close(long id, BulkJobStatus status, String reason, Instant now) {
    jdbc.sql(
            "UPDATE bulk_job SET status = :status, failure_reason = :reason, finished_at = :now,"
                + " updated_at = :now WHERE id = :id")
        .param("status", status.name())
        .param("reason", reason)
        .param("now", Timestamp.from(now))
        .param("id", id)
        .update();
  }

  public List<Recipient> unannouncedRecipients(long id, int announcedToken) {
    return jdbc.sql(
            "SELECT assigned_membership_id, count(*) FROM bulk_job_item WHERE job_id = :job"
                + " AND assigned_membership_id IS NOT NULL AND run_token > :token"
                + " GROUP BY assigned_membership_id ORDER BY assigned_membership_id")
        .param("job", id)
        .param("token", announcedToken)
        .query((rs, n) -> new Recipient(rs.getLong(1), rs.getInt(2)))
        .list();
  }

  public void markAnnounced(long id) {
    jdbc.sql("UPDATE bulk_job SET announced_token = run_token WHERE id = :id")
        .param("id", id)
        .update();
  }

  public void reopen(Job job, long membershipId, String role, Instant now) {
    jdbc.sql(
            "UPDATE bulk_job_item SET result = 'PENDING', reason = NULL, processed_at = NULL"
                + " WHERE job_id = :job AND result = 'FAILED'"
                + " AND reason NOT IN (:finals)")
        .param("job", job.id())
        .param("finals", FINAL_REASONS)
        .update();
    jdbc.sql(
            """
            UPDATE bulk_job SET status = 'PENDING', failed_count = conflict_count,
                   failure_reason = NULL, finished_at = NULL, run_by_membership_id = :member,
                   run_by_role = :role, updated_at = :now
             WHERE id = :job
            """)
        .param("member", membershipId)
        .param("role", role)
        .param("now", Timestamp.from(now))
        .param("job", job.id())
        .update();
  }

  public List<ItemView> items(Job job, BulkItemResult result, int after, int limit) {
    String table = "CUSTOMER".equals(job.kind().targetType()) ? "customer" : "property";
    return jdbc.sql(
            "SELECT i.item_no, i.target_id, t.name, i.result, i.reason, coalesce(t.version,"
                + " i.target_version) FROM bulk_job_item i LEFT JOIN "
                + table
                + " t ON t.id = i.target_id AND t.office_id = :office WHERE i.job_id = :job"
                + " AND i.item_no > :after"
                + (result == null ? "" : " AND i.result = :result")
                + " ORDER BY i.item_no LIMIT :limit")
        .param("office", job.officeId())
        .param("job", job.id())
        .param("after", after)
        .param("result", result == null ? null : result.name())
        .param("limit", limit)
        .query(
            (rs, n) ->
                new ItemView(
                    rs.getInt(1),
                    rs.getLong(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getLong(6)))
        .list();
  }

  public List<VersionedId> batchTargets(
      long officeId, long batchId, String targetType, boolean draftOnly, int limit) {
    String table = "CUSTOMER".equals(targetType) ? "customer" : "property";
    return jdbc.sql(
            "SELECT t.id, t.version FROM import_record_link l JOIN "
                + table
                + " t ON t.id = l.target_entity_id AND t.office_id = l.office_id"
                + " WHERE l.batch_id = :batch AND l.office_id = :office"
                + " AND l.target_entity_type = :type AND t.deleted_at IS NULL"
                + (draftOnly ? " AND t.registration_stage = 'DRAFT'" : "")
                + " ORDER BY l.id LIMIT :limit")
        .param("batch", batchId)
        .param("office", officeId)
        .param("type", targetType)
        .param("limit", limit)
        .query((rs, n) -> new VersionedId(rs.getLong(1), rs.getLong(2)))
        .list();
  }

  public List<ReasonCount> activationReasons(
      long officeId,
      long membershipId,
      boolean importing,
      List<VersionedId> targets,
      boolean managerAvailable) {
    return jdbc.sql(
            """
            SELECT reason, count(*) FROM (
              SELECT CASE
                       WHEN p.id IS NULL THEN 'RESOURCE_NOT_FOUND'
                       WHEN p.version <> target.version THEN 'VERSION_CONFLICT'
                       WHEN p.deleted_at IS NOT NULL THEN 'PROPERTY_ARCHIVED'
                       WHEN p.registration_stage = 'ACTIVE' THEN 'ALREADY_ACTIVE'
                       WHEN NOT %s THEN 'MANAGER_UNAVAILABLE'
                       WHEN p.managing_membership_id IS NULL AND NOT :managerAvailable
                         THEN 'MANAGER_UNAVAILABLE'
                       WHEN nullif(btrim(p.address), '') IS NULL THEN 'ADDRESS_REQUIRED'
                       WHEN p.managing_membership_id IS NOT NULL
                        AND p.managing_membership_id NOT IN (
                            SELECT m.id FROM office_membership m JOIN app_user u ON u.id = m.user_id
                             WHERE m.office_id = :office AND m.status = 'APPROVED'
                               AND m.role IN ('OWNER', 'AGENT') AND u.account_status = 'ACTIVE')
                         THEN 'MANAGER_UNAVAILABLE'
                       ELSE 'READY' END AS reason
                FROM unnest(CAST(:ids AS bigint[]), CAST(:versions AS bigint[]))
                     AS target(id, version)
                LEFT JOIN property p ON p.id = target.id AND p.office_id = :office
            ) judged GROUP BY reason ORDER BY reason
            """
                .formatted(PropertyEditorSql.editable("true", ":importing")))
        .param("office", officeId)
        .param("member", membershipId)
        .param("importing", importing)
        .param("assignedOnly", editPolicy.assignedOnly())
        .param("managerAvailable", managerAvailable)
        .param("ids", array(targets.stream().map(VersionedId::id).toList()))
        .param("versions", array(targets.stream().map(VersionedId::version).toList()))
        .query((rs, n) -> new ReasonCount(rs.getString(1), rs.getLong(2)))
        .list();
  }

  public Optional<Long> lockExpired(Instant before) {
    return jdbc.sql(
            "SELECT id FROM bulk_job WHERE "
                + EXPIRED
                + " ORDER BY finished_at, id LIMIT 1 FOR UPDATE SKIP LOCKED")
        .param("before", Timestamp.from(before))
        .query(Long.class)
        .optional();
  }

  public int deleteItems(long jobId, int limit) {
    return jdbc.sql(
            "DELETE FROM bulk_job_item WHERE job_id = :job AND item_no IN (SELECT item_no"
                + " FROM bulk_job_item WHERE job_id = :job ORDER BY item_no LIMIT :limit)")
        .param("job", jobId)
        .param("limit", limit)
        .update();
  }

  public int deleteExpired(long jobId, Instant before) {
    return jdbc.sql("DELETE FROM bulk_job WHERE id = :job AND " + EXPIRED)
        .param("job", jobId)
        .param("before", Timestamp.from(before))
        .update();
  }

  private static String array(List<Long> values) {
    return values.stream().map(String::valueOf).collect(Collectors.joining(",", "{", "}"));
  }

  private static Job map(ResultSet rs, int row) throws SQLException {
    return new Job(
        rs.getLong(1),
        rs.getLong(2),
        BulkJobKind.valueOf(rs.getString(3)),
        BulkJobStatus.valueOf(rs.getString(4)),
        (Long) rs.getObject(5),
        (Long) rs.getObject(6),
        rs.getBoolean(7),
        (Long) rs.getObject(8),
        rs.getLong(9),
        rs.getLong(10),
        rs.getString(11),
        rs.getInt(12),
        rs.getInt(13),
        rs.getInt(14),
        rs.getInt(15),
        rs.getInt(16),
        rs.getInt(17),
        rs.getInt(18),
        rs.getString(19),
        rs.getTimestamp(20).toInstant(),
        instant(rs, 21),
        instant(rs, 22),
        (Long) rs.getObject(23),
        (Long) rs.getObject(24));
  }

  private static Instant instant(ResultSet rs, int column) throws SQLException {
    Timestamp value = rs.getTimestamp(column);
    return value == null ? null : value.toInstant();
  }
}
