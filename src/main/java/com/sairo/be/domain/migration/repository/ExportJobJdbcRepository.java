package com.sairo.be.domain.migration.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Profile("!migrate")
@Repository
public class ExportJobJdbcRepository {

  public record Row(
      long id,
      long officeId,
      long createdByMembershipId,
      String scope,
      List<String> tableCodes,
      String status,
      String fileObjectKey,
      Instant fileExpiresAt,
      String failureReason,
      Instant createdAt,
      Long archiveGrantId,
      LocalDate from,
      LocalDate to,
      boolean recheckPermission,
      int runToken,
      boolean scheduled) {}

  public record Event(String action, Long actorMembershipId, Instant occurredAt) {}

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  // 예약 시각은 중복 실행을 막는 원본에만 있다. 재시도를 거듭해도 같은 사무소의 원본 권한을 따른다.
  static final String SCHEDULED_JOB =
      """
      (CASE WHEN j.scheduled_for IS NOT NULL THEN true
            WHEN j.retry_of_id IS NULL THEN false
            ELSE EXISTS (
              WITH RECURSIVE parents AS (
                SELECT id, retry_of_id, scheduled_for FROM export_job
                 WHERE id = j.retry_of_id AND office_id = j.office_id
                UNION
                SELECT p.id, p.retry_of_id, p.scheduled_for
                  FROM export_job p JOIN parents r ON p.id = r.retry_of_id
                 WHERE p.office_id = j.office_id
              )
              SELECT FROM parents WHERE scheduled_for IS NOT NULL
            ) END)
      """;

  private static final String VISIBLE_TO_CREATOR =
      """
      AND (CAST(:creator AS bigint) IS NULL OR (
        j.created_by_membership_id = :creator AND j.scope = 'TABLES'
        AND NOT EXISTS (
          SELECT FROM jsonb_array_elements_text(j.table_codes) code(value)
           WHERE NOT EXISTS (
             SELECT FROM office_export_table_policy p
              WHERE p.office_id = j.office_id AND p.table_code = code.value
           )
        )
        AND NOT %s
      ))
      """
          .formatted(SCHEDULED_JOB);

  private static final String COLUMNS =
      "id, office_id, created_by_membership_id, scope, table_codes::text, status,"
          + " file_object_key, file_expires_at, failure_reason, created_at, archive_grant_id,"
          + " period_from, period_to, coalesce(recheck_permission, false), run_token,"
          + SCHEDULED_JOB;

  private static final RowMapper<Row> ROW_MAPPER = ExportJobJdbcRepository::mapRow;

  private final JdbcClient jdbcClient;

  public ExportJobJdbcRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Long> insert(
      long officeId,
      long membershipId,
      String scope,
      List<String> tableCodes,
      LocalDate from,
      LocalDate to,
      Long retryOfId,
      Instant createdAt,
      Instant fileExpiresAt) {
    String json =
        tableCodes == null || tableCodes.isEmpty()
            ? null
            : MAPPER.valueToTree(tableCodes).toString();
    return jdbcClient
        .sql(
            "INSERT INTO export_job (office_id, created_by_membership_id, scope, table_codes,"
                + " status, file_expires_at, period_from, period_to, retry_of_id,"
                + " recheck_permission, created_at, updated_at) VALUES (:officeId,"
                + " :membershipId, :scope, CAST(:tables AS jsonb), 'PENDING', :expires,"
                + " CAST(:from AS date), CAST(:to AS date), :retryOf, true, :createdAt,"
                + " :createdAt)"
                + " ON CONFLICT (retry_of_id) WHERE retry_of_id IS NOT NULL DO NOTHING"
                + " RETURNING id")
        .param("officeId", officeId)
        .param("membershipId", membershipId)
        .param("scope", scope)
        .param("tables", json)
        .param("expires", Timestamp.from(fileExpiresAt))
        .param("from", from)
        .param("to", to)
        .param("retryOf", retryOfId)
        .param("createdAt", Timestamp.from(createdAt))
        .query(Long.class)
        .optional();
  }

  public Optional<Row> findRetry(long originalId) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM export_job j WHERE retry_of_id = :id")
        .param("id", originalId)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<Row> findById(long id) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM export_job j WHERE id = :id")
        .param("id", id)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<Row> findByIdAndOffice(long id, long officeId) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM export_job j WHERE id = :id AND office_id = :officeId AND scope <>"
                + " 'ARCHIVE'")
        .param("id", id)
        .param("officeId", officeId)
        .query(ROW_MAPPER)
        .optional();
  }

  public Optional<Integer> claim(long id, Instant now, Instant staleBefore) {
    return jdbcClient
        .sql(
            "UPDATE export_job SET run_token = run_token + 1, worked_at = :now"
                + " WHERE id = :id AND status = 'PENDING'"
                + " AND (worked_at IS NULL OR worked_at < :stale) RETURNING run_token")
        .param("id", id)
        .param("now", Timestamp.from(now))
        .param("stale", Timestamp.from(staleBefore))
        .query(Integer.class)
        .optional();
  }

  public boolean touch(long id, int token, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE export_job SET worked_at = :now WHERE id = :id AND status = 'PENDING'"
                    + " AND run_token = :token")
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public List<Long> findPendingIds(Instant staleBefore, int limit) {
    return jdbcClient
        .sql(
            "SELECT id FROM export_job WHERE status = 'PENDING'"
                + " AND (worked_at IS NULL OR worked_at < :stale)"
                + " ORDER BY scheduled_for IS NOT NULL, id LIMIT :limit")
        .param("stale", Timestamp.from(staleBefore))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public boolean cancelPending(long id, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE export_job SET status = 'CANCELLED', updated_at = :now"
                    + " WHERE id = :id AND status = 'PENDING'")
            .param("now", Timestamp.from(now))
            .param("id", id)
            .update()
        == 1;
  }

  public Optional<String> activeRole(long officeId, long membershipId) {
    return activeRole(officeId, membershipId, false);
  }

  public boolean activeSchedule(long officeId, long membershipId, boolean lock) {
    return jdbcClient
        .sql(
            "SELECT true FROM export_schedule WHERE office_id = :office AND enabled"
                + " AND scheduled_by_membership_id = :member"
                + " AND EXISTS (SELECT FROM office WHERE id = :office AND closed_at IS NULL)"
                + (lock ? " FOR SHARE" : ""))
        .param("office", officeId)
        .param("member", membershipId)
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  public Optional<String> activeRole(long officeId, long membershipId, boolean lock) {
    return jdbcClient
        .sql(
            "SELECT m.role FROM office_membership m JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :member AND m.office_id = :office AND m.status = 'APPROVED'"
                + " AND u.account_status = 'ACTIVE'"
                + (lock ? " FOR SHARE OF m, u" : ""))
        .param("member", membershipId)
        .param("office", officeId)
        .query(String.class)
        .optional();
  }

  public boolean returnGranted(long officeId, long membershipId, Instant now, boolean lock) {
    return jdbcClient
        .sql(
            "SELECT true FROM return_grant g JOIN office_membership m"
                + " ON m.user_id = g.granted_to_user_id AND m.office_id = g.office_id"
                + " WHERE g.office_id = :office AND m.id = :member AND g.revoked_at IS NULL"
                + " AND g.expires_at > :now LIMIT 1"
                + (lock ? " FOR SHARE OF g" : ""))
        .param("office", officeId)
        .param("member", membershipId)
        .param("now", Timestamp.from(now))
        .query(Boolean.class)
        .optional()
        .orElse(false);
  }

  public void recordEvent(long officeId, long exportId, Long actor, String action, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO export_audit_event (office_id, export_job_id, actor_membership_id,"
                + " action, occurred_at) VALUES (:office, :export, :actor, :action, :now)")
        .param("office", officeId)
        .param("export", exportId)
        .param("actor", actor)
        .param("action", action)
        .param("now", Timestamp.from(now))
        .update();
  }

  public boolean hasEventSince(long exportId, long actor, String action, Instant since) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT FROM export_audit_event WHERE export_job_id = :export"
                + " AND actor_membership_id = :actor AND action = :action"
                + " AND occurred_at > :since)")
        .param("export", exportId)
        .param("actor", actor)
        .param("action", action)
        .param("since", Timestamp.from(since))
        .query(Boolean.class)
        .single();
  }

  public List<Event> events(long exportId, int limit) {
    return jdbcClient
        .sql(
            "SELECT action, actor_membership_id, occurred_at FROM export_audit_event"
                + " WHERE export_job_id = :export ORDER BY id LIMIT :limit")
        .param("export", exportId)
        .param("limit", limit)
        .query(
            (rs, n) ->
                new Event(rs.getString(1), (Long) rs.getObject(2), rs.getTimestamp(3).toInstant()))
        .list();
  }

  public Optional<Instant> lastCompleted(long officeId, Long creator) {
    return jdbcClient
        .sql(
            "SELECT coalesce(completed_at, created_at) FROM export_job j"
                + " WHERE office_id = :office AND scope <> 'ARCHIVE' AND status = 'COMPLETED' "
                + VISIBLE_TO_CREATOR
                + " ORDER BY created_at DESC, id DESC LIMIT 1")
        .param("office", officeId)
        .param("creator", creator)
        .query((rs, n) -> rs.getTimestamp(1).toInstant())
        .optional();
  }

  public int countPending(long officeId, Long creator) {
    return jdbcClient
        .sql(
            "SELECT count(*) FROM export_job j WHERE office_id = :office AND scope <> 'ARCHIVE'"
                + " AND status = 'PENDING' "
                + VISIBLE_TO_CREATOR)
        .param("office", officeId)
        .param("creator", creator)
        .query(Integer.class)
        .single();
  }

  public List<Row> findExpiredWithFile(Instant now, int limit) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM export_job j WHERE file_object_key IS NOT NULL AND (file_expires_at <="
                + " :now OR ("
                + SCHEDULED_JOB
                + " AND "
                + ExportScheduleRepository.ENDED_OFFICE.formatted("j")
                + "))"
                + " ORDER BY id LIMIT :limit")
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .query(ROW_MAPPER)
        .list();
  }

  public boolean complete(long id, int token, String fileObjectKey, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE export_job SET status = 'COMPLETED', file_object_key = :key,"
                    + " completed_at = :now, updated_at = :now"
                    + " WHERE id = :id AND status = 'PENDING' AND run_token = :token")
            .param("key", fileObjectKey)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public boolean failPending(long id, int token, String reason, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE export_job SET status = 'FAILED', failure_reason = :reason,"
                    + " updated_at = :now"
                    + " WHERE id = :id AND status = 'PENDING' AND run_token = :token")
            .param("reason", reason)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .param("token", token)
            .update()
        == 1;
  }

  public boolean clearFile(long id, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE export_job SET file_object_key = NULL, updated_at = :now"
                    + " WHERE id = :id AND file_object_key IS NOT NULL")
            .param("now", Timestamp.from(now))
            .param("id", id)
            .update()
        == 1;
  }

  public List<Row> list(
      long officeId,
      Long creatorMembershipId,
      Collection<String> statuses,
      Instant now,
      long offset,
      int limit) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM export_job j WHERE office_id = :officeId AND scope <> 'ARCHIVE' AND"
                + " file_expires_at > :now AND status IN (:statuses) "
                + VISIBLE_TO_CREATOR
                + " ORDER BY created_at DESC, id"
                + " DESC OFFSET :offset LIMIT :limit")
        .param("officeId", officeId)
        .param("now", Timestamp.from(now))
        .param("statuses", statuses)
        .param("creator", creatorMembershipId)
        .param("offset", offset)
        .param("limit", limit)
        .query(ROW_MAPPER)
        .list();
  }

  public long count(
      long officeId, Long creatorMembershipId, Collection<String> statuses, Instant now) {
    Long total =
        jdbcClient
            .sql(
                "SELECT count(*) FROM export_job j WHERE office_id = :officeId AND scope <> 'ARCHIVE'"
                    + " AND file_expires_at > :now AND status IN (:statuses) "
                    + VISIBLE_TO_CREATOR)
            .param("officeId", officeId)
            .param("now", Timestamp.from(now))
            .param("statuses", statuses)
            .param("creator", creatorMembershipId)
            .query(Long.class)
            .single();
    return total;
  }

  public Set<String> findAllowedTables(long officeId) {
    return new LinkedHashSet<>(
        jdbcClient
            .sql("SELECT table_code FROM office_export_table_policy WHERE office_id = :officeId")
            .param("officeId", officeId)
            .query(String.class)
            .list());
  }

  public void replaceAllowedTables(long officeId, Collection<String> codes) {
    jdbcClient
        .sql("DELETE FROM office_export_table_policy WHERE office_id = :officeId")
        .param("officeId", officeId)
        .update();
    for (String code : codes) {
      jdbcClient
          .sql(
              "INSERT INTO office_export_table_policy (office_id, table_code) VALUES (:officeId,"
                  + " :code)")
          .param("officeId", officeId)
          .param("code", code)
          .update();
    }
  }

  private static Row mapRow(ResultSet rs, int rowNum) throws SQLException {
    String tables = rs.getString(5);
    List<String> codes = new ArrayList<>();
    if (tables != null) {
      JsonNode array = MAPPER.readTree(tables);
      array.forEach(node -> codes.add(node.asString()));
    }
    return new Row(
        rs.getLong(1),
        rs.getLong(2),
        rs.getLong(3),
        rs.getString(4),
        List.copyOf(codes),
        rs.getString(6),
        rs.getString(7),
        rs.getTimestamp(8).toInstant(),
        rs.getString(9),
        rs.getTimestamp(10).toInstant(),
        (Long) rs.getObject(11),
        rs.getObject(12, LocalDate.class),
        rs.getObject(13, LocalDate.class),
        rs.getBoolean(14),
        rs.getInt(15),
        rs.getBoolean(16));
  }
}
