package com.sairo.be.domain.support.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
class EnterpriseLeadNotificationScheduler {
  private final EnterpriseLeadNotificationService delivery;

  EnterpriseLeadNotificationScheduler(EnterpriseLeadNotificationService delivery) {
    this.delivery = delivery;
  }

  @Scheduled(fixedDelayString = "PT1M")
  @SchedulerLock(
      name = "enterprise-lead-notification",
      lockAtMostFor = "PT5M",
      lockAtLeastFor = "PT5S")
  public void run() {
    delivery.deliverDue();
  }
}
