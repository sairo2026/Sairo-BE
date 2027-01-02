package com.sairo.be.domain.contract.service;

import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import com.sairo.be.global.support.TimeRules;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class LeasePeriodScan {

  static final String NAME = "lease-period-scan";
  static final String LOCK_AT_MOST = "PT1H";
  static final String LOCK_AT_LEAST = "PT5M";
  static final int MAX_ATTEMPTS = 3;

  private final ContractFollowupService followupService;
  private final LeasePeriodService leasePeriodService;
  private final ContractExpiryNoticeService expiryNoticeService;
  private final ContractScheduleNoticeService scheduleNoticeService;
  private final ContractScheduleRepository schedules;
  private final SystemJobRunService jobRunService;
  private final ContractSupport support;

  public LeasePeriodScan(
      ContractFollowupService followupService,
      LeasePeriodService leasePeriodService,
      ContractExpiryNoticeService expiryNoticeService,
      ContractScheduleNoticeService scheduleNoticeService,
      ContractScheduleRepository schedules,
      SystemJobRunService jobRunService,
      ContractSupport support) {
    this.followupService = followupService;
    this.leasePeriodService = leasePeriodService;
    this.expiryNoticeService = expiryNoticeService;
    this.scheduleNoticeService = scheduleNoticeService;
    this.schedules = schedules;
    this.jobRunService = jobRunService;
    this.support = support;
  }

  public void runScheduled() {
    if (!support.extendedFollowups()) {
      scan();
      return;
    }
    LocalDate today = ContractSupport.today(support.now());
    if (jobRunService.statusOf(key(today)).filter("SUCCESS"::equals).isPresent()) {
      scan();
    } else {
      runRecorded(today);
    }
  }

  public boolean missed() {
    if (!support.extendedFollowups()) {
      return false;
    }
    Instant now = support.now();
    LocalDate today = ContractSupport.today(now);
    jobRunService.reclaimStale(List.of(NAME), now.minus(Duration.parse(LOCK_AT_MOST)));
    return schedules.scanMissed(NAME, key(today), TimeRules.startOfDisplayDay(today), MAX_ATTEMPTS);
  }

  public boolean running() {
    return jobRunService
        .statusOf(key(ContractSupport.today(support.now())))
        .filter("RUNNING"::equals)
        .isPresent();
  }

  @SchedulerLock(name = NAME, lockAtMostFor = LOCK_AT_MOST, lockAtLeastFor = LOCK_AT_LEAST)
  public void runMissed() {
    runRecorded(ContractSupport.today(support.now()));
  }

  private void runRecorded(LocalDate today) {
    jobRunService.runOnce(NAME, null, key(today), TimeRules.startOfDisplayDay(today), this::scan);
  }

  private void scan() {
    followupService.createDue();
    followupService.createExtendedDue();
    leasePeriodService.refreshAll();
    expiryNoticeService.publishDue();
    scheduleNoticeService.publishDue();
  }

  static String key(LocalDate day) {
    return NAME + ":" + day;
  }
}
