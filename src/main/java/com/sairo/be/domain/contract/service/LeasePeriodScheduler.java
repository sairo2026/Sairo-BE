package com.sairo.be.domain.contract.service;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 계약 매일 배치(D90-01)다. D-90 후속업무 생성, 임대기간 표시값 갱신, 임대차 만기 알림 발행을 순서대로 한다. */
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class LeasePeriodScheduler {

  private final LeasePeriodScan scan;

  public LeasePeriodScheduler(LeasePeriodScan scan) {
    this.scan = scan;
  }

  @Scheduled(cron = "${sairo.batch.lease-period-scan.cron:0 0 0 * * *}", zone = "Asia/Seoul")
  @SchedulerLock(
      name = LeasePeriodScan.NAME,
      lockAtMostFor = LeasePeriodScan.LOCK_AT_MOST,
      lockAtLeastFor = LeasePeriodScan.LOCK_AT_LEAST)
  public void run() {
    scan.runScheduled();
  }
}
