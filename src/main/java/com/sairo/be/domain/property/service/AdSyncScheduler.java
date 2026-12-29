package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.AdPostingRepository.PropertyKey;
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
public class AdSyncScheduler {

  private final AdSyncService sync;

  public AdSyncScheduler(AdSyncService sync) {
    this.sync = sync;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT10M")
  @SchedulerLock(name = "ad-posting-check", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
  public void run() {
    int failed = 0;
    for (PropertyKey key : sync.dueForCheck()) {
      try {
        sync.propertyChanged(key.officeId(), key.propertyId());
      } catch (RuntimeException e) {
        failed++;
        log.warn("광고 상태 확인 실패 {}", e.getClass().getSimpleName());
      }
    }
    if (failed > 0) {
      log.warn("광고 상태 확인 실패 건수 {}", failed);
    }
  }
}
