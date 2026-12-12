package com.sairo.be.domain.home.repository;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 알림의 외부 채널 전달 상태(notification_delivery)를 JDBC로 다룬다. */
@Profile("!migrate")
@Repository
public class NotificationDeliveryRepository {

  public record DueRow(
      Long id,
      Long notificationId,
      String channel,
      int attemptCount,
      Long recipientUserId,
      Long officeId,
      String type,
      String message,
      String eventCode,
      String emailSubject,
      String emailBody) {}

  public record SubscriptionState(String status, boolean cancellationScheduled) {}

  public static final Duration CLAIM_LEASE = Duration.ofMinutes(30);

  private final JdbcClient jdbcClient;

  public NotificationDeliveryRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void enqueue(
      Long notificationId,
      String channel,
      Instant now,
      String eventCode,
      String emailSubject,
      String emailBody) {
    jdbcClient
        .sql(
            "INSERT INTO notification_delivery (notification_id, channel, status, next_attempt_at,"
                + " created_at, updated_at, event_code, email_subject, email_body) VALUES"
                + " (:notification, :channel, 'PENDING', :now, :now, :now, :eventCode, :subject,"
                + " :body) ON CONFLICT (notification_id, channel) DO NOTHING")
        .param("notification", notificationId)
        .param("channel", channel)
        .param("now", Timestamp.from(now))
        .param("eventCode", eventCode)
        .param("subject", emailSubject)
        .param("body", emailBody)
        .update();
  }

  /**
   * 전달할 행을 한 문장으로 잡으면서 다음 시도 시각을 임대 기간만큼 미뤄 두어, 보낸 뒤 기록이 유실돼도 한 행만 다시 보내진다. 임대(30분)는 스케줄러 잠금 최대 유지
   * 시간(10분)보다 길어야 느린 공급자에서 뒤쪽 행을 다른 인스턴스가 중복으로 잡지 않는다.
   */
  public List<DueRow> claimDue(Instant now, int limit) {
    return jdbcClient
        .sql(
            "UPDATE notification_delivery d SET next_attempt_at = :lease FROM notification n WHERE"
                + " n.id = d.notification_id AND d.id IN (SELECT q.id FROM notification_delivery q"
                + " WHERE q.status = 'PENDING' AND q.next_attempt_at <= :now ORDER BY"
                + " q.next_attempt_at, q.id LIMIT :limit FOR UPDATE SKIP LOCKED) RETURNING d.id,"
                + " d.notification_id, d.channel, d.attempt_count, n.recipient_user_id,"
                + " n.office_id, n.notification_type, n.message, d.event_code, d.email_subject,"
                + " d.email_body")
        .param("now", Timestamp.from(now))
        .param("lease", Timestamp.from(now.plus(CLAIM_LEASE)))
        .param("limit", limit)
        .query(
            (rs, i) ->
                new DueRow(
                    rs.getLong("id"),
                    rs.getLong("notification_id"),
                    rs.getString("channel"),
                    rs.getInt("attempt_count"),
                    rs.getLong("recipient_user_id"),
                    (Long) rs.getObject("office_id"),
                    rs.getString("notification_type"),
                    rs.getString("message"),
                    rs.getString("event_code"),
                    rs.getString("email_subject"),
                    rs.getString("email_body")))
        .list()
        .stream()
        .sorted(Comparator.comparing(DueRow::id))
        .toList();
  }

  public Optional<SubscriptionState> subscriptionState(Long officeId) {
    return jdbcClient
        .sql(
            "SELECT s.status, EXISTS (SELECT 1 FROM subscription_cancellation c WHERE"
                + " c.subscription_id = s.id AND c.revoked_at IS NULL) AS cancelled FROM"
                + " subscription s WHERE s.office_id = :office")
        .param("office", officeId)
        .query((rs, i) -> new SubscriptionState(rs.getString("status"), rs.getBoolean("cancelled")))
        .optional();
  }

  public Optional<String> recipientEmail(Long userId) {
    return jdbcClient
        .sql(
            "SELECT CASE WHEN email IS NOT NULL AND email_verified_at IS NOT NULL THEN email"
                + " ELSE kakao_reference_email END FROM app_user WHERE id = :id AND"
                + " account_status = 'ACTIVE'")
        .param("id", userId)
        .query(String.class)
        .optional();
  }

  public void markDelivered(Long id, int attemptCount, Instant now) {
    jdbcClient
        .sql(
            "UPDATE notification_delivery SET status = 'DELIVERED', attempt_count = :attempt,"
                + " last_attempted_at = :now, delivered_at = :now, next_attempt_at = NULL,"
                + " last_error_code = NULL, updated_at = :now WHERE id = :id")
        .param("id", id)
        .param("attempt", attemptCount)
        .param("now", Timestamp.from(now))
        .update();
  }

  public void markRetry(Long id, int attemptCount, Instant now, Instant next, String errorCode) {
    jdbcClient
        .sql(
            "UPDATE notification_delivery SET status = 'PENDING', attempt_count = :attempt,"
                + " last_attempted_at = :now, next_attempt_at = :next, last_error_code = :code,"
                + " updated_at = :now WHERE id = :id")
        .param("id", id)
        .param("attempt", attemptCount)
        .param("now", Timestamp.from(now))
        .param("next", Timestamp.from(next))
        .param("code", errorCode)
        .update();
  }

  public void markTerminal(Long id, String status, int attemptCount, Instant now, String code) {
    jdbcClient
        .sql(
            "UPDATE notification_delivery SET status = :status, attempt_count = :attempt,"
                + " last_attempted_at = :now, next_attempt_at = NULL, last_error_code = :code,"
                + " updated_at = :now WHERE id = :id")
        .param("id", id)
        .param("status", status)
        .param("attempt", attemptCount)
        .param("now", Timestamp.from(now))
        .param("code", code)
        .update();
  }

  public void recordAbandoned(Long deliveryId, Instant now, String errorCode) {
    jdbcClient
        .sql(
            "INSERT INTO system_job_run (job_name, idempotency_key, status, scheduled_at,"
                + " started_at, finished_at, error_code) VALUES ('notification-delivery-retry',"
                + " :key, 'FAILED', :now, :now, :now, :code) ON CONFLICT (idempotency_key) DO"
                + " NOTHING")
        .param("key", "notification-delivery:" + deliveryId)
        .param("now", Timestamp.from(now))
        .param("code", errorCode)
        .update();
  }
}
