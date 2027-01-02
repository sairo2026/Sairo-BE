package com.sairo.be.domain.contract.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.contract.followup-extended-enabled"},
    havingValue = "true")
public class ContractScheduleRetryScheduler {

  private final ContractScheduleNoticeService noticeService;

  public ContractScheduleRetryScheduler(ContractScheduleNoticeService noticeService) {
    this.noticeService = noticeService;
  }

  @Scheduled(
      cron = "${sairo.batch.contract-schedule-retry.cron:0 5/10 * * * *}",
      zone = "Asia/Seoul")
  @SchedulerLock(name = "contract-schedule-retry", lockAtMostFor = "PT10M", lockAtLeastFor = "PT1M")
  public void run() {
    noticeService.retryDueToday();
  }
}
