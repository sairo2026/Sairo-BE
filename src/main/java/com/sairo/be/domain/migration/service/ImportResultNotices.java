package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.support.NotificationFeed;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class ImportResultNotices {

  static final String TYPE = "EXPORT_SCHEDULE";
  static final String FEED = "IMPORT";
  static final Duration LONGEST_GAP = Duration.ofHours(1);
  static final Duration LOOK_BACK = Duration.ofDays(7);
  private static final String CHECK = " 가져오기 화면에서 확인해 주세요.";

  private static final Logger log = LoggerFactory.getLogger(ImportResultNotices.class);

  private record SessionRun(
      long id,
      long officeId,
      long membershipId,
      long generation,
      boolean stopped,
      int files,
      long succeeded,
      long failed) {}

  private final NotificationPublisher publisher;
  private final NotificationFeed feed;
  private final JdbcClient jdbcClient;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final boolean enabled;

  public ImportResultNotices(
      NotificationPublisher publisher,
      NotificationFeed feed,
      JdbcClient jdbcClient,
      TransactionTemplate transaction,
      Clock clock,
      @Value("${sairo.notification.import-result.enabled:false}") boolean enabled) {
    this.publisher = publisher;
    this.feed = feed;
    this.jdbcClient = jdbcClient;
    this.transaction = transaction;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void finished(ImportBatch batch, Long runnerMembershipId) {
    if (!enabled || runnerMembershipId == null) {
      return;
    }
    jdbcClient.sql("SAVEPOINT import_result_notice").update();
    try {
      tell(batch, runnerMembershipId);
      jdbcClient.sql("RELEASE SAVEPOINT import_result_notice").update();
    } catch (DataAccessException e) {
      jdbcClient.sql("ROLLBACK TO SAVEPOINT import_result_notice").update();
      log.warn("가져오기 알림 저장 실패 batchId={} 유형={}", batch.getId(), e.getClass().getSimpleName());
    }
  }

  private void tell(ImportBatch batch, long runnerMembershipId) {
    if (ranInSession(batch.getId())) {
      return;
    }
    Optional<Long> user = approvedUser(runnerMembershipId, batch.getOfficeId());
    if (user.isEmpty()) {
      return;
    }
    String head =
        batch.getStatus() == ImportBatchStatus.FAILED ? "가져오기를 끝내지 못했습니다. " : "가져오기가 끝났습니다. ";
    publisher.publishWithoutFailingCaller(
        notice(
            batch.getOfficeId(),
            user.get(),
            head + counts(count(batch.getSucceededCount()), count(batch.getFailedCount()))));
  }

  public int tellSessions() {
    if (!enabled) {
      return 0;
    }
    Instant now = clock.instant();
    Instant activeSince = feed.enter(FEED, now, LONGEST_GAP).activeSince();
    feed.forgetOld(now);
    Instant oldest = now.minus(LOOK_BACK);
    int told = 0;
    for (SessionRun run : endedRuns(activeSince.isAfter(oldest) ? activeSince : oldest)) {
      try {
        told += Boolean.TRUE.equals(transaction.execute(status -> tell(run, now))) ? 1 : 0;
      } catch (RuntimeException e) {
        log.warn("가져오기 알림 저장 실패 sessionId={} 유형={}", run.id(), e.getClass().getSimpleName());
      }
    }
    return told;
  }

  private boolean tell(SessionRun run, Instant now) {
    if (!feed.once("import-session:" + run.id() + ":" + run.generation(), now)) {
      return false;
    }
    Optional<Long> user = approvedUser(run.membershipId(), run.officeId());
    if (user.isEmpty()) {
      return false;
    }
    String head =
        run.stopped()
            ? "여러 파일 가져오기가 중간에 멈췄습니다. 지금까지 "
            : "여러 파일 가져오기가 끝났습니다. 파일 " + run.files() + "개에서 ";
    return publisher
        .publish(notice(run.officeId(), user.get(), head + counts(run.succeeded(), run.failed())))
        .isPresent();
  }

  private static String counts(long succeeded, long failed) {
    return succeeded
        + "줄을 저장했고 실패는 "
        + failed
        + "줄입니다."
        + (failed > 0 || succeeded == 0 ? CHECK : "");
  }

  private static long count(Integer value) {
    return Objects.requireNonNullElse(value, 0);
  }

  private static Notice notice(long officeId, long userId, String message) {
    return new Notice(officeId, userId, TYPE, message, "NONE", null);
  }

  private boolean ranInSession(long batchId) {
    return jdbcClient
        .sql(
            "SELECT EXISTS (SELECT FROM import_batch b JOIN import_session s ON s.id = b.session_id"
                + " WHERE b.id = :id AND s.status = 'RUNNING' AND b.id = ANY(s.run_batch_ids))")
        .param("id", batchId)
        .query(Boolean.class)
        .single();
  }

  private Optional<Long> approvedUser(long membershipId, long officeId) {
    return jdbcClient
        .sql(
            "SELECT user_id FROM office_membership WHERE id = :id AND office_id = :office AND"
                + " status = 'APPROVED'")
        .param("id", membershipId)
        .param("office", officeId)
        .query(Long.class)
        .optional();
  }

  private List<SessionRun> endedRuns(Instant since) {
    return jdbcClient
        .sql(
            """
            SELECT s.id, s.office_id, s.run_membership_id, s.run_generation,
                   s.stopped_reason IS NOT NULL AS stopped,
                   COALESCE(cardinality(s.run_batch_ids), 0) AS files,
                   COALESCE(sum(b.succeeded_count), 0) AS succeeded,
                   COALESCE(sum(b.failed_count), 0) AS failed
              FROM import_session s
              LEFT JOIN import_batch b ON b.id = ANY(s.run_batch_ids) AND b.office_id = s.office_id
             WHERE s.status = 'IDLE' AND s.run_requested_at >= :since
               AND s.run_membership_id IS NOT NULL
               AND s.stopped_reason IS DISTINCT FROM :byUser
               AND NOT EXISTS (SELECT FROM notification_event e
                                WHERE e.event_key = 'import-session:' || s.id || ':'
                                                    || s.run_generation)
             GROUP BY s.id
             ORDER BY s.id LIMIT 100
            """)
        .param("since", Timestamp.from(since))
        .param("byUser", ImportSessionRunner.STOPPED)
        .query(
            (rs, i) ->
                new SessionRun(
                    rs.getLong("id"),
                    rs.getLong("office_id"),
                    rs.getLong("run_membership_id"),
                    rs.getLong("run_generation"),
                    rs.getBoolean("stopped"),
                    rs.getInt("files"),
                    rs.getLong("succeeded"),
                    rs.getLong("failed")))
        .list();
  }
}
