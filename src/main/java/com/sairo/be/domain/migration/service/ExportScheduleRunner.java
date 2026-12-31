package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository;
import com.sairo.be.domain.migration.repository.ExportScheduleRepository;
import com.sairo.be.domain.migration.repository.ExportScheduleRepository.Broken;
import com.sairo.be.domain.migration.repository.ExportScheduleRepository.Schedule;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class ExportScheduleRunner {

  private static final int LIMIT = 50;

  private final ExportScheduleRepository schedules;
  private final ExportJobJdbcRepository jobs;
  private final OfficeWriteRestriction writeRestriction;
  private final ExportScheduleNotices notices;
  private final TransactionTemplate writes;
  private final Clock clock;
  private final boolean enabled;

  public ExportScheduleRunner(
      ExportScheduleRepository schedules,
      ExportJobJdbcRepository jobs,
      OfficeWriteRestriction writeRestriction,
      ExportScheduleNotices notices,
      PlatformTransactionManager transactionManager,
      Clock clock,
      @Value("${sairo.export.schedule-enabled:false}") boolean enabled) {
    this.schedules = schedules;
    this.jobs = jobs;
    this.writeRestriction = writeRestriction;
    this.notices = notices;
    this.writes = new TransactionTemplate(transactionManager);
    this.writes.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
    this.enabled = enabled;
  }

  public int startDue() {
    if (!enabled) {
      return 0;
    }
    int started = 0;
    for (long officeId : schedules.findDue(now(), LIMIT)) {
      try {
        if (Boolean.TRUE.equals(writes.execute(status -> start(officeId)))) {
          started++;
        }
      } catch (RuntimeException e) {
        log.warn(
            "정기 내보내기를 시작하지 못했습니다. officeId={} failureType={} sqlState={}",
            officeId,
            e.getClass().getSimpleName(),
            LogMasking.sqlState(e));
      }
    }
    return started;
  }

  public int stopBroken() {
    Integer stopped =
        writes.execute(
            status -> {
              List<Broken> broken = schedules.lockBroken(LIMIT);
              broken.forEach(item -> stop(item.officeId(), item.reason(), now()));
              return broken.size();
            });
    return stopped == null ? 0 : stopped;
  }

  private boolean start(long officeId) {
    Instant now = now();
    Schedule schedule = schedules.lockDue(officeId, now).orElse(null);
    if (schedule == null) {
      return false;
    }
    if (schedules.officeClosed(officeId)) {
      stop(officeId, "OFFICE_CLOSED", now);
      return false;
    }
    boolean owner =
        jobs.activeRole(officeId, schedule.scheduledByMembershipId(), true)
            .filter("OWNER"::equals)
            .isPresent();
    if (!owner) {
      stop(officeId, "OWNER_CHANGED", now);
      return false;
    }
    if (writeRestriction.businessDataWriteBlocked(officeId)) {
      stop(officeId, "OFFICE_RESTRICTED", now);
      return false;
    }
    var inserted = schedules.insertJob(schedule, now, now.plus(ExportService.FILE_RETENTION));
    inserted.ifPresent(id -> jobs.recordEvent(officeId, id, null, "SCHEDULED", now));
    schedules.advance(
        officeId, ExportFrequency.valueOf(schedule.frequency()).next(officeId, now), now);
    return inserted.isPresent();
  }

  private void stop(long officeId, String reason, Instant now) {
    if (schedules.stop(officeId, reason, now)) {
      schedules.cancelPending(officeId, null, now);
      schedules.recordEvent(officeId, null, "SCHEDULE_STOPPED", now);
      notices.stopped(officeId, reason);
    }
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
