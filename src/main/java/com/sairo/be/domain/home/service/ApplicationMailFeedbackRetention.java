package com.sairo.be.domain.home.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("prod")
@ConditionalOnProperty(name = "sairo.db.runtime-mode", havingValue = "OPERATOR")
class ApplicationMailFeedbackRetention {
  private final ApplicationMailFeedbackStore store;

  ApplicationMailFeedbackRetention(ApplicationMailFeedbackStore store) {
    this.store = store;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT1H")
  @SchedulerLock(
      name = "application-mail-feedback-retention",
      lockAtMostFor = "PT2M",
      lockAtLeastFor = "PT15S")
  public void purgeExpiredFeedback() {
    for (int batch = 0; batch < 10; batch++) {
      if (!store.purgeExpiredBatch()) {
        return;
      }
    }
  }
}
