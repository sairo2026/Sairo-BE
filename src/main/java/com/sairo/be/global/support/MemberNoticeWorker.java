package com.sairo.be.global.support;

import com.sairo.be.global.config.BatchConfig;
import com.sairo.be.global.port.MemberNoticeJob;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class MemberNoticeWorker implements DisposableBean {

  static final String LOCK_PREFIX = "member-notice-";
  private static final Duration LOCK_AT_MOST = Duration.ofMinutes(5);
  private static final Duration LONGEST_START_DELAY = Duration.ofSeconds(10);
  private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(10);
  private static final Logger log = LoggerFactory.getLogger(MemberNoticeWorker.class);

  private final List<MemberNoticeJob> jobs;
  private final boolean runsHere;
  private final String mode;
  private final Clock clock;
  private final LockingTaskExecutor locks;
  private ScheduledExecutorService worker;

  public MemberNoticeWorker(
      @Value("${sairo.db.runtime-mode:LEGACY}") String mode,
      @Value("${sairo.batch.enabled:false}") boolean batchEnabled,
      List<MemberNoticeJob> jobs,
      Clock clock,
      JdbcTemplate jdbcTemplate) {
    this.mode = mode;
    this.runsHere = "MEMBER".equals(mode) || ("LEGACY".equals(mode) && batchEnabled);
    this.jobs = jobs.stream().filter(MemberNoticeJob::enabled).toList();
    this.clock = clock;
    this.locks =
        new DefaultLockingTaskExecutor(
            new JdbcTemplateLockProvider(
                JdbcTemplateLockProvider.Configuration.builder()
                    .withJdbcTemplate(jdbcTemplate)
                    .withTableName(BatchConfig.LOCK_TABLE)
                    .usingDbTime()
                    .build()));
  }

  @EventListener(ApplicationReadyEvent.class)
  public synchronized void start() {
    if (jobs.isEmpty() || worker != null) {
      return;
    }
    if (!runsHere) {
      log.info("알림 작업은 이 서버에서 돌리지 않습니다. mode={}", mode);
      return;
    }
    worker =
        Executors.newSingleThreadScheduledExecutor(
            runnable -> {
              Thread thread = new Thread(runnable, "member-notice");
              thread.setDaemon(true);
              return thread;
            });
    for (MemberNoticeJob job : jobs) {
      long millis = job.interval().toMillis();
      worker.scheduleWithFixedDelay(
          () -> runOnce(job),
          Math.min(millis, LONGEST_START_DELAY.toMillis()),
          millis,
          TimeUnit.MILLISECONDS);
    }
    log.info("알림 작업을 시작합니다. mode={} jobs={}", mode, running());
  }

  public synchronized List<String> running() {
    return worker == null ? List.of() : jobs.stream().map(MemberNoticeJob::name).toList();
  }

  private void runOnce(MemberNoticeJob job) {
    try {
      locks.executeWithLock(
          (Runnable) job::run,
          new LockConfiguration(
              clock.instant(),
              LOCK_PREFIX + job.name(),
              LOCK_AT_MOST,
              job.interval().dividedBy(3)));
    } catch (RuntimeException exception) {
      log.error(
          "알림 작업을 마치지 못했습니다. job={} failureType={} sqlState={}",
          job.name(),
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
    }
  }

  @Override
  public synchronized void destroy() {
    if (worker == null) {
      return;
    }
    jobs.forEach(MemberNoticeJob::stop);
    worker.shutdown();
    try {
      if (!worker.awaitTermination(SHUTDOWN_WAIT.toSeconds(), TimeUnit.SECONDS)) {
        worker.shutdownNow();
      }
    } catch (InterruptedException e) {
      worker.shutdownNow();
      Thread.currentThread().interrupt();
    }
    worker = null;
  }
}
