package com.sairo.be.domain.office.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class MembershipInvitationScheduler {

  private final MembershipInvitationRunner runner;
  private final MembershipInvitationProcessor processor;

  public MembershipInvitationScheduler(
      MembershipInvitationRunner runner, MembershipInvitationProcessor processor) {
    this.runner = runner;
    this.processor = processor;
  }

  @Scheduled(fixedDelayString = "PT30S")
  @SchedulerLock(name = "membership-invitation", lockAtMostFor = "PT10M", lockAtLeastFor = "PT10S")
  public void retryDue() {
    runner.runDue();
  }

  @Scheduled(cron = "0 20 * * * *", zone = "Asia/Seoul")
  @SchedulerLock(
      name = "membership-invitation-purge",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT1M")
  public void purge() {
    processor.purge();
  }
}
