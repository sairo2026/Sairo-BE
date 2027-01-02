package com.sairo.be.domain.home.repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class PushDeliveryRepository {

  public record Claimed(
      long id,
      UUID claim,
      int attempt,
      Instant expiresAt,
      long notificationId,
      String type,
      long recipientUserId,
      Long officeId,
      boolean read,
      String eventCode,
      Long deviceId,
      Long deviceUserId,
      String tokenCipher,
      String tokenKind,
      Instant registeredAt,
      boolean deviceSession) {}

  static final Duration CLAIM_LEASE = Duration.ofMinutes(10);

  private static final int QUERY_SECONDS = 5;

  private final JdbcClient jdbcClient;

  public PushDeliveryRepository(DataSource dataSource) {
    JdbcTemplate limited = new JdbcTemplate(dataSource);
    limited.setQueryTimeout(QUERY_SECONDS);
    this.jdbcClient = JdbcClient.create(limited);
  }

  public int fanOut(
      Instant since,
      Instant deviceSince,
      Instant now,
      Collection<String> types,
      Collection<String> laterTypes,
      Instant laterAt,
      Duration lifetime,
      boolean everyone,
      Collection<Long> offices) {
    return jdbcClient
        .sql(
            """
            INSERT INTO push_delivery (notification_id, device_id, status, next_attempt_at,
                expires_at, created_at, updated_at)
            SELECT n.id, d.id, 'PENDING',
                   CASE WHEN n.notification_type IN (:laterTypes)
                        THEN GREATEST(CAST(:now AS timestamptz), CAST(:laterAt AS timestamptz))
                        ELSE CAST(:now AS timestamptz) END,
                   n.created_at + make_interval(secs => :lifetime), :now, :now
              FROM mobile_device d
              JOIN notification n ON n.recipient_user_id = d.user_id AND n.read_at IS NULL
                   AND n.created_at >= GREATEST(CAST(:since AS timestamptz), d.created_at)
             WHERE d.session_hash IS NOT NULL AND d.last_registered_at > :deviceSince
               AND n.notification_type IN (:types)
               AND (:everyone OR (COALESCE(n.office_id IN (:offices), true) AND EXISTS (
                     SELECT FROM office_membership m WHERE m.user_id = d.user_id
                        AND m.status = 'APPROVED' AND m.office_id IN (:offices))))
               AND NOT EXISTS (SELECT FROM push_delivery p
                                WHERE p.notification_id = n.id AND p.device_id = d.id)
             ORDER BY n.id, d.id
            ON CONFLICT (notification_id, device_id) DO NOTHING
            """)
        .param("laterTypes", laterTypes)
        .param("laterAt", Timestamp.from(laterAt))
        .param("now", Timestamp.from(now))
        .param("lifetime", (double) lifetime.toSeconds())
        .param("since", Timestamp.from(since))
        .param("deviceSince", Timestamp.from(deviceSince))
        .param("types", types)
        .param("everyone", everyone)
        .param("offices", offices.isEmpty() ? List.of(0L) : offices)
        .update();
  }

  public int expirePending(Instant now) {
    return expire(now, "EXPIRED", " AND expires_at <= :now");
  }

  public int expireAllPending(Instant now) {
    return expire(now, "PUSH_WAS_OFF", "");
  }

  private int expire(Instant now, String code, String condition) {
    return jdbcClient
        .sql(
            "UPDATE push_delivery SET status = 'EXPIRED', next_attempt_at = NULL, claim_token ="
                + " NULL, last_error_code = :code, updated_at = :now WHERE status = 'PENDING'"
                + condition)
        .param("code", code)
        .param("now", Timestamp.from(now))
        .update();
  }

  public List<Long> claimDue(Instant now, UUID claim, int limit) {
    return jdbcClient
        .sql(
            """
            UPDATE push_delivery p SET claim_token = :claim, next_attempt_at = :lease,
                   attempt_count = p.attempt_count + 1, updated_at = :now
              FROM (SELECT id FROM push_delivery WHERE status = 'PENDING'
                       AND next_attempt_at <= :now
                     ORDER BY next_attempt_at, id LIMIT :limit FOR UPDATE SKIP LOCKED) due
             WHERE p.id = due.id
            RETURNING p.id
            """)
        .param("claim", claim)
        .param("lease", Timestamp.from(now.plus(CLAIM_LEASE)))
        .param("now", Timestamp.from(now))
        .param("limit", limit)
        .query(Long.class)
        .list()
        .stream()
        .sorted()
        .toList();
  }

  public Optional<Claimed> load(long id, UUID claim) {
    return jdbcClient
        .sql(
            """
            SELECT p.id, p.attempt_count, p.expires_at, n.id AS notification_id,
                   n.notification_type, n.recipient_user_id, n.office_id,
                   n.read_at IS NOT NULL AS read, e.event_code, d.id AS device_id,
                   d.user_id AS device_user_id, d.token_cipher, d.token_kind, d.last_registered_at,
                   d.session_hash IS NOT NULL AS device_session
              FROM push_delivery p
              JOIN notification n ON n.id = p.notification_id
              LEFT JOIN mobile_device d ON d.id = p.device_id
              LEFT JOIN notification_delivery e ON e.notification_id = n.id AND e.channel = 'EMAIL'
             WHERE p.id = :id AND p.claim_token = :claim AND p.status = 'PENDING'
            """)
        .param("id", id)
        .param("claim", claim)
        .query(
            (rs, i) -> {
              Timestamp registered = rs.getTimestamp("last_registered_at");
              return new Claimed(
                  rs.getLong("id"),
                  claim,
                  rs.getInt("attempt_count"),
                  rs.getTimestamp("expires_at").toInstant(),
                  rs.getLong("notification_id"),
                  rs.getString("notification_type"),
                  rs.getLong("recipient_user_id"),
                  rs.getObject("office_id", Long.class),
                  rs.getBoolean("read"),
                  rs.getString("event_code"),
                  rs.getObject("device_id", Long.class),
                  rs.getObject("device_user_id", Long.class),
                  rs.getString("token_cipher"),
                  rs.getString("token_kind"),
                  registered == null ? null : registered.toInstant(),
                  rs.getBoolean("device_session"));
            })
        .optional();
  }

  public boolean outdated(long notificationId, Collection<String> sameSubject) {
    return jdbcClient
        .sql(
            """
            SELECT COALESCE((n.notification_type IN (:types) AND n.target_id IS NOT NULL AND EXISTS (
                     SELECT FROM notification later
                      WHERE later.recipient_user_id = n.recipient_user_id AND later.id > n.id
                        AND later.created_at >= n.created_at
                        AND later.notification_type IN (:types)
                        AND later.target_type = n.target_type AND later.target_id = n.target_id))
                OR (n.target_type = 'CONTRACT'
                    AND n.notification_type IN ('CONTRACT_EXPIRY', 'CONTRACT_SCHEDULE_DUE')
                    AND NOT EXISTS (
                     SELECT FROM contract c WHERE c.id = n.target_id
                        AND c.contract_status = 'SIGNED' AND c.duplicate_excluded_at IS NULL))
                OR (n.notification_type = 'MEMBERSHIP_APPROVAL_NEEDED' AND NOT EXISTS (
                     SELECT FROM office_membership o
                      WHERE o.id = n.target_id AND o.status = 'PENDING'))
                OR (n.target_type = 'VISIT_COORDINATION'
                    AND n.notification_type <> 'VISIT_RESCHEDULE_NEEDED' AND EXISTS (
                     SELECT FROM visit_coordination v
                      WHERE v.id = n.target_id AND v.status = 'CANCELLED')), false)
              FROM notification n WHERE n.id = :id
            """)
        .param("types", sameSubject)
        .param("id", notificationId)
        .query(Boolean.class)
        .optional()
        .orElse(true);
  }

  public Optional<Long> officeOf(long userId) {
    return jdbcClient
        .sql(
            "SELECT office_id FROM office_membership WHERE user_id = :user AND status = 'APPROVED'"
                + " ORDER BY id LIMIT 1")
        .param("user", userId)
        .query(Long.class)
        .optional();
  }

  public boolean accept(Claimed row, Instant now) {
    return finish(row, "ACCEPTED", null, now);
  }

  public boolean finish(Claimed row, String status, String code, Instant now) {
    return jdbcClient
            .sql(
                "UPDATE push_delivery SET status = :status, next_attempt_at = NULL, claim_token ="
                    + " NULL, last_error_code = :code, accepted_at = CASE WHEN :status ="
                    + " 'ACCEPTED' THEN CAST(:now AS timestamptz) END, updated_at = :now WHERE id ="
                    + " :id AND claim_token = :claim AND status = 'PENDING'")
            .param("status", status)
            .param("code", code)
            .param("now", Timestamp.from(now))
            .param("id", row.id())
            .param("claim", row.claim())
            .update()
        == 1;
  }

  public void retry(Claimed row, Instant next, boolean countAttempt, String code, Instant now) {
    jdbcClient
        .sql(
            "UPDATE push_delivery SET next_attempt_at = :next, claim_token = NULL, last_error_code"
                + " = :code, attempt_count = attempt_count - :back, updated_at = :now WHERE id ="
                + " :id AND claim_token = :claim AND status = 'PENDING'")
        .param("next", Timestamp.from(next))
        .param("code", code)
        .param("back", countAttempt ? 0 : 1)
        .param("now", Timestamp.from(now))
        .param("id", row.id())
        .param("claim", row.claim())
        .update();
  }

  public int release(UUID claim, Instant now) {
    return jdbcClient
        .sql(
            "UPDATE push_delivery SET next_attempt_at = :now, claim_token = NULL, attempt_count ="
                + " attempt_count - 1, updated_at = :now WHERE claim_token = :claim AND status ="
                + " 'PENDING'")
        .param("now", Timestamp.from(now))
        .param("claim", claim)
        .update();
  }

  public int forgetDevice(Claimed row) {
    return jdbcClient
        .sql(
            "DELETE FROM mobile_device WHERE id = :id AND user_id = :user AND last_registered_at ="
                + " :registered")
        .param("id", row.deviceId())
        .param("user", row.deviceUserId())
        .param("registered", Timestamp.from(row.registeredAt()))
        .update();
  }

  public int forgetDevicesBefore(Instant before) {
    return jdbcClient
        .sql(
            "DELETE FROM mobile_device WHERE session_hash IS NOT NULL AND last_registered_at <"
                + " :before")
        .param("before", Timestamp.from(before))
        .update();
  }

  public int deleteFinishedBefore(Instant before) {
    return jdbcClient
        .sql("DELETE FROM push_delivery WHERE created_at < :before AND status <> 'PENDING'")
        .param("before", Timestamp.from(before))
        .update();
  }
}
