package com.sairo.be.domain.ops.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class TaskViewFaultScheduler {

  private final TaskViewFaultAlertService service;

  public TaskViewFaultScheduler(TaskViewFaultAlertService service) {
    this.service = service;
  }

  @Scheduled(initialDelayString = "PT2M", fixedDelayString = "PT5M")
  @SchedulerLock(name = "task-view-fault-alert", lockAtMostFor = "PT5M", lockAtLeastFor = "PT30S")
  public void check() {
    service.check();
  }
}
