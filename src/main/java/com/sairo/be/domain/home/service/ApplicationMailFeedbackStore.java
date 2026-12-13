package com.sairo.be.domain.home.service;

import com.sairo.be.global.port.ApplicationMailFeedbackJournal;
import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.support.HmacSupport;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("!migrate")
public class ApplicationMailFeedbackStore implements ApplicationMailFeedbackJournal {
  private static final Duration RETENTION = Duration.ofDays(90);
  private static final Map<String, Integer> PROVIDER_STATES =
      Map.of("DELIVERED", 4, "TEMPORARY_BOUNCE", 5, "PERMANENT_BOUNCE", 6, "COMPLAINT", 7);
  private final JdbcClient jdbc;
  private final Clock clock;
  private final String secret;

  public ApplicationMailFeedbackStore(JdbcClient jdbc, Clock clock, SecurityProperties security) {
    this.jdbc = jdbc;
    this.clock = clock;
    this.secret = security.ticketSecret();
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 8)
  public UUID reserve(String recipient, String eventCode, Long notificationDeliveryId) {
    String recipientHash = recipientHash(recipient);
    Instant now = clock.instant();
    boolean suppressed =
        jdbc.sql(
                "SELECT EXISTS (SELECT FROM application_mail_suppression"
                    + " WHERE recipient_hash = :hash AND expires_at > :now)")
            .param("hash", recipientHash)
            .param("now", Timestamp.from(now))
            .query(Boolean.class)
            .single();
    if (suppressed) {
      throw new MailDeliveryException(true, false, true, "APPLICATION_MAIL_SUPPRESSED");
    }
    UUID id = UUID.randomUUID();
    String event =
        eventCode != null && eventCode.matches("[A-Z][A-Z0-9_]{0,79}")
            ? eventCode
            : "APPLICATION_MAIL";
    jdbc.sql(
            """
            INSERT INTO application_mail_feedback
                (id, recipient_hash, event_code, delivery_id, created_at, updated_at, outcome)
            VALUES (:id, :hash, :event, CAST(:delivery AS bigint), :now, :now, 0)
            """)
        .param("id", id)
        .param("hash", recipientHash)
        .param("event", event)
        .param("delivery", notificationDeliveryId)
        .param("now", Timestamp.from(now))
        .update();
    return id;
  }

  @Override
  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 8)
  public void complete(UUID id, String providerMessageId, boolean submitted, boolean uncertain) {
    int outcome = submitted ? 3 : (uncertain ? 1 : 2);
    jdbc.sql(
            """
            UPDATE application_mail_feedback
               SET provider_message_hash = COALESCE(provider_message_hash, :provider),
                   outcome = GREATEST(outcome, :outcome), updated_at = :now
             WHERE id = :id
            """)
        .param("id", id)
        .param("provider", providerMessageId == null ? null : messageHash(providerMessageId))
        .param("outcome", outcome)
        .param("now", Timestamp.from(clock.instant()))
        .update();
  }

  @Transactional
  public void record(UUID id, String providerMessageId, String recipient, String providerState) {
    Integer outcome = PROVIDER_STATES.get(providerState);
    if (outcome == null) {
      return;
    }
    String providerHash = messageHash(providerMessageId);
    String recipientHash = recipientHash(recipient);
    var found =
        jdbc.sql(
                """
                SELECT id, recipient_hash, provider_message_hash FROM application_mail_feedback
                 WHERE (CAST(:id AS uuid) IS NOT NULL AND id = :id)
                    OR (CAST(:id AS uuid) IS NULL AND provider_message_hash = :provider)
                 FOR UPDATE
                """)
            .param("id", id)
            .param("provider", providerHash)
            .query(
                (rs, index) ->
                    new Feedback(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
            .optional();
    if (found.isEmpty()) {
      return;
    }
    Feedback entry = found.get();
    if (!equalHash(entry.recipientHash(), recipientHash)
        || (entry.providerHash() != null && !equalHash(entry.providerHash(), providerHash))) {
      return;
    }
    Instant now = clock.instant();
    int changed =
        jdbc.sql(
                """
                UPDATE application_mail_feedback
                  SET provider_message_hash = :provider, outcome = :outcome, updated_at = :now
                WHERE id = :id AND outcome < :outcome
                """)
            .param("id", entry.id())
            .param("provider", providerHash)
            .param("outcome", outcome)
            .param("now", Timestamp.from(now))
            .update();
    if (changed == 1 && outcome >= 6) {
      jdbc.sql(
              """
              INSERT INTO application_mail_suppression(recipient_hash, outcome, expires_at)
              VALUES (:recipient, :outcome, :expires)
              ON CONFLICT (recipient_hash) DO UPDATE
                 SET outcome = GREATEST(application_mail_suppression.outcome, EXCLUDED.outcome),
                     expires_at = GREATEST(application_mail_suppression.expires_at, EXCLUDED.expires_at)
              """)
          .param("recipient", recipientHash)
          .param("outcome", outcome)
          .param("expires", Timestamp.from(now.plus(RETENTION)))
          .update();
    }
  }

  @Transactional(timeout = 20)
  public void purge(Instant now) {
    jdbc.sql("DELETE FROM application_mail_feedback WHERE created_at < :cutoff")
        .param("cutoff", Timestamp.from(now.minus(RETENTION)))
        .update();
    jdbc.sql("DELETE FROM application_mail_suppression WHERE expires_at <= :now")
        .param("now", Timestamp.from(now))
        .update();
  }

  private String recipientHash(String address) {
    return HmacSupport.hmacHex(
        secret, "application-mail-recipient:v1:" + address.strip().toLowerCase(Locale.ROOT));
  }

  private String messageHash(String message) {
    return HmacSupport.hmacHex(secret, "application-mail-message:v1:" + message);
  }

  private static boolean equalHash(String first, String second) {
    return MessageDigest.isEqual(
        first.getBytes(StandardCharsets.US_ASCII), second.getBytes(StandardCharsets.US_ASCII));
  }

  private record Feedback(UUID id, String recipientHash, String providerHash) {}
}
