package com.sairo.be.domain.home.service;

import java.time.Clock;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("prod")
@ConditionalOnProperty(name = "sairo.db.runtime-mode", havingValue = "MEMBER")
class ApplicationMailFeedbackRetention {
  private final ApplicationMailFeedbackStore store;
  private final Clock clock;

  ApplicationMailFeedbackRetention(ApplicationMailFeedbackStore store, Clock clock) {
    this.store = store;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
  @SchedulerLock(
      name = "application-mail-feedback-retention",
      lockAtMostFor = "PT2M",
      lockAtLeastFor = "PT15S")
  public void purgeExpiredFeedback() {
    store.purge(clock.instant());
  }
}
