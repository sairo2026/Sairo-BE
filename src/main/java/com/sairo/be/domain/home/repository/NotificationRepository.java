package com.sairo.be.domain.home.repository;

import com.sairo.be.global.security.scope.RecordScopeSql;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** 알림함(notification 표)을 JDBC로 다룬다. 수신자 본인과 현재 사무소(또는 사무소 없음) 알림만 읽는다. */
@Profile("!migrate")
@Repository
public class NotificationRepository {

  public record NotificationRow(
      Long id,
      String type,
      String message,
      Instant readAt,
      String targetType,
      Long targetId,
      Instant createdAt) {}

  private static final String SCOPE =
      " WHERE n.recipient_user_id = :user AND (n.office_id IS NULL OR n.office_id = :office)";

  private final JdbcClient jdbcClient;

  public NotificationRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public Long insert(
      Long officeId,
      Long recipientUserId,
      String type,
      String message,
      String targetType,
      Long targetId,
      Instant now) {
    return jdbcClient
        .sql(
            "INSERT INTO notification (office_id, recipient_user_id, notification_type, message,"
                + " target_type, target_id, created_at, updated_at) VALUES (:office, :user, :type,"
                + " :message, :targetType, :targetId, :now, :now) RETURNING id")
        .param("office", officeId)
        .param("user", recipientUserId)
        .param("type", type)
        .param("message", message)
        .param("targetType", targetType)
        .param("targetId", targetId)
        .param("now", Timestamp.from(now))
        .query(Long.class)
        .single();
  }

  private static final String HELD_EXPIRY =
      " AND NOT (n.notification_type = 'CONTRACT_EXPIRY' AND n.target_type = 'CONTRACT' AND NOT"
          + " EXISTS (SELECT 1 FROM contract held WHERE held.id = n.target_id AND held.office_id ="
          + " :office AND held.managing_membership_id = :member))";
  private static final String EXPIRY_TEXT = "'^.*( 계약의 임대차 만기가 .*)$'";

  static String countSql(boolean unreadOnly, boolean narrowed) {
    return "SELECT count(*) FROM notification n"
        + SCOPE
        + unread(unreadOnly)
        + (narrowed ? HELD_EXPIRY : "");
  }

  private static String message(Long visibleTo) {
    return visibleTo == null
        ? "n.message"
        : "CASE WHEN n.notification_type = 'CONTRACT_EXPIRY' AND n.target_type = 'CONTRACT' AND "
            + RecordScopeSql.hiddenProperty(
                "(SELECT held.property_id FROM contract held WHERE held.id = n.target_id)")
            + " THEN CASE WHEN n.message ~ "
            + EXPIRY_TEXT
            + " THEN regexp_replace(n.message, "
            + EXPIRY_TEXT
            + ", '"
            + RecordScopeSql.HIDDEN_PROPERTY
            + "\\1') ELSE '임대차 만기가 다가온 계약이 있습니다' END ELSE n.message END";
  }

  private static Map<String, Object> params(Long userId, Long officeId, Long visibleTo) {
    Map<String, Object> params = new HashMap<>();
    params.put("user", userId);
    params.put("office", officeId);
    if (visibleTo != null) {
      params.put("member", visibleTo);
      RecordScopeSql.bind(params, officeId, visibleTo);
    }
    return params;
  }

  public long count(Long userId, Long officeId, boolean unreadOnly, Long visibleTo) {
    return jdbcClient
        .sql(countSql(unreadOnly, visibleTo != null))
        .params(params(userId, officeId, visibleTo))
        .query(Long.class)
        .single();
  }

  public List<NotificationRow> page(
      Long userId, Long officeId, boolean unreadOnly, int limit, long offset, Long visibleTo) {
    return jdbcClient
        .sql(
            "SELECT n.id, n.notification_type, "
                + message(visibleTo)
                + " AS message, n.read_at, n.target_type, n.target_id, n.created_at FROM"
                + " notification n"
                + SCOPE
                + unread(unreadOnly)
                + (visibleTo == null ? "" : HELD_EXPIRY)
                + " ORDER BY n.created_at DESC, n.id DESC LIMIT :limit OFFSET :offset")
        .params(params(userId, officeId, visibleTo))
        .param("limit", limit)
        .param("offset", offset)
        .query(
            (rs, rowNum) ->
                new NotificationRow(
                    rs.getLong("id"),
                    rs.getString("notification_type"),
                    rs.getString("message"),
                    TaskRepository.instant(rs, "read_at"),
                    rs.getString("target_type"),
                    rs.getObject("target_id", Long.class),
                    TaskRepository.instant(rs, "created_at")))
        .list();
  }

  /** 본인 알림이면 읽음 시각을 처음 한 번만 남기고 true를 돌려준다. 이미 읽은 알림도 true다. */
  public boolean markRead(
      Long notificationId, Long userId, Long officeId, Instant now, Long visibleTo) {
    int matched =
        jdbcClient
            .sql(
                "UPDATE notification n SET read_at = COALESCE(n.read_at, :now), updated_at ="
                    + " CASE WHEN n.read_at IS NULL THEN :now ELSE n.updated_at END"
                    + SCOPE
                    + " AND n.id = :id"
                    + (visibleTo == null ? "" : HELD_EXPIRY))
            .params(params(userId, officeId, visibleTo))
            .param("now", Timestamp.from(now))
            .param("id", notificationId)
            .update();
    return matched > 0;
  }

  /** 본인의 읽지 않은 알림을 모두 읽음 처리하고 처리한 건수를 돌려준다. */
  public int markAllRead(Long userId, Long officeId, Instant now, Long visibleTo) {
    return jdbcClient
        .sql(
            "UPDATE notification n SET read_at = :now, updated_at = :now"
                + SCOPE
                + " AND n.read_at IS NULL"
                + (visibleTo == null ? "" : HELD_EXPIRY))
        .params(params(userId, officeId, visibleTo))
        .param("now", Timestamp.from(now))
        .update();
  }

  /** 수신 설정 키가 꺼져 있는지 본다. 행이 없으면 서비스 기본값(MARKETING만 꺼짐)을 따른다. */
  public boolean channelEnabled(Long userId, String channelKey) {
    return jdbcClient
        .sql(
            "SELECT COALESCE((SELECT enabled FROM app_user_notification_preference WHERE user_id"
                + " = :user AND channel_key = :key), :fallback)")
        .param("user", userId)
        .param("key", channelKey)
        .param("fallback", !"MARKETING".equals(channelKey))
        .query(Boolean.class)
        .single();
  }

  public List<Long> ownerUserIds(Long officeId) {
    return jdbcClient
        .sql(
            "SELECT user_id FROM office_membership WHERE office_id = :office AND role = 'OWNER'"
                + " AND status = 'APPROVED' ORDER BY id")
        .param("office", officeId)
        .query(Long.class)
        .list();
  }

  public Optional<Long> userOfMembership(Long membershipId) {
    return jdbcClient
        .sql("SELECT user_id FROM office_membership WHERE id = :id")
        .param("id", membershipId)
        .query(Long.class)
        .optional();
  }

  public int deleteByTarget(String type, String targetType, Long targetId) {
    jdbcClient
        .sql(
            "DELETE FROM notification_delivery WHERE notification_id IN (SELECT id FROM"
                + " notification WHERE notification_type = :type AND target_type = :targetType"
                + " AND target_id = :targetId)")
        .param("type", type)
        .param("targetType", targetType)
        .param("targetId", targetId)
        .update();
    return jdbcClient
        .sql(
            "DELETE FROM notification WHERE notification_type = :type AND target_type ="
                + " :targetType AND target_id = :targetId")
        .param("type", type)
        .param("targetType", targetType)
        .param("targetId", targetId)
        .update();
  }

  private static String unread(boolean unreadOnly) {
    return unreadOnly ? " AND n.read_at IS NULL" : "";
  }
}
