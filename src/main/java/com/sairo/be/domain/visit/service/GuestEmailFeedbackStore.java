package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.GuestEmailSendLock;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.TimeRules;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
@Slf4j
public class GuestEmailFeedbackStore {

  enum Outcome {
    REQUESTED(0),
    FAILED(1),
    UNKNOWN(2),
    ACCEPTED(3),
    TEMPORARY_BOUNCE(4),
    DELIVERED(5),
    PERMANENT_BOUNCE(6),
    COMPLAINT(7);

    private final int rank;

    Outcome(int rank) {
      this.rank = rank;
    }

    boolean refuses() {
      return rank >= PERMANENT_BOUNCE.rank;
    }
  }

  static final long BUSY_RETRY_SECONDS = 3;

  private static final Duration RETENTION = Duration.ofDays(90);
  private static final Duration UNCONFIRMED_RETRY_INTERVAL = Duration.ofMinutes(5);

  private static final String RESERVE =
      """
      WITH address AS (
        SELECT a.person, a.hash
        FROM unnest(CAST(:people AS bigint[]), CAST(:hashes AS bpchar[])) AS a(person, hash)
      )
      INSERT INTO guest_email_delivery_feedback
          (id, office_id, customer_id, link_id, recipient_hash, created_at, updated_at)
      SELECT :id, c.office_id, c.id, l.id, :recipient, :now, :now
      FROM customer c JOIN office o ON o.id = c.office_id
      JOIN visit_coordination vc ON vc.office_id = c.office_id AND vc.customer_id = c.id
      JOIN visit_customer_link l ON l.coordination_id = vc.id AND l.id = :link
      WHERE c.id = :customer AND c.office_id = :office AND c.deleted_at IS NULL
        AND o.closed_at IS NULL AND c.retention_until >= :today
        AND lower(btrim(c.email)) = :currentEmail
        AND l.revoked_at IS NULL AND l.expires_at > :now
        AND NOT EXISTS (
            SELECT 1 FROM address a
            JOIN guest_email_suppression s ON s.office_id = :office AND s.customer_id = a.person
            WHERE s.cause = :complaint OR s.recipient_hash = a.hash
          )
        AND NOT EXISTS (
            SELECT 1 FROM guest_email_delivery_feedback d
            WHERE d.office_id = c.office_id AND d.customer_id = c.id
              AND d.recipient_hash = :recipient AND d.created_at > :retryCutoff
              AND d.outcome IN (:requested, :unknown)
          )
      """;

  private final JdbcClient jdbc;
  private final SecurityProperties security;
  private final Clock clock;
  private final GuestEmailSendLock sendLock;
  private final boolean required;
  private final boolean enabled;
  private final TransactionTemplate completion;

  public GuestEmailFeedbackStore(
      JdbcClient jdbc,
      SecurityProperties security,
      Clock clock,
      GuestEmailSendLock sendLock,
      PlatformTransactionManager transactions,
      @Value("${sairo.delivery.mail.feedback.required:false}") boolean required,
      @Value("${sairo.delivery.mail.feedback.enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.security = security;
    this.clock = clock;
    this.sendLock = sendLock;
    this.required = required;
    this.enabled = enabled;
    this.completion = new TransactionTemplate(transactions);
    this.completion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void holdCustomer(Long office, Long customer) {
    if (!enabled) {
      return;
    }
    try {
      sendLock.limitWait();
      jdbc.sql("SELECT id FROM customer WHERE id = :customer AND office_id = :office FOR KEY SHARE")
          .param("customer", customer)
          .param("office", office)
          .query()
          .listOfRows();
    } catch (DataAccessException e) {
      throw AdvisoryLock.waitedTooLong(e) ? BusinessException.rateLimited(BUSY_RETRY_SECONDS) : e;
    }
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Optional<UUID> startSending(
      Long office, Long customer, Long link, String recipient, List<Long> people) {
    if (!enabled) {
      if (required) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      return Optional.empty();
    }
    UUID id = UUID.randomUUID();
    if (insertStart(id, office, customer, link, recipient, people) != 1) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    return Optional.of(id);
  }

  private int insertStart(
      UUID id, Long office, Long customer, Long link, String recipient, List<Long> people) {
    Instant now = clock.instant();
    return jdbc.sql(RESERVE)
        .param("id", id)
        .param("office", office)
        .param("customer", customer)
        .param("link", link)
        .param("people", people.toArray(Long[]::new))
        .param(
            "hashes",
            people.stream()
                .map(person -> recipientHash(office, person, recipient))
                .toArray(String[]::new))
        .param("recipient", recipientHash(office, customer, recipient))
        .param("currentEmail", recipient.strip().toLowerCase(Locale.ROOT))
        .param("today", TimeRules.displayDate(now))
        .param("now", Timestamp.from(now))
        .param("retryCutoff", Timestamp.from(now.minus(UNCONFIRMED_RETRY_INTERVAL)))
        .param("complaint", Outcome.COMPLAINT.rank)
        .param("requested", Outcome.REQUESTED.rank)
        .param("unknown", Outcome.UNKNOWN.rank)
        .update();
  }

  void completeSafely(UUID id, String messageId, Outcome outcome) {
    try {
      completion.executeWithoutResult(status -> sent(id, messageId, outcome));
    } catch (DataAccessException | TransactionException e) {
      log.warn("고객 이메일 발송 결과 기록 실패 유형={}", e.getClass().getSimpleName());
    }
  }

  private void sent(UUID id, String messageId, Outcome outcome) {
    jdbc.sql(
            """
            UPDATE guest_email_delivery_feedback
            SET message_hash = COALESCE(message_hash, :messageHash),
                outcome = GREATEST(outcome, :outcome), updated_at = :now
            WHERE id = :id
              AND (outcome < :outcome OR (message_hash IS NULL AND :messageHash IS NOT NULL))
            """)
        .param(
            "messageHash", messageId == null ? null : HmacSupport.sha256Hex(messageId), Types.CHAR)
        .param("outcome", outcome.rank)
        .param("now", Timestamp.from(clock.instant()))
        .param("id", id)
        .update();
  }

  @Transactional(timeout = 15)
  public void recordFromQueue(Runnable writeFeedback) {
    jdbc.sql("SET LOCAL lock_timeout = '2500ms'").update();
    jdbc.sql("SET LOCAL statement_timeout = '5s'").update();
    writeFeedback.run();
  }

  @Transactional
  public boolean record(UUID id, String messageId, String recipient, Outcome outcome) {
    String providerHash = HmacSupport.sha256Hex(messageId);
    String match =
        id == null
            ? "d.message_hash = :messageHash"
            : "d.id = :id AND (d.message_hash IS NULL OR d.message_hash = :messageHash)";
    if (outcome.refuses()) {
      Optional<Target> refused = target(match, "", id, providerHash);
      if (refused.isEmpty()) {
        return false;
      }
      sendLock.holdToChangeRefusal(refused.get().office());
    }
    Optional<Target> found =
        target(match, " FOR UPDATE OF c", id, providerHash)
            .filter(
                target ->
                    HmacSupport.constantTimeEquals(
                        target.recipientHash(),
                        recipientHash(target.office(), target.customer(), recipient)));
    found.ifPresent(
        target -> {
          sent(target.id(), messageId, outcome);
          if (outcome.refuses()) {
            suppress(target, outcome);
          }
        });
    return found.isPresent();
  }

  private Optional<Target> target(String match, String lock, UUID id, String messageHash) {
    var query =
        jdbc.sql(
            """
            SELECT d.id, d.office_id, d.customer_id, d.recipient_hash FROM guest_email_delivery_feedback d
            JOIN customer c ON c.id = d.customer_id AND c.office_id = d.office_id
            JOIN office o ON o.id = d.office_id
            WHERE o.closed_at IS NULL AND
            """
                + match
                + lock);
    query.param("messageHash", messageHash);
    if (id != null) {
      query.param("id", id);
    }
    return query
        .query(
            (rs, row) ->
                new Target(
                    rs.getObject("id", UUID.class),
                    rs.getLong("office_id"),
                    rs.getLong("customer_id"),
                    rs.getString("recipient_hash")))
        .optional();
  }

  private void suppress(Target target, Outcome outcome) {
    jdbc.sql(
            """
            INSERT INTO guest_email_suppression
                (office_id, customer_id, recipient_hash, cause, recorded_at)
            VALUES (:office, :customer, :recipient, :cause, :now)
            ON CONFLICT (office_id, customer_id, recipient_hash) DO UPDATE
                SET cause = EXCLUDED.cause
                WHERE guest_email_suppression.cause < EXCLUDED.cause
            """)
        .param("office", target.office())
        .param("customer", target.customer())
        .param("recipient", target.recipientHash())
        .param("cause", outcome.rank)
        .param("now", Timestamp.from(clock.instant()))
        .update();
  }

  @Transactional
  public void purge(Instant cutoff) {
    Instant due = cutoff.minus(RETENTION);
    jdbc.sql(
            """
            DELETE FROM guest_email_delivery_feedback WHERE id IN (
              SELECT d.id FROM guest_email_delivery_feedback d
              JOIN office o ON o.id = d.office_id
              WHERE d.created_at <= :due OR o.closed_at IS NOT NULL
              ORDER BY d.created_at, d.id LIMIT 1000
            )
            """)
        .param("due", Timestamp.from(due))
        .update();
    jdbc.sql(
            """
            DELETE FROM guest_email_suppression WHERE (office_id, customer_id, recipient_hash) IN (
              SELECT s.office_id, s.customer_id, s.recipient_hash FROM guest_email_suppression s
              JOIN office o ON o.id = s.office_id
              WHERE o.closed_at IS NOT NULL
              ORDER BY s.recorded_at LIMIT 1000
            )
            """)
        .update();
  }

  private String recipientHash(long office, long customer, String email) {
    return HmacSupport.hmacHex(
        security.ticketSecret(),
        "guest-email-feedback|"
            + office
            + "|"
            + customer
            + "|"
            + email.strip().toLowerCase(Locale.ROOT));
  }

  private record Target(UUID id, long office, long customer, String recipientHash) {}
}
