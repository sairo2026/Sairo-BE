package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class ImportSessionScheduler {

  private static final int LIMIT = 50;

  private final ImportSessionRepository sessions;
  private final ImportSessionRunner runner;

  public ImportSessionScheduler(ImportSessionRepository sessions, ImportSessionRunner runner) {
    this.sessions = sessions;
    this.runner = runner;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT20S")
  @SchedulerLock(name = "import-session-advance", lockAtMostFor = "PT2M", lockAtLeastFor = "PT5S")
  public void advance() {
    runner.advanceAll(sessions.runningIdle(LIMIT));
  }
}
