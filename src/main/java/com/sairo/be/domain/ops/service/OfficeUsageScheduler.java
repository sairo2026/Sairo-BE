package com.sairo.be.domain.ops.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.office-usage.enabled"},
    havingValue = "true")
public class OfficeUsageScheduler {

  private final OfficeUsageScanService service;

  public OfficeUsageScheduler(OfficeUsageScanService service) {
    this.service = service;
  }

  @Scheduled(cron = "0 5/10 7-8 * * *", zone = "Asia/Seoul")
  @SchedulerLock(name = "office-usage-count", lockAtMostFor = "PT5M", lockAtLeastFor = "PT1M")
  public void run() {
    service.runScheduled();
  }
}
