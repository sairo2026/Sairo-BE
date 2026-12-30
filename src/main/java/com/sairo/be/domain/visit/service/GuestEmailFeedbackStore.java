package com.sairo.be.domain.visit.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.SecurityProperties;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.global.support.TimeRules;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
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
  }

  private static final Duration RETENTION = Duration.ofDays(90);
  private static final Duration UNCONFIRMED_RETRY_INTERVAL = Duration.ofMinutes(5);
  private static final int GROUP_ATTEMPTS = 4;

  private static final String GROUP =
      """
      WITH RECURSIVE same_person(id) AS (
        SELECT CAST(:customer AS bigint)
        UNION
        SELECT linked.id FROM same_person p CROSS JOIN LATERAL (
          SELECT m.merged_customer_id AS id FROM customer_merge_log m
          WHERE m.office_id = :office AND m.merged_office_id = :office
            AND m.primary_customer_id = p.id
          UNION ALL
          SELECT m.primary_customer_id FROM customer_merge_log m
          WHERE m.office_id = :office AND m.merged_office_id = :office
            AND m.merged_customer_id = p.id
        ) linked
      ), member AS (
        SELECT ARRAY(SELECT id FROM same_person ORDER BY id) AS people
      )
      """;

  private static final String JUDGE =
      GROUP
          + """
      , address AS (
        SELECT a.person, a.hash
        FROM unnest(CAST(:people AS bigint[]), CAST(:hashes AS bpchar[])) AS a(person, hash)
      ), judgement AS (
        SELECT m.people, m.people = CAST(:people AS bigint[]) AS same_group,
               EXISTS (
                 SELECT 1 FROM same_person p
                 JOIN guest_email_suppression s ON s.office_id = :office AND s.customer_id = p.id
                 LEFT JOIN address a ON a.person = p.id
                 WHERE s.recipient_hash = a.hash
                    OR (s.cause = :complaint AND cardinality(m.people) > 1)
               ) AS refused
        FROM member m
      )
      """;

  private static final String CHECK =
      "SELECT j.people, j.same_group, j.refused, false AS reserved FROM judgement j";

  private static final String RESERVE =
      """
      , reservation AS (
        INSERT INTO guest_email_delivery_feedback
            (id, office_id, customer_id, link_id, recipient_hash, created_at, updated_at)
        SELECT :id, c.office_id, c.id, l.id, :recipient, :now, :now
        FROM judgement j CROSS JOIN customer c JOIN office o ON o.id = c.office_id
        JOIN visit_coordination vc ON vc.office_id = c.office_id AND vc.customer_id = c.id
        JOIN visit_customer_link l ON l.coordination_id = vc.id AND l.id = :link
        WHERE j.same_group AND NOT j.refused
          AND c.id = :customer AND c.office_id = :office AND c.deleted_at IS NULL
          AND o.closed_at IS NULL AND c.retention_until >= :today
          AND lower(btrim(c.email)) = :currentEmail
          AND l.revoked_at IS NULL AND l.expires_at > :now
          AND NOT EXISTS (
              SELECT 1 FROM guest_email_delivery_feedback d
              WHERE d.office_id = c.office_id AND d.customer_id = c.id
                AND d.recipient_hash = :recipient AND d.created_at > :retryCutoff
                AND d.outcome IN (:requested, :unknown)
            )
        RETURNING id
      )
      SELECT j.people, j.same_group, j.refused, EXISTS (SELECT 1 FROM reservation) AS reserved
      FROM judgement j
      """;

  private final JdbcClient jdbc;
  private final SecurityProperties security;
  private final Clock clock;
  private final boolean required;
  private final boolean enabled;
  private final TransactionTemplate completion;

  public GuestEmailFeedbackStore(
      JdbcClient jdbc,
      SecurityProperties security,
      Clock clock,
      PlatformTransactionManager transactions,
      @Value("${sairo.delivery.mail.feedback.required:false}") boolean required,
      @Value("${sairo.delivery.mail.feedback.enabled:false}") boolean enabled) {
    this.jdbc = jdbc;
    this.security = security;
    this.clock = clock;
    this.required = required;
    this.enabled = enabled;
    this.completion = new TransactionTemplate(transactions);
    this.completion.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public Optional<Audience> audience(Long office, Long customer, String recipient) {
    if (!enabled) {
      if (required) {
        throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
      }
      return Optional.empty();
    }
    return Optional.of(
        jdbc.sql(GROUP + "SELECT people FROM member")
            .param("office", office)
            .param("customer", customer)
            .query((rs, row) -> audience(office, customer, recipient, people(rs)))
            .single());
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public UUID reserve(Audience audience, Long link) {
    UUID id = UUID.randomUUID();
    Instant now = clock.instant();
    Judgement judgement =
        judge(
            audience,
            RESERVE,
            Map.of(
                "id", id,
                "link", link,
                "recipient",
                    recipientHash(audience.office(), audience.customer(), audience.recipient()),
                "currentEmail", audience.recipient().strip().toLowerCase(Locale.ROOT),
                "today", TimeRules.displayDate(now),
                "now", Timestamp.from(now),
                "retryCutoff", Timestamp.from(now.minus(UNCONFIRMED_RETRY_INTERVAL)),
                "requested", Outcome.REQUESTED.rank,
                "unknown", Outcome.UNKNOWN.rank));
    if (!judgement.reserved()) {
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
    return id;
  }

  public void requireNotRefused(UUID id, Audience audience) {
    if (judge(audience, CHECK, Map.of()).refused()) {
      log.info("고객 이메일 발송 중단 사유=REFUSED_AFTER_RESERVATION 발송기록={}", id);
      throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
    }
  }

  private Judgement judge(Audience expected, String conclusion, Map<String, ?> params) {
    Audience audience = expected;
    for (int attempt = 0; attempt < GROUP_ATTEMPTS; attempt++) {
      Judgement judgement =
          jdbc.sql(JUDGE + conclusion)
              .params(params)
              .param("office", audience.office())
              .param("customer", audience.customer())
              .param("complaint", Outcome.COMPLAINT.rank)
              .param("people", audience.people())
              .param("hashes", audience.hashes())
              .query(
                  (rs, row) ->
                      new Judgement(
                          people(rs),
                          rs.getBoolean("same_group"),
                          rs.getBoolean("refused"),
                          rs.getBoolean("reserved")))
              .single();
      if (judgement.sameGroup()) {
        return judgement;
      }
      audience =
          audience(
              audience.office(), audience.customer(), audience.recipient(), judgement.people());
    }
    log.warn("고객 이메일 발송 중단 사유=MERGE_GROUP_UNSETTLED");
    throw new BusinessException(ErrorCode.FEATURE_NOT_OPEN);
  }

  private Audience audience(Long office, Long customer, String recipient, Long[] people) {
    String[] hashes = new String[people.length];
    for (int i = 0; i < people.length; i++) {
      hashes[i] = recipientHash(office, people[i], recipient);
    }
    return new Audience(office, customer, recipient, people, hashes);
  }

  private static Long[] people(ResultSet rs) throws SQLException {
    return (Long[]) rs.getArray("people").getArray();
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
  public void record(UUID id, String messageId, String recipient, Outcome outcome) {
    String providerHash = HmacSupport.sha256Hex(messageId);
    String match =
        id == null
            ? "d.message_hash = :messageHash"
            : "d.id = :id AND (d.message_hash IS NULL OR d.message_hash = :messageHash)";
    var query =
        jdbc.sql(
            """
            SELECT d.id, d.office_id, d.customer_id, d.recipient_hash FROM guest_email_delivery_feedback d
            JOIN customer c ON c.id = d.customer_id AND c.office_id = d.office_id
            JOIN office o ON o.id = d.office_id
            WHERE o.closed_at IS NULL AND
            """
                + match
                + " FOR UPDATE OF c");
    query.param("messageHash", providerHash);
    if (id != null) {
      query.param("id", id);
    }
    query
        .query(
            (rs, row) ->
                new Target(
                    rs.getObject("id", UUID.class),
                    rs.getLong("office_id"),
                    rs.getLong("customer_id"),
                    rs.getString("recipient_hash")))
        .optional()
        .filter(
            target ->
                HmacSupport.constantTimeEquals(
                    target.recipientHash(),
                    recipientHash(target.office(), target.customer(), recipient)))
        .ifPresent(
            target -> {
              sent(target.id(), messageId, outcome);
              if (outcome.rank >= Outcome.PERMANENT_BOUNCE.rank) {
                suppress(target, outcome);
              }
            });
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

  record Audience(Long office, Long customer, String recipient, Long[] people, String[] hashes) {}

  private record Judgement(Long[] people, boolean sameGroup, boolean refused, boolean reserved) {}

  private record Target(UUID id, long office, long customer, String recipientHash) {}
}
