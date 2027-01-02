package com.sairo.be.domain.visit.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.notification.visit-events.enabled"},
    havingValue = "true")
public class VisitEventNoticeScheduler {

  private final VisitEventNotices notices;

  public VisitEventNoticeScheduler(VisitEventNotices notices) {
    this.notices = notices;
  }

  @Scheduled(fixedDelayString = "PT1M")
  @SchedulerLock(name = "visit-event-notices", lockAtMostFor = "PT5M", lockAtLeastFor = "PT20S")
  public void run() {
    notices.run();
  }
}
