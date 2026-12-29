package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class BulkJobScheduler {

  private static final Duration PENDING_WAIT = Duration.ofSeconds(30);
  private static final Duration RETENTION = Duration.ofDays(90);
  private static final int RESUME_LIMIT = 20;
  private static final int PURGE_LIMIT = 100;

  private final BulkJobRepository repository;
  private final BulkJobRunner runner;
  private final Clock clock;

  public BulkJobScheduler(BulkJobRepository repository, BulkJobRunner runner, Clock clock) {
    this.repository = repository;
    this.runner = runner;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT30S")
  @SchedulerLock(name = "bulk-job-resume", lockAtMostFor = "PT2M", lockAtLeastFor = "PT5S")
  public void resume() {
    Instant now = clock.instant();
    repository
        .findResumable(now.minus(PENDING_WAIT), now.minus(BulkJobRunner.STALE), RESUME_LIMIT)
        .forEach(runner::dispatch);
  }

  @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT1H")
  @SchedulerLock(name = "bulk-job-purge", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
  public void purge() {
    int removed = repository.purgeFinishedBefore(clock.instant().minus(RETENTION), PURGE_LIMIT);
    if (removed > 0) {
      log.info("보관 기간이 지난 일괄 작업 기록을 지웠습니다. count={}", removed);
    }
  }
}
