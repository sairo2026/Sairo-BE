package com.sairo.be.domain.visit.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.visit.revocation-spread-enabled"},
    havingValue = "true")
public class RevokedApprovalSpreadScheduler {

  private final RevokedApprovalSpreadService spreadService;

  public RevokedApprovalSpreadScheduler(RevokedApprovalSpreadService spreadService) {
    this.spreadService = spreadService;
  }

  @Scheduled(fixedDelayString = "PT1M")
  @SchedulerLock(
      name = "visit-revocation-spread",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT10S")
  public void run() {
    spreadService.spread();
  }
}
