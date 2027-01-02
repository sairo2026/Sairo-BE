package com.sairo.be.domain.migration.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

@Profile("!migrate")
@Repository
public class ExportScheduleRepository {

  static final String ENDED_OFFICE =
      "(EXISTS (SELECT FROM office o WHERE o.id = %1$s.office_id AND o.closed_at IS NOT NULL)"
          + " OR EXISTS (SELECT FROM subscription b WHERE b.office_id = %1$s.office_id"
          + " AND b.status = 'ENDED'))";

  public record Schedule(
      long officeId,
      boolean enabled,
      String frequency,
      List<String> tables,
      long scheduledByMembershipId,
      Instant nextRunAt,
      String stoppedReason,
      long version) {}

  public record Run(
      long exportId,
      String status,
      List<String> tables,
      Instant scheduledFor,
      Instant completedAt,
      Instant fileExpiresAt,
      String failureReason,
      boolean hasFile) {}

  public record Broken(long officeId, String reason) {}

  private static final ObjectMapper MAPPER = JsonMapper.builder().build();
  private static final String COLUMNS =
      "office_id, enabled, frequency, table_codes::text, scheduled_by_membership_id, next_run_at,"
          + " stopped_reason, version";

  private final JdbcClient jdbcClient;

  public ExportScheduleRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Optional<Schedule> find(long officeId) {
    return jdbcClient
        .sql("SELECT " + COLUMNS + " FROM export_schedule WHERE office_id = :office")
        .param("office", officeId)
        .query(ExportScheduleRepository::map)
        .optional();
  }

  public boolean officeClosed(long officeId) {
    return jdbcClient
        .sql("SELECT closed_at IS NOT NULL FROM office WHERE id = :office")
        .param("office", officeId)
        .query(Boolean.class)
        .single();
  }

  public boolean insert(Schedule schedule, Instant now) {
    return save(
        "INSERT INTO export_schedule (office_id, enabled, frequency, table_codes,"
            + " scheduled_by_membership_id, next_run_at, stopped_reason, version, created_at,"
            + " updated_at) VALUES (:office, :enabled, :frequency, CAST(:tables AS jsonb), :member,"
            + " :next, :reason, :version + 1, :now, :now) ON CONFLICT (office_id) DO NOTHING",
        schedule,
        now);
  }

  public boolean update(Schedule schedule, Instant now) {
    return save(
        "UPDATE export_schedule SET enabled = :enabled, frequency = :frequency,"
            + " table_codes = CAST(:tables AS jsonb), scheduled_by_membership_id = :member,"
            + " next_run_at = :next, stopped_reason = :reason, version = version + 1,"
            + " updated_at = :now WHERE office_id = :office AND version = :version",
        schedule,
        now);
  }

  private boolean save(String sql, Schedule schedule, Instant now) {
    return jdbcClient
            .sql(sql)
            .param("office", schedule.officeId())
            .param("enabled", schedule.enabled())
            .param("frequency", schedule.frequency())
            .param("tables", json(schedule.tables()))
            .param("member", schedule.scheduledByMembershipId())
            .param("next", timestamp(schedule.nextRunAt()))
            .param("reason", schedule.stoppedReason())
            .param("version", schedule.version())
            .param("now", Timestamp.from(now))
            .update()
        == 1;
  }

  public List<Long> findDue(Instant now, int limit) {
    return jdbcClient
        .sql(
            "SELECT office_id FROM export_schedule WHERE enabled AND next_run_at <= :now"
                + " ORDER BY next_run_at LIMIT :limit")
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .query(Long.class)
        .list();
  }

  public Optional<Schedule> lockDue(long officeId, Instant now) {
    return jdbcClient
        .sql(
            "SELECT "
                + COLUMNS
                + " FROM export_schedule WHERE office_id = :office AND enabled"
                + " AND next_run_at <= :now FOR UPDATE SKIP LOCKED")
        .param("office", officeId)
        .param("now", Timestamp.from(now))
        .query(ExportScheduleRepository::map)
        .optional();
  }

  public void advance(long officeId, Instant next, Instant now) {
    jdbcClient
        .sql(
            "UPDATE export_schedule SET next_run_at = :next, updated_at = :now"
                + " WHERE office_id = :office")
        .param("next", Timestamp.from(next))
        .param("now", Timestamp.from(now))
        .param("office", officeId)
        .update();
  }

  public boolean stop(long officeId, String reason, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE export_schedule SET enabled = false, next_run_at = NULL,"
                    + " stopped_reason = :reason, version = version + 1, updated_at = :now"
                    + " WHERE office_id = :office AND enabled")
            .param("reason", reason)
            .param("now", Timestamp.from(now))
            .param("office", officeId)
            .update()
        == 1;
  }

  public List<Broken> lockBroken(int limit) {
    String ended = ENDED_OFFICE.formatted("s");
    return jdbcClient
        .sql(
            "SELECT s.office_id, CASE WHEN "
                + ended
                + " THEN 'OFFICE_CLOSED' ELSE 'OWNER_CHANGED' END FROM export_schedule s"
                + " WHERE s.enabled AND ("
                + ended
                + " OR NOT EXISTS (SELECT FROM office_membership m JOIN app_user u"
                + " ON u.id = m.user_id WHERE m.id = s.scheduled_by_membership_id"
                + " AND m.office_id = s.office_id"
                + " AND m.role = 'OWNER' AND m.status = 'APPROVED'"
                + " AND u.account_status = 'ACTIVE'))"
                + " ORDER BY s.office_id LIMIT :limit FOR UPDATE OF s SKIP LOCKED")
        .param("limit", limit)
        .query((rs, n) -> new Broken(rs.getLong(1), rs.getString(2)))
        .list();
  }

  public Optional<Long> insertJob(Schedule schedule, Instant now, Instant fileExpiresAt) {
    return jdbcClient
        .sql(
            "INSERT INTO export_job (office_id, created_by_membership_id, scope, table_codes,"
                + " status, file_expires_at, recheck_permission, scheduled_for, created_at,"
                + " updated_at) VALUES (:office, :member, 'TABLES', CAST(:tables AS jsonb),"
                + " 'PENDING', :expires, true, :slot, :now, :now)"
                + " ON CONFLICT (office_id, scheduled_for) WHERE scheduled_for IS NOT NULL"
                + " DO NOTHING RETURNING id")
        .param("office", schedule.officeId())
        .param("member", schedule.scheduledByMembershipId())
        .param("tables", json(schedule.tables()))
        .param("expires", Timestamp.from(fileExpiresAt))
        .param("slot", Timestamp.from(schedule.nextRunAt()))
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .optional();
  }

  public Optional<Run> findLastRun(long officeId) {
    return jdbcClient
        .sql(
            """
            WITH RECURSIVE latest AS (
              (SELECT id, scheduled_for FROM export_job
                WHERE office_id = :office AND scheduled_for IS NOT NULL
                ORDER BY scheduled_for DESC LIMIT 1)
              UNION
              SELECT j.id, parent.scheduled_for FROM export_job j
                JOIN latest parent ON j.retry_of_id = parent.id
               WHERE j.office_id = :office
            )
            SELECT j.id, j.status, j.table_codes::text, latest.scheduled_for,
                   j.completed_at, j.file_expires_at, j.failure_reason, j.file_object_key IS NOT NULL
              FROM latest JOIN export_job j ON j.id = latest.id
             ORDER BY j.id DESC LIMIT 1
            """)
        .param("office", officeId)
        .query(
            (rs, n) ->
                new Run(
                    rs.getLong(1),
                    rs.getString(2),
                    codes(rs.getString(3)),
                    instant(rs.getTimestamp(4)),
                    instant(rs.getTimestamp(5)),
                    instant(rs.getTimestamp(6)),
                    rs.getString(7),
                    rs.getBoolean(8)))
        .optional();
  }

  // 호출자가 예약 행을 잠근 뒤 대기 작업과 그 취소 기록을 함께 확정한다.
  public void cancelPending(long officeId, Long actor, Instant now) {
    jdbcClient
        .sql(
            """
            WITH cancelled AS (
              UPDATE export_job j SET status = 'CANCELLED', updated_at = :now
               WHERE j.office_id = :office AND j.status = 'PENDING' AND %s
               RETURNING j.office_id, j.id
            )
            INSERT INTO export_audit_event
              (office_id, export_job_id, actor_membership_id, action, occurred_at)
            SELECT office_id, id, :actor, 'CANCELLED', :now FROM cancelled
            """
                .formatted(ExportJobJdbcRepository.SCHEDULED_JOB))
        .param("office", officeId)
        .param("actor", actor)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void recordEvent(long officeId, Long actor, String action, Instant now) {
    jdbcClient
        .sql(
            "INSERT INTO export_audit_event (office_id, actor_membership_id, action, occurred_at)"
                + " VALUES (:office, :actor, :action, :now)")
        .param("office", officeId)
        .param("actor", actor)
        .param("action", action)
        .param("now", Timestamp.from(now))
        .update();
  }

  private static Schedule map(ResultSet rs, int rowNum) throws SQLException {
    return new Schedule(
        rs.getLong(1),
        rs.getBoolean(2),
        rs.getString(3),
        codes(rs.getString(4)),
        rs.getLong(5),
        instant(rs.getTimestamp(6)),
        rs.getString(7),
        rs.getLong(8));
  }

  private static String json(List<String> tables) {
    return MAPPER.valueToTree(tables).toString();
  }

  private static List<String> codes(String json) {
    List<String> codes = new ArrayList<>();
    MAPPER.readTree(json).forEach(node -> codes.add(node.asString()));
    return List.copyOf(codes);
  }

  private static Timestamp timestamp(Instant value) {
    return value == null ? null : Timestamp.from(value);
  }

  private static Instant instant(Timestamp value) {
    return value == null ? null : value.toInstant();
  }
}
