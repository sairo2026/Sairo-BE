package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.global.config.BatchConfig;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class StaffWorkPoller implements DisposableBean {

  private static final int LIMIT = 20;
  private static final int INTERVAL_SECONDS = 30;
  private static final Duration PENDING_WAIT = Duration.ofSeconds(30);
  private static final Duration LOCK_AT_MOST = Duration.ofMinutes(5);
  private static final Duration LOCK_AT_LEAST = Duration.ofSeconds(20);

  private final StaffWorkRuntime runtime;
  private final BulkJobRepository bulkJobs;
  private final BulkJobRunner bulkRunner;
  private final PropertyActivationRunner activations;
  private final ImportRunResumer importRuns;
  private final ImportSessionRepository sessions;
  private final ImportSessionRunner sessionRunner;
  private final ImportUploadRepository uploads;
  private final ImportUploadSplitter splitter;
  private final Clock clock;
  private final LockingTaskExecutor locks;
  private ScheduledExecutorService worker;

  public StaffWorkPoller(
      StaffWorkRuntime runtime,
      BulkJobRepository bulkJobs,
      BulkJobRunner bulkRunner,
      PropertyActivationRunner activations,
      ImportRunResumer importRuns,
      ImportSessionRepository sessions,
      ImportSessionRunner sessionRunner,
      ImportUploadRepository uploads,
      ImportUploadSplitter splitter,
      Clock clock,
      JdbcTemplate jdbcTemplate) {
    this.locks =
        new DefaultLockingTaskExecutor(
            new JdbcTemplateLockProvider(
                JdbcTemplateLockProvider.Configuration.builder()
                    .withJdbcTemplate(jdbcTemplate)
                    .withTableName(BatchConfig.LOCK_TABLE)
                    .usingDbTime()
                    .build()));
    this.runtime = runtime;
    this.bulkJobs = bulkJobs;
    this.bulkRunner = bulkRunner;
    this.activations = activations;
    this.importRuns = importRuns;
    this.sessions = sessions;
    this.sessionRunner = sessionRunner;
    this.uploads = uploads;
    this.splitter = splitter;
    this.clock = clock;
  }

  @EventListener(ApplicationReadyEvent.class)
  public synchronized void start() {
    if (!runtime.polls() || worker != null) {
      return;
    }
    worker =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "staff-work");
              thread.setDaemon(true);
              return thread;
            });
    worker.scheduleWithFixedDelay(this::poll, INTERVAL_SECONDS, INTERVAL_SECONDS, TimeUnit.SECONDS);
  }

  public void poll() {
    once("bulk-job", this::resumableJobs, bulkRunner::dispatch);
    guarded(
        "import-run",
        () -> {
          if (importRuns.hasLostRuns()) {
            locked("import-run", importRuns::resume);
          }
        });
    once("import-session", () -> sessions.runningIdle(LIMIT), sessionRunner::dispatch);
    once("import-upload", this::stalledUploads, splitter::dispatch);
    once("property-activation", () -> activations.idle(LIMIT), activations::dispatch);
  }

  private List<Long> resumableJobs() {
    Instant now = clock.instant();
    return bulkJobs.findResumable(now.minus(PENDING_WAIT), now.minus(BulkJobRunner.STALE), LIMIT);
  }

  private List<Long> stalledUploads() {
    return uploads.findStalled(clock.instant().minus(ImportUploadSplitter.STALE), LIMIT);
  }

  private void once(String work, Supplier<List<Long>> find, Consumer<Long> dispatch) {
    guarded(
        work,
        () -> {
          if (!find.get().isEmpty()) {
            locked(work, () -> find.get().forEach(dispatch));
          }
        });
  }

  private void locked(String work, Runnable step) {
    locks.executeWithLock(
        step,
        new LockConfiguration(clock.instant(), "staff-work-" + work, LOCK_AT_MOST, LOCK_AT_LEAST));
  }

  private static void guarded(String work, Runnable step) {
    try {
      step.run();
    } catch (RuntimeException exception) {
      log.error(
          "직원 작업을 이어 처리하지 못했습니다. work={} failureType={} sqlState={}",
          work,
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
    }
  }

  @Override
  public synchronized void destroy() {
    if (worker != null) {
      worker.shutdownNow();
    }
  }
}
