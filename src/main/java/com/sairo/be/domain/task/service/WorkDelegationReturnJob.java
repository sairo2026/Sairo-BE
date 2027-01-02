package com.sairo.be.domain.task.service;

import com.sairo.be.domain.task.repository.HandoverRepository;
import com.sairo.be.domain.task.repository.HandoverRepository.DueDelegation;
import com.sairo.be.global.port.MemberNoticeJob;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.WorkHandoffSwitch;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class WorkDelegationReturnJob implements MemberNoticeJob {

  private static final int PER_RUN = 50;
  private static final Duration LONGEST_RUN = Duration.ofMinutes(2);
  private static final Logger log = LoggerFactory.getLogger(WorkDelegationReturnJob.class);

  private final HandoverRepository repository;
  private final WorkDelegationReturns returns;
  private final WorkHandoffSwitch handoff;
  private final Clock clock;
  private volatile boolean stopping;

  public WorkDelegationReturnJob(
      HandoverRepository repository,
      WorkDelegationReturns returns,
      WorkHandoffSwitch handoff,
      Clock clock) {
    this.repository = repository;
    this.returns = returns;
    this.handoff = handoff;
    this.clock = clock;
  }

  @Override
  public String name() {
    return "delegation-return";
  }

  @Override
  public boolean enabled() {
    return handoff.enabled();
  }

  @Override
  public Duration interval() {
    return Duration.ofMinutes(1);
  }

  @Override
  public void stop() {
    stopping = true;
  }

  @Override
  public void run() {
    Instant started = clock.instant();
    Instant until = started.plus(LONGEST_RUN);
    for (DueDelegation due : repository.dueDelegations(started, PER_RUN)) {
      if (stopping || !clock.instant().isBefore(until)) {
        return;
      }
      try {
        returnUntil(due, until);
      } catch (RuntimeException failure) {
        report(failure);
        postpone(due);
      }
    }
  }

  private void returnUntil(DueDelegation due, Instant until) {
    boolean more = true;
    while (more && !stopping && clock.instant().isBefore(until)) {
      more = returns.returnNext(due.officeId(), due.id());
    }
  }

  private void postpone(DueDelegation due) {
    try {
      returns.recordFailure(due.officeId(), due.id());
    } catch (RuntimeException failure) {
      report(failure);
    }
  }

  private static void report(RuntimeException failure) {
    log.error(
        "휴가 위임을 돌려주지 못했습니다. failureType={} sqlState={}",
        failure.getClass().getSimpleName(),
        LogMasking.sqlState(failure));
  }
}
