package com.sairo.be.domain.contract.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.contract.repository.ContractScheduleRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class LeasePeriodScanTest {

  private final ContractFollowupService followups = mock(ContractFollowupService.class);
  private final LeasePeriodService periods = mock(LeasePeriodService.class);
  private final ContractExpiryNoticeService expiries = mock(ContractExpiryNoticeService.class);
  private final ContractScheduleNoticeService notices = mock(ContractScheduleNoticeService.class);
  private final ContractScheduleRepository schedules = mock(ContractScheduleRepository.class);
  private final SystemJobRunService jobs = mock(SystemJobRunService.class);
  private final ContractSupport support = mock(ContractSupport.class);
  private final LeasePeriodScan scan =
      new LeasePeriodScan(followups, periods, expiries, notices, schedules, jobs, support);

  @Test
  void 계약_일정_기능이_꺼져_있으면_자정_작업만_기록_없이_지금_순서로_돈다() {
    when(support.extendedFollowups()).thenReturn(false);

    assertThat(scan.missed()).isFalse();
    scan.runScheduled();

    InOrder order = inOrder(followups, periods, expiries, notices);
    order.verify(followups).createDue();
    order.verify(followups).createExtendedDue();
    order.verify(periods).refreshAll();
    order.verify(expiries).publishDue();
    order.verify(notices).publishDue();
    verifyNoInteractions(jobs, schedules);
  }

  @Test
  void 자정_작업과_늦은_작업은_같은_잠금을_쓴다() throws Exception {
    SchedulerLock scheduled =
        LeasePeriodScheduler.class.getMethod("run").getAnnotation(SchedulerLock.class);
    SchedulerLock missed =
        LeasePeriodScan.class.getMethod("runMissed").getAnnotation(SchedulerLock.class);

    assertThat(scheduled.name()).isEqualTo("lease-period-scan");
    assertThat(missed).isEqualTo(scheduled);
  }

  @Test
  void 늦은_작업은_빠졌을_때만_당일_알림보다_먼저_돈다() {
    LeasePeriodScan missing = mock(LeasePeriodScan.class);
    var scheduler = new ContractScheduleRetryScheduler(missing, notices);

    scheduler.run();
    verify(missing, never()).runMissed();
    verify(notices).retryDueToday();

    when(missing.missed()).thenReturn(true);
    scheduler.run();
    InOrder order = inOrder(missing, notices);
    order.verify(missing).runMissed();
    order.verify(notices).retryDueToday();

    when(missing.missed()).thenReturn(false);
    when(missing.running()).thenReturn(true);
    scheduler.run();
    verify(missing).runMissed();
    verify(notices, times(2)).retryDueToday();
  }
}
