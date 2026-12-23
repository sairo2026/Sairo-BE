package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.legal.service.StoredFileRetentionService;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class StoredFileRetentionScheduler {

  private final StoredFileRetentionService service;

  public StoredFileRetentionScheduler(StoredFileRetentionService service) {
    this.service = service;
  }

  @Scheduled(
      initialDelayString = "PT3M",
      fixedDelayString = "${sairo.file-retention.sweep-delay:PT10M}")
  @SchedulerLock(
      name = "stored-file-retention-sweep",
      lockAtMostFor = "PT30M",
      lockAtLeastFor = "PT1M")
  public void sweep() {
    service.sweep();
  }
}
