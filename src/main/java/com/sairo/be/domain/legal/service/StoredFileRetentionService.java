package com.sairo.be.domain.legal.service;

import com.sairo.be.domain.legal.service.IncidentAlerts.Channel;
import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.DeletionTrace;
import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.Item;
import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.Row;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.MailSender;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.support.LogMasking;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class StoredFileRetentionService {

  static final String LOG_TOKEN = "FILE_RETENTION";
  private static final Duration DELETE_SEND_LIMIT = Duration.ofMinutes(15);
  static final String INCIDENT_PREFIX = "[파일보관] ";
  static final String FAILURE_TITLE = INCIDENT_PREFIX + "삭제 실패";
  static final String BACKLOG_TITLE = INCIDENT_PREFIX + "삭제 적체";
  static final String LEASE_TITLE = INCIDENT_PREFIX + "삭제 연결 확보 실패";
  static final int LEASE_MISS_ALERT_AFTER = 3;
  static final Duration BACKLOG_GRACE = Duration.ofDays(2);
  static final int BATCH_LIMIT = 100;

  public enum Outcome {
    DELETED,
    FAILED,
    DRY_RUN,
    SKIPPED
  }

  public record SweepResult(
      int inserted,
      int due,
      int deleted,
      int failed,
      int dryRun,
      boolean leaseUnavailable,
      boolean deleteEnabled) {}

  private final StoredFileRetentionRepository repository;
  private final ObjectStorage objectStorage;
  private final TransactionTemplate transaction;
  private final IncidentAlerts alerts;
  private final Clock clock;
  private final boolean deleteEnabled;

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
    this.alerts =
        new IncidentAlerts(
            jdbc,
            mailSender,
            alertEmail,
            new Channel(LOG_TOKEN, "업로드 파일 보관·삭제", "[사이로 파일보관] ", "FILE_RETENTION_ALERT"));
    this.clock = clock;
    this.deleteEnabled = deleteEnabled;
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
    int tried = 0;
    boolean leaseUnavailable = false;
    for (Long id : ids) {
      Outcome outcome;
      try {
        outcome = process(id, now);
      } catch (StoredFileDeletionLease.UnavailableException e) {
        log.warn(
            "{}_LEASE_UNAVAILABLE waiting={} sqlState={}",
            LOG_TOKEN,
            ids.size() - tried,
            LogMasking.sqlState(e));
        leaseUnavailable = true;
        break;
      } catch (RuntimeException e) {
        log.error(
            "{}_RECORD_FAILED retentionId={} reason={}",
            LOG_TOKEN,
            id,
            e.getClass().getSimpleName());
        outcome = recordFailure(id, e, now);
      }
      tried++;
      if (outcome == Outcome.DELETED) {
        deleted++;
      } else if (outcome == Outcome.FAILED) {
        failed++;
      } else if (outcome == Outcome.DRY_RUN) {
        dryRun++;
      }
    }
    boolean leaseMissed = leaseUnavailable && tried == 0;
    transaction.executeWithoutResult(
        status -> {
          raiseOrClearAlerts(now);
          raiseOrClearLeaseAlert(leaseMissed, now);
        });
    log.info(
        "{}_SWEEP inserted={} due={} deleted={} failed={} dryRun={} leaseUnavailable={}"
            + " deleteEnabled={}",
        LOG_TOKEN,
        inserted,
        ids.size(),
        deleted,
        failed,
        dryRun,
        leaseUnavailable,
        deleteEnabled);
    return new SweepResult(
        inserted, ids.size(), deleted, failed, dryRun, leaseUnavailable, deleteEnabled);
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
    Instant startedAt = clock.instant();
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
    try {
      if (!lease.tryShareOffice(item.officeId())) {
        throw new IllegalStateException("OFFICE_HOLD_IN_PROGRESS");
      }
      for (String key : prepared.keys()) {
        if (!repository.sourceStillDue(item, now) || repository.officeHoldActive(item.officeId())) {
          throw new IllegalStateException("SOURCE_NO_LONGER_DUE");
        }
        if (!repository.claimStillValid(lease.client(), item.id(), prepared.claimToken())) {
          throw new IllegalStateException("CLAIM_NOT_VALID");
        }
        if (clock.instant().isAfter(startedAt.plus(DELETE_SEND_LIMIT))) {
          throw new IllegalStateException("DELETE_TIME_BUDGET_EXCEEDED");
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

  public OriginalCheck checkOriginals(long id) {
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
    alerts.reconcile(
        FAILURE_TITLE,
        failing > 0,
        "삭제에 실패한 파일 보관 대상 " + failing + "건. 운영 콘솔 파일 보관 목록에서 실패 항목을 확인한다.",
        now);
    alerts.reconcile(
        BACKLOG_TITLE,
        overdue > 0 && deleteEnabled,
        "삭제 기한이 "
            + BACKLOG_GRACE.toDays()
            + "일 넘게 지났는데 지워지지 않은 대상 "
            + overdue
            + "건. 자동 삭제 스위치와 실패 항목을 확인한다.",
        now);
  }

  private void raiseOrClearLeaseAlert(boolean missed, Instant now) {
    int misses = missed ? repository.recordLeaseMiss(now) : 0;
    if (!missed) {
      repository.clearLeaseMisses(now);
    }
    if (missed && misses < LEASE_MISS_ALERT_AFTER) {
      return;
    }
    alerts.reconcile(
        LEASE_TITLE,
        missed,
        "파일 삭제에 쓰는 DB 연결을 " + misses + "회 연속 얻지 못해 삭제를 시작하지 못했다. DB 접속 한도와 사용 중인 접속 수를 확인한다.",
        now);
  }
}
