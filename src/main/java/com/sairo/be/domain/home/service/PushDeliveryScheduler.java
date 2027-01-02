package com.sairo.be.domain.home.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.push.enabled"},
    havingValue = "true")
public class PushDeliveryScheduler {

  private final PushDeliveryService deliveryService;

  public PushDeliveryScheduler(PushDeliveryService deliveryService) {
    this.deliveryService = deliveryService;
  }

  @Scheduled(fixedDelayString = "PT15S")
  @SchedulerLock(name = "push-delivery", lockAtMostFor = "PT5M", lockAtLeastFor = "PT5S")
  public void run() {
    deliveryService.run();
  }
}
