package com.sairo.be.global.countjob;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * 정확한 건수를 요청 밖에서 계산하는 작업을 접수·조회·취소한다. 사무소마다 종류별로 한 번에 하나만 실행하고, 서버 한 대에서도 정해진 수만 동시에 실행한다. 상태는
 * Redis에 두어 여러 서버가 같은 작업을 본다.
 *
 * <p>점유 규칙: 서버 동시 실행 허가는 접수할 때 얻고, 실행 스레드가 끝날 때만 돌려준다. 접수 중 실패하면 그 자리에서 돌려준다. 사무소·종류별 자리(lane)는
 * Redis 키 하나로 한 작업만 쥐며, 취소하면 자리는 바로 돌려주어 같은 사무소가 새 작업을 접수할 수 있다. 취소는 허가를 돌려주지 않는다. 이미 시작한 DB 문장이 취소
 * 신호를 받고 돌아올 때까지 허가를 쥐므로 서버 동시 실행 수는 취소가 겹쳐도 정해진 수를 넘지 않는다. 같은 사무소의 연속 접수는 사무소 간격 표지로 늦춘다. 작업이 간격보다
 * 오래 걸리면 끝난 뒤 실행 시간(제한 시간 이내)만큼 간격 표지를 다시 걸므로, 취소한 사용자도 DB 문장이 끝난 뒤에는 같은 제한을 받는다.
 */
@Profile("!migrate")
@Service
public class CountJobService {

  public interface CountTask {
    long count(StaffPrincipal principal, String marker, long timeoutMillis);
  }

  private static final Logger log = LoggerFactory.getLogger(CountJobService.class);
  private static final long RETRY_AFTER_SECONDS = 5;
  private static final String MARKER_PREFIX = "count-job:";
  private static final int CANCEL_ATTEMPTS = 12;
  private static final int CANCEL_ABSENCE_LIMIT = 2;
  private static final long CANCEL_RETRY_MILLIS = 250;
  private static final Duration BUDGET_WINDOW = Duration.ofHours(1);
  private static final int MAX_CAUSE_DEPTH = 32;
  static final String REASON_BUSY = "COUNT_JOB_BUSY";
  static final String REASON_INTERVAL = "COUNT_JOB_INTERVAL";
  static final String REASON_BUDGET = "COUNT_JOB_BUDGET";

  private final CountJobStore store;
  private final JdbcClient jdbcClient;
  private final Clock clock;
  private final MeterRegistry meters;
  private final Semaphore permits;
  private final ExecutorService executor;
  private final ScheduledExecutorService canceller;
  private final long timeoutMillis;
  private final Duration runTtl;
  private final Duration laneTtl;
  private final Duration resultTtl;
  private final Duration reuseTtl;
  private final Duration officeInterval;
  private final int hourlyBudget;

  public CountJobService(
      CountJobStore store,
      JdbcClient jdbcClient,
      Clock clock,
      MeterRegistry meters,
      @Value("${sairo.count-job.concurrency:1}") int concurrency,
      @Value("${sairo.count-job.timeout-ms:60000}") long timeoutMillis,
      @Value("${sairo.count-job.result-ttl-seconds:600}") long resultTtlSeconds,
      @Value("${sairo.count-job.reuse-seconds:30}") long reuseSeconds,
      @Value("${sairo.count-job.office-interval-seconds:3}") long officeIntervalSeconds,
      @Value("${sairo.count-job.office-hourly-budget:30}") int hourlyBudget) {
    this.store = store;
    this.jdbcClient = jdbcClient;
    this.clock = clock;
    this.meters = meters;
    this.permits = new Semaphore(concurrency);
    this.executor =
        Executors.newFixedThreadPool(
            concurrency,
            runnable -> {
              Thread thread = new Thread(runnable, "count-job");
              thread.setDaemon(true);
              return thread;
            });
    this.canceller =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "count-job-cancel");
              thread.setDaemon(true);
              return thread;
            });
    this.timeoutMillis = timeoutMillis;
    this.runTtl = Duration.ofMillis(timeoutMillis).plusSeconds(120);
    this.laneTtl = Duration.ofMillis(timeoutMillis).plusSeconds(30);
    this.resultTtl = Duration.ofSeconds(resultTtlSeconds);
    this.reuseTtl = Duration.ofSeconds(reuseSeconds);
    this.officeInterval = Duration.ofSeconds(officeIntervalSeconds);
    this.hourlyBudget = hourlyBudget;
  }

  @PreDestroy
  void shutdown() {
    executor.shutdownNow();
    canceller.shutdownNow();
  }

  public CountJobView start(
      StaffPrincipal principal, CountJobKind kind, String conditionKey, CountTask task) {
    long officeId = principal.officeId();
    String condition = hash(kind.key() + "|" + conditionKey);
    var recent = store.recentResult(kind, officeId, condition);
    if (recent.isPresent()) {
      var fields = store.load(recent.get());
      if (CountJobStatus.SUCCEEDED.name().equals(fields.get(CountJobStore.STATUS))
          && condition.equals(fields.get(CountJobStore.CONDITION))) {
        return view(recent.get(), fields, true);
      }
    }
    String jobId = UUID.randomUUID().toString();
    if (!store.acquireLane(kind, officeId, jobId, laneTtl)) {
      var owner = store.laneOwner(kind, officeId);
      if (owner.isPresent()) {
        var fields = store.load(owner.get());
        if (condition.equals(fields.get(CountJobStore.CONDITION))
            && CountJobStatus.RUNNING.name().equals(fields.get(CountJobStore.STATUS))) {
          return view(owner.get(), fields, true);
        }
      }
      throw BusinessException.countJobRateLimited(REASON_BUSY, RETRY_AFTER_SECONDS);
    }
    boolean permitted = false;
    boolean budgeted = false;
    try {
      permitted = permits.tryAcquire();
      if (!permitted) {
        releaseLaneQuietly(kind, officeId, jobId);
        throw BusinessException.countJobRateLimited(REASON_BUSY, RETRY_AFTER_SECONDS);
      }
      if (hourlyBudget > 0) {
        budgeted = true;
        if (store.consumeBudget(officeId, BUDGET_WINDOW) > hourlyBudget) {
          long wait = waitOr(store.budgetRemainingSeconds(officeId));
          refundBudgetQuietly(officeId);
          budgeted = false;
          permits.release();
          permitted = false;
          releaseLaneQuietly(kind, officeId, jobId);
          throw BusinessException.countJobRateLimited(REASON_BUDGET, wait);
        }
      }
      if (!claimInterval(officeId)) {
        long wait = waitOr(store.intervalRemainingSeconds(officeId));
        if (budgeted) {
          refundBudgetQuietly(officeId);
          budgeted = false;
        }
        permits.release();
        permitted = false;
        releaseLaneQuietly(kind, officeId, jobId);
        throw BusinessException.countJobRateLimited(REASON_INTERVAL, wait);
      }
    } catch (RuntimeException | Error failure) {
      if (permitted) {
        permits.release();
      }
      if (!(failure instanceof BusinessException)) {
        if (budgeted) {
          refundBudgetQuietly(officeId);
        }
        releaseLaneQuietly(kind, officeId, jobId);
      }
      throw failure;
    }
    long now = clock.millis();
    try {
      store.create(jobId, kind, officeId, condition, now, runTtl);
      executor.execute(() -> run(jobId, kind, principal, condition, task, now));
    } catch (RuntimeException | Error failure) {
      permits.release();
      releaseLaneQuietly(kind, officeId, jobId);
      if (hourlyBudget > 0) {
        refundBudgetQuietly(officeId);
      }
      if (failure instanceof RejectedExecutionException) {
        throw BusinessException.countJobRateLimited(REASON_BUSY, RETRY_AFTER_SECONDS);
      }
      throw failure;
    }
    return view(jobId, store.load(jobId), false);
  }

  private void run(
      String jobId,
      CountJobKind kind,
      StaffPrincipal principal,
      String condition,
      CountTask task,
      long startedMillis) {
    long officeId = principal.officeId();
    try {
      if (!store.isRunning(jobId)) {
        return;
      }
      long total = task.count(principal, MARKER_PREFIX + jobId, timeoutMillis);
      long now = clock.millis();
      if (store.finish(jobId, CountJobStatus.SUCCEEDED, now, total, now, null, resultTtl)) {
        store.rememberResult(kind, officeId, condition, jobId, reuseTtl);
        count(kind, CountJobStatus.SUCCEEDED);
      }
    } catch (RuntimeException failure) {
      String error = isCanceled(failure) ? "COUNT_TIMEOUT" : "COUNT_FAILED";
      log.warn(
          "정확 건수 작업 실패 kind={} error={} cause={}",
          kind.key(),
          error,
          failure.getClass().getSimpleName());
      try {
        if (store.finish(
            jobId, CountJobStatus.FAILED, clock.millis(), null, null, error, resultTtl)) {
          count(kind, CountJobStatus.FAILED);
        }
      } catch (RuntimeException storeFailure) {
        log.warn("정확 건수 작업 상태 기록 실패 cause={}", storeFailure.getClass().getSimpleName());
      }
    } finally {
      try {
        extendIntervalQuietly(officeId, clock.millis() - startedMillis);
      } finally {
        permits.release();
        releaseLaneQuietly(kind, officeId, jobId);
      }
    }
  }

  private static long waitOr(long remainingSeconds) {
    return remainingSeconds < 0 ? RETRY_AFTER_SECONDS : Math.max(1, remainingSeconds);
  }

  private void refundBudgetQuietly(long officeId) {
    try {
      store.refundBudget(officeId);
    } catch (RuntimeException failure) {
      log.warn("정확 건수 작업 예산 반납 실패 cause={}", failure.getClass().getSimpleName());
    }
  }

  private void extendIntervalQuietly(long officeId, long ranMillis) {
    long held = Math.min(ranMillis, timeoutMillis);
    if (officeInterval.isZero() || held <= officeInterval.toMillis()) {
      return;
    }
    try {
      store.setInterval(officeId, Duration.ofMillis(held));
    } catch (RuntimeException failure) {
      log.warn("정확 건수 작업 사무소 간격 연장 실패 cause={}", failure.getClass().getSimpleName());
    }
  }

  private boolean claimInterval(long officeId) {
    return officeInterval.isZero() || store.claimInterval(officeId, officeInterval);
  }

  private void releaseLaneQuietly(CountJobKind kind, long officeId, String jobId) {
    try {
      store.releaseLane(kind, officeId, jobId);
    } catch (RuntimeException failure) {
      log.warn("정확 건수 작업 자리 반납 실패 cause={}", failure.getClass().getSimpleName());
    }
  }

  private static boolean isCanceled(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof SQLException sql && "57014".equals(sql.getSQLState())) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  public CountJobView get(StaffPrincipal principal, CountJobKind kind, String jobId) {
    var fields = owned(principal, kind, jobId);
    if (fields == null) {
      var tomb = store.tombstone(jobId);
      if (tomb.isPresent() && tomb.get().equals(principal.officeId() + "|" + kind.key())) {
        return new CountJobView(jobId, CountJobStatus.EXPIRED, null, null, 0, null, false, null);
      }
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (CountJobStatus.RUNNING.name().equals(fields.get(CountJobStore.STATUS))
        && !store.laneOwner(kind, principal.officeId()).filter(jobId::equals).isPresent()) {
      store.finish(
          jobId, CountJobStatus.FAILED, clock.millis(), null, null, "INTERRUPTED", resultTtl);
      fields = store.load(jobId);
    }
    return view(jobId, fields, false);
  }

  public void cancel(StaffPrincipal principal, CountJobKind kind, String jobId) {
    var fields = owned(principal, kind, jobId);
    if (fields == null) {
      if (store
          .tombstone(jobId)
          .filter(t -> t.equals(principal.officeId() + "|" + kind.key()))
          .isPresent()) {
        return;
      }
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    if (store.finish(jobId, CountJobStatus.CANCELED, clock.millis(), null, null, null, resultTtl)) {
      count(kind, CountJobStatus.CANCELED);
      cancelAttempt(jobId, 0, false, 0);
      releaseLaneQuietly(kind, principal.officeId(), jobId);
    }
  }

  private void cancelAttempt(String jobId, int attempt, boolean seen, int absentObservations) {
    Boolean visible = cancelQuery(jobId);
    boolean nowSeen = seen || Boolean.TRUE.equals(visible);
    // A rollback can clear SET LOCAL application_name before the same task restores it.
    int absences = seen && Boolean.FALSE.equals(visible) ? absentObservations + 1 : 0;
    if (absences >= CANCEL_ABSENCE_LIMIT || attempt >= CANCEL_ATTEMPTS) {
      return;
    }
    try {
      canceller.schedule(
          () -> cancelAttempt(jobId, attempt + 1, nowSeen, absences),
          Math.min(CANCEL_RETRY_MILLIS * (attempt + 1), 2_000),
          TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException shuttingDown) {
      log.warn("정확 건수 작업의 질의 취소 재시도 예약 실패");
    }
  }

  private Boolean cancelQuery(String jobId) {
    try {
      var found =
          jdbcClient
              .sql(
                  "SELECT CASE WHEN state = 'active' THEN pg_cancel_backend(pid) ELSE false END"
                      + " FROM pg_stat_activity"
                      + " WHERE application_name = :marker AND pid <> pg_backend_pid()")
              .param("marker", MARKER_PREFIX + jobId)
              .query((rs, rowNum) -> rs.getBoolean(1))
              .list();
      return !found.isEmpty();
    } catch (RuntimeException failure) {
      log.warn("정확 건수 작업의 질의 취소 실패 cause={}", failure.getClass().getSimpleName());
      return null;
    }
  }

  private Map<String, String> owned(StaffPrincipal principal, CountJobKind kind, String jobId) {
    if (jobId == null || jobId.length() > 64) {
      return null;
    }
    var fields = store.load(jobId);
    if (fields.isEmpty()
        || !Long.toString(principal.officeId()).equals(fields.get(CountJobStore.OFFICE))
        || !kind.key().equals(fields.get(CountJobStore.KIND))) {
      return null;
    }
    return fields;
  }

  private CountJobView view(String jobId, Map<String, String> fields, boolean deduplicated) {
    CountJobStatus status = CountJobStatus.valueOf(fields.get(CountJobStore.STATUS));
    long created = Long.parseLong(fields.get(CountJobStore.CREATED_AT));
    String finished = fields.get(CountJobStore.FINISHED_AT);
    long end = finished == null || finished.isEmpty() ? clock.millis() : Long.parseLong(finished);
    Long total = null;
    OffsetDateTime countedAt = null;
    if (status == CountJobStatus.SUCCEEDED) {
      total = Long.parseLong(fields.get(CountJobStore.TOTAL));
      countedAt =
          TimeRules.toDisplayOffset(
              Instant.ofEpochMilli(Long.parseLong(fields.get(CountJobStore.COUNTED_AT))));
    }
    String error = fields.get(CountJobStore.ERROR);
    return new CountJobView(
        jobId,
        status,
        total,
        countedAt,
        Math.max(0, end - created),
        status == CountJobStatus.RUNNING ? pollAfter(end - created) : null,
        deduplicated,
        status == CountJobStatus.FAILED && error != null && !error.isEmpty() ? error : null);
  }

  private static int pollAfter(long elapsedMillis) {
    return elapsedMillis < 3_000 ? 1_000 : 2_000;
  }

  private void count(CountJobKind kind, CountJobStatus status) {
    meters
        .counter("sairo_count_job_finished", "kind", kind.key(), "status", status.name())
        .increment();
  }

  private static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
