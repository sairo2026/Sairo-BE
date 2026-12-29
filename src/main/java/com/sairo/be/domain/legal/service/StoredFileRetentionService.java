package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.DeletionTrace;
import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.Item;
import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.Row;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.ObjectStorage;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class StoredFileRetentionService {

  static final String LOG_TOKEN = "FILE_RETENTION";
  private static final Duration DELETE_TIME_BUDGET = Duration.ofMinutes(15);
  static final String INCIDENT_PREFIX = "[파일보관] ";
  static final String FAILURE_TITLE = INCIDENT_PREFIX + "삭제 실패";
  static final String BACKLOG_TITLE = INCIDENT_PREFIX + "삭제 적체";
  static final Duration BACKLOG_GRACE = Duration.ofDays(2);
  static final int BATCH_LIMIT = 100;

  public enum Outcome {
    DELETED,
    FAILED,
    DRY_RUN,
    SKIPPED
  }

  public record SweepResult(
      int inserted, int due, int deleted, int failed, int dryRun, boolean deleteEnabled) {}

  private final StoredFileRetentionRepository repository;
  private final ObjectStorage objectStorage;
  private final TransactionTemplate transaction;
  private final JdbcClient jdbc;
  private final MailSender mailSender;
  private final Clock clock;
  private final boolean deleteEnabled;
  private final String alertEmail;

  public StoredFileRetentionService(
      StoredFileRetentionRepository repository,
      ObjectStorage objectStorage,
      TransactionTemplate transaction,
      JdbcClient jdbc,
      MailSender mailSender,
      Clock clock,
      @Value("${sairo.file-retention.delete-enabled:false}") boolean deleteEnabled,
      @Value("${sairo.ops.alert-email:}") String alertEmail) {
    this.repository = repository;
    this.objectStorage = objectStorage;
    this.transaction = transaction;
    this.jdbc = jdbc;
    this.mailSender = mailSender;
    this.clock = clock;
    this.deleteEnabled = deleteEnabled;
    this.alertEmail = alertEmail == null ? "" : alertEmail.strip();
  }

  public boolean deleteEnabled() {
    return deleteEnabled;
  }

  public SweepResult sweep() {
    Instant now = clock.instant();
    int inserted =
        transaction.execute(
            status ->
                repository.sync(StoredFileRetentionRepository.REGISTRATION_EVIDENCE)
                    + repository.sync(StoredFileRetentionRepository.IMPORT_SOURCE_FILE));
    List<Long> ids = repository.findDueIds(now, BATCH_LIMIT);
    int deleted = 0;
    int failed = 0;
    int dryRun = 0;
    for (Long id : ids) {
      Outcome outcome;
      try {
        outcome = process(id, now);
      } catch (RuntimeException e) {
        log.error(
            "{}_RECORD_FAILED retentionId={} reason={}",
            LOG_TOKEN,
            id,
            e.getClass().getSimpleName());
        outcome = recordFailure(id, e, now);
      }
      if (outcome == Outcome.DELETED) {
        deleted++;
      } else if (outcome == Outcome.FAILED) {
        failed++;
      } else if (outcome == Outcome.DRY_RUN) {
        dryRun++;
      }
    }
    transaction.executeWithoutResult(status -> raiseOrClearAlerts(now));
    log.info(
        "{}_SWEEP inserted={} due={} deleted={} failed={} dryRun={} deleteEnabled={}",
        LOG_TOKEN,
        inserted,
        ids.size(),
        deleted,
        failed,
        dryRun,
        deleteEnabled);
    return new SweepResult(inserted, ids.size(), deleted, failed, dryRun, deleteEnabled);
  }

  private Outcome recordFailure(long id, RuntimeException e, Instant now) {
    try {
      return transaction.execute(
          status -> {
            Item item = repository.lockDue(id, now, false).orElse(null);
            if (item == null) {
              return Outcome.SKIPPED;
            }
            repository.markFailed(item, errorCode(e), now, false);
            return Outcome.FAILED;
          });
    } catch (RuntimeException second) {
      log.error("{}_FAILURE_NOT_RECORDED retentionId={}", LOG_TOKEN, id);
      return Outcome.FAILED;
    }
  }

  private record Prepared(
      Item item, List<String> keys, int totalKeys, boolean dryRun, Timestamp claimToken) {}

  Outcome process(long id, Instant now) {
    if (!deleteEnabled) {
      return process(id, now, null);
    }
    StoredFileDeletionLease lease = repository.tryDeletionLease(id).orElse(null);
    if (lease == null) {
      return Outcome.SKIPPED;
    }
    try (lease) {
      return process(id, now, lease);
    }
  }

  private Outcome process(long id, Instant now, StoredFileDeletionLease lease) {
    Prepared prepared = transaction.execute(status -> prepare(id, now));
    if (prepared == null) {
      return Outcome.SKIPPED;
    }
    Item item = prepared.item();
    if (prepared.dryRun()) {
      log.info(
          "{}_DRY_RUN targetType={} targetId={} objects={}",
          LOG_TOKEN,
          item.targetType(),
          item.targetId(),
          prepared.keys().size());
      return Outcome.DRY_RUN;
    }
    String error = null;
    boolean storageCallStarted = false;
    long startedAt = System.nanoTime();
    try {
      if (!lease.tryShareOffice(item.officeId())) {
        throw new IllegalStateException("OFFICE_HOLD_IN_PROGRESS");
      }
      for (String key : prepared.keys()) {
        if (System.nanoTime() - startedAt > DELETE_TIME_BUDGET.toNanos()) {
          throw new IllegalStateException("DELETE_TIME_BUDGET_EXCEEDED");
        }
        if (!repository.sourceStillDue(item, now) || repository.officeHoldActive(item.officeId())) {
          throw new IllegalStateException("SOURCE_NO_LONGER_DUE");
        }
        if (!repository.claimStillValid(lease.client(), item.id(), prepared.claimToken())) {
          throw new IllegalStateException("CLAIM_NOT_VALID");
        }
        storageCallStarted = true;
        objectStorage.delete(key);
        if (objectStorage.exists(key)) {
          throw new IllegalStateException("OBJECT_STILL_EXISTS");
        }
        storageCallStarted = false;
      }
      if (prepared.totalKeys() > prepared.keys().size()) {
        error = "SHARED_OBJECT_KEY";
      }
    } catch (RuntimeException e) {
      error = errorCode(e);
    }
    String failure = error;
    boolean releaseClaim = !storageCallStarted;
    boolean owned =
        Boolean.TRUE.equals(
            transaction.execute(
                status -> {
                  Item locked =
                      repository.lockClaimed(item.id(), prepared.claimToken()).orElse(null);
                  if (locked == null) {
                    return false;
                  }
                  if (failure == null) {
                    repository.markDeleted(locked, prepared.keys().size(), now);
                  } else {
                    repository.markFailed(locked, failure, now, releaseClaim);
                  }
                  return true;
                }));
    if (!owned) {
      log.error("{}_CLAIM_LOST retentionId={}", LOG_TOKEN, item.id());
      return Outcome.FAILED;
    }
    if (failure != null) {
      log.error(
          "{}_DELETE_FAILED targetType={} targetId={} attempts={} reason={}",
          LOG_TOKEN,
          item.targetType(),
          item.targetId(),
          item.attemptCount() + 1,
          failure);
      return Outcome.FAILED;
    }
    log.info(
        "{}_DELETED targetType={} targetId={} objects={}",
        LOG_TOKEN,
        item.targetType(),
        item.targetId(),
        prepared.keys().size());
    return Outcome.DELETED;
  }

  private Prepared prepare(long id, Instant now) {
    repository.lockHoldScope();
    Item item = repository.lockDue(id, now).orElse(null);
    if (item == null) {
      return null;
    }
    repository.lockSource(item);
    if (!repository.sourceStillDue(item, now) || repository.officeHoldActive(item.officeId())) {
      return null;
    }
    List<String> keys = repository.objectKeys(item.targetType(), item.targetId());
    int total = repository.totalKeyCount(item.targetType(), item.targetId());
    if (!deleteEnabled) {
      return new Prepared(item, keys, total, true, null);
    }
    Timestamp claimToken = repository.claim(item, now);
    repository.hideSourceFile(item, now);
    return new Prepared(item, keys, total, false, claimToken);
  }

  public record OriginalCheck(ErrorCode refusal, Timestamp claim, Integer attempts) {}

  public <T> T withOriginalsChecked(long id, Function<OriginalCheck, T> work) {
    StoredFileDeletionLease lease;
    try {
      lease = repository.tryDeletionLease(id).orElse(null);
    } catch (DataAccessException e) {
      log.warn("{}_LEASE_FAILED retentionId={} reason={}", LOG_TOKEN, id, errorCode(e));
      return work.apply(refused(ErrorCode.SERVICE_UNAVAILABLE));
    }
    if (lease == null) {
      return work.apply(refused(ErrorCode.INVALID_TRANSITION));
    }
    try (lease) {
      return work.apply(checkOriginals(id));
    }
  }

  private OriginalCheck checkOriginals(long id) {
    DeletionTrace trace = repository.deletionTrace(id).orElse(null);
    Row row = repository.find(id).orElse(null);
    if (trace == null || row == null || !trace.claimSettled()) {
      return refused(ErrorCode.INVALID_TRANSITION);
    }
    OriginalCheck allowed = new OriginalCheck(null, trace.claim(), trace.attempts());
    if (trace.claim() == null && trace.attempts() == 0) {
      return allowed;
    }
    List<String> keys = repository.allObjectKeys(row.targetType(), row.targetId());
    try {
      boolean present = !keys.isEmpty() && keys.stream().allMatch(objectStorage::exists);
      return present ? allowed : refused(ErrorCode.INVALID_TRANSITION);
    } catch (RuntimeException e) {
      log.warn("{}_ORIGINAL_CHECK_FAILED retentionId={} reason={}", LOG_TOKEN, id, errorCode(e));
      return refused(ErrorCode.SERVICE_UNAVAILABLE);
    }
  }

  private static OriginalCheck refused(ErrorCode refusal) {
    return new OriginalCheck(refusal, null, null);
  }

  private static String errorCode(RuntimeException e) {
    String name = e.getClass().getSimpleName();
    if (e instanceof IllegalStateException && e.getMessage() != null) {
      name = e.getMessage();
    }
    return name.length() > 60 ? name.substring(0, 60) : name;
  }

  void raiseOrClearAlerts(Instant now) {
    long failing = repository.countFailing(now);
    long overdue = repository.countOverdue(now, BACKLOG_GRACE);
    reconcileIncident(
        FAILURE_TITLE,
        failing > 0,
        "삭제에 실패한 파일 보관 대상 " + failing + "건. 운영 콘솔 파일 보관 목록에서 실패 항목을 확인한다.",
        now);
    reconcileIncident(
        BACKLOG_TITLE,
        overdue > 0 && deleteEnabled,
        "삭제 기한이 "
            + BACKLOG_GRACE.toDays()
            + "일 넘게 지났는데 지워지지 않은 대상 "
            + overdue
            + "건. 자동 삭제 스위치와 실패 항목을 확인한다.",
        now);
  }

  private void reconcileIncident(String title, boolean active, String summary, Instant now) {
    boolean open =
        jdbc.sql(
                "SELECT EXISTS (SELECT 1 FROM incident_log WHERE title = :title AND status IN"
                    + " ('DETECTED','CONFIRMED','RESPONDING'))")
            .param("title", title)
            .query(Boolean.class)
            .single();
    if (active && !open) {
      jdbc.sql(
              "INSERT INTO incident_log (title, affected_services, status, detected_at, summary)"
                  + " VALUES (:title, '업로드 파일 보관·삭제', 'DETECTED', :now, :summary)")
          .param("title", title)
          .param("now", Timestamp.from(now))
          .param("summary", summary)
          .update();
      log.error("{}_ALERT title={} summary={}", LOG_TOKEN, title, summary);
      sendMail(title, summary);
    } else if (!active && open) {
      jdbc.sql(
              "UPDATE incident_log SET status = 'RECOVERED', recovered_at = :now, summary ="
                  + " coalesce(summary, '') || ' | 자동 해제: 조건이 사라짐' WHERE title = :title"
                  + " AND status IN ('DETECTED','CONFIRMED','RESPONDING')")
          .param("title", title)
          .param("now", Timestamp.from(now))
          .update();
      log.info("{}_ALERT_RESOLVED title={}", LOG_TOKEN, title);
    }
  }

  private void sendMail(String title, String summary) {
    if (alertEmail.isEmpty()) {
      return;
    }
    try {
      mailSender.send(
          new MailMessage(alertEmail, "[사이로 파일보관] " + title, summary)
              .withEventCode("FILE_RETENTION_ALERT"));
    } catch (RuntimeException e) {
      log.warn("{}_ALERT_MAIL_FAILED reason={}", LOG_TOKEN, e.getClass().getSimpleName());
    }
  }
}
