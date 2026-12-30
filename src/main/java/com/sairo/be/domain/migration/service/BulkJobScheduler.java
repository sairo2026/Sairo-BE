package com.sairo.be.domain.migration.service;

import java.time.Clock;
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

  private final BulkJobPurger purger;
  private final Clock clock;

  public BulkJobScheduler(BulkJobPurger purger, Clock clock) {
    this.purger = purger;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT1H")
  @SchedulerLock(name = "bulk-job-purge", lockAtMostFor = "PT30M", lockAtLeastFor = "PT30S")
  public void purge() {
    int removed = purger.purge(clock.instant());
    if (removed > 0) {
      log.info("보관 기간이 지난 일괄 작업 기록을 지웠습니다. count={}", removed);
    }
  }
}
