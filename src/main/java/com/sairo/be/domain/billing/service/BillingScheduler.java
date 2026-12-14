package com.sairo.be.domain.billing.service;

import java.time.Clock;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class BillingScheduler {

  private final PriceScheduleActivationService activationService;
  private final BillingJobService jobService;
  private final PlanNoticeJobService planNoticeJobService;
  private final ReconciliationAlertService alertService;
  private final BillingKeyCleanup billingKeyCleanup;
  private final LaunchPromotionEnrollmentService launchPromotions;
  private final WithdrawalOriginalService withdrawalOriginals;
  private final Clock clock;

  public BillingScheduler(
      PriceScheduleActivationService activationService,
      BillingJobService jobService,
      PlanNoticeJobService planNoticeJobService,
      ReconciliationAlertService alertService,
      BillingKeyCleanup billingKeyCleanup,
      LaunchPromotionEnrollmentService launchPromotions,
      WithdrawalOriginalService withdrawalOriginals,
      Clock clock) {
    this.activationService = activationService;
    this.jobService = jobService;
    this.planNoticeJobService = planNoticeJobService;
    this.alertService = alertService;
    this.billingKeyCleanup = billingKeyCleanup;
    this.launchPromotions = launchPromotions;
    this.withdrawalOriginals = withdrawalOriginals;
    this.clock = clock;
  }

  @Scheduled(fixedDelayString = "PT5M")
  @SchedulerLock(name = "billing-cycle", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
  public void run() {
    activationService.activateDue(clock.instant());
    jobService.runAll(clock.instant());
    planNoticeJobService.runAll(clock.instant());
    scanAlerts();
    try {
      billingKeyCleanup.retryDue();
    } catch (RuntimeException e) {
      log.error("BILLING_KEY_CLEANUP_FAILED reason={}", e.getClass().getSimpleName());
    }
    try {
      launchPromotions.activateDue(clock.instant());
    } catch (RuntimeException e) {
      log.error(
          "LAUNCH_PROMOTION_PERIOD_CALCULATION_FAILED reason={}", e.getClass().getSimpleName());
    }
  }

  @Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT1M")
  @SchedulerLock(
      name = "withdrawal-original-retention",
      lockAtMostFor = "PT20M",
      lockAtLeastFor = "PT10S")
  public void purgeWithdrawalOriginals() {
    int total = 0;
    int batch;
    do {
      batch = withdrawalOriginals.purgeDue(clock.instant());
      total += batch;
    } while (batch == 100 && total < 1000);
    if (total > 0) {
      log.info("WITHDRAWAL_ORIGINAL_RETENTION purged={}", total);
    }
  }

  /** 거래 대사 경보 점검이다. 점검이 실패해도 청구 주기 자체는 영향받지 않게 로그만 남긴다. */
  private void scanAlerts() {
    try {
      alertService.scan(clock.instant());
    } catch (RuntimeException e) {
      log.error("RECON_ALERT_SCAN_FAILED reason={}", e.getClass().getSimpleName(), e);
    }
  }
}
