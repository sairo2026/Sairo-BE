package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class StaffWorkPoller implements DisposableBean {

  private static final int LIMIT = 20;
  private static final int INTERVAL_SECONDS = 30;
  private static final Duration PENDING_WAIT = Duration.ofSeconds(30);

  private final StaffWorkRuntime runtime;
  private final BulkJobRepository bulkJobs;
  private final BulkJobRunner bulkRunner;
  private final ImportRunResumer importRuns;
  private final ImportSessionRepository sessions;
  private final ImportSessionRunner sessionRunner;
  private final ImportUploadRepository uploads;
  private final ImportUploadSplitter splitter;
  private final Clock clock;
  private ScheduledExecutorService worker;

  public StaffWorkPoller(
      StaffWorkRuntime runtime,
      BulkJobRepository bulkJobs,
      BulkJobRunner bulkRunner,
      ImportRunResumer importRuns,
      ImportSessionRepository sessions,
      ImportSessionRunner sessionRunner,
      ImportUploadRepository uploads,
      ImportUploadSplitter splitter,
      Clock clock) {
    this.runtime = runtime;
    this.bulkJobs = bulkJobs;
    this.bulkRunner = bulkRunner;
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
    Instant now = clock.instant();
    guarded(
        "bulk-job",
        () ->
            bulkJobs
                .findResumable(now.minus(PENDING_WAIT), now.minus(BulkJobRunner.STALE), LIMIT)
                .forEach(bulkRunner::dispatch));
    guarded("import-run", importRuns::resume);
    guarded("import-session", () -> sessionRunner.advanceAll(sessions.runningIdle(LIMIT)));
    guarded(
        "import-upload",
        () ->
            uploads
                .findStalled(now.minus(ImportUploadSplitter.STALE), LIMIT)
                .forEach(splitter::dispatch));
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
