package com.sairo.be.domain.ops.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class OpsDeletionRecordScheduler {

  private final OpsDeletionRecordService service;

  public OpsDeletionRecordScheduler(OpsDeletionRecordService service) {
    this.service = service;
  }

  @Scheduled(initialDelayString = "PT2M", fixedDelayString = "PT5M")
  @SchedulerLock(
      name = "deletion-record-complete",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT1M")
  public void completeMissing() {
    service.completeMissing();
  }
}
