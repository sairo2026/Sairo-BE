package com.sairo.be.domain.migration.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.notification.import-result.enabled"},
    havingValue = "true")
public class ImportResultNoticeScheduler {

  private final ImportResultNotices notices;

  public ImportResultNoticeScheduler(ImportResultNotices notices) {
    this.notices = notices;
  }

  @Scheduled(fixedDelayString = "PT1M")
  @SchedulerLock(name = "import-result-notices", lockAtMostFor = "PT5M", lockAtLeastFor = "PT20S")
  public void run() {
    notices.tellSessions();
  }
}
