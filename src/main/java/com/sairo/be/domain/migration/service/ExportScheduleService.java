package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.ExportScheduleRequest;
import com.sairo.be.domain.migration.dto.response.ExportScheduleResponse;
import com.sairo.be.domain.migration.dto.response.ExportScheduleResponse.LastRun;
import com.sairo.be.domain.migration.repository.ExportScheduleRepository;
import com.sairo.be.domain.migration.repository.ExportScheduleRepository.Run;
import com.sairo.be.domain.migration.repository.ExportScheduleRepository.Schedule;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.IfMatchVersion;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ExportScheduleService {

  private final ImportPermissions permissions;
  private final ExportScheduleRepository schedules;
  private final OfficeWriteRestriction writeRestriction;
  private final StepUpState stepUpState;
  private final Clock clock;
  private final boolean enabled;

  public ExportScheduleService(
      ImportPermissions permissions,
      ExportScheduleRepository schedules,
      OfficeWriteRestriction writeRestriction,
      StepUpState stepUpState,
      Clock clock,
      @Value("${sairo.export.schedule-enabled:false}") boolean enabled) {
    this.permissions = permissions;
    this.schedules = schedules;
    this.writeRestriction = writeRestriction;
    this.stepUpState = stepUpState;
    this.clock = clock;
    this.enabled = enabled;
  }

  @Transactional
  public ExportScheduleResponse get(StaffPrincipal principal) {
    requireAvailable(principal);
    return response(principal);
  }

  @Transactional
  public ExportScheduleResponse save(
      StaffPrincipal principal, HttpSession session, String ifMatch, JsonNode body) {
    requireAvailable(principal);
    ExportScheduleRequest request = ImportSupportRequestParser.exportSchedule(body);
    long officeId = principal.officeId();
    if (request.enabled()) {
      stepUpState.require(session);
      if (schedules.officeClosed(officeId) || writeRestriction.businessDataWriteBlocked(officeId)) {
        throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
      }
    }
    Optional<Schedule> current = schedules.find(officeId);
    long version = current.isEmpty() && ifMatch == null ? 0 : IfMatchVersion.parse(ifMatch);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Schedule next =
        new Schedule(
            officeId,
            request.enabled(),
            request.frequency(),
            request.tables(),
            principal.membershipId(),
            request.enabled()
                ? ExportFrequency.valueOf(request.frequency()).next(officeId, now)
                : null,
            request.enabled() ? null : "OWNER_STOPPED",
            version);
    boolean saved = version == 0 ? schedules.insert(next, now) : schedules.update(next, now);
    if (!saved) {
      throw new BusinessException(ErrorCode.VERSION_CONFLICT);
    }
    if (!request.enabled()) {
      schedules.cancelPending(officeId, principal.membershipId(), now);
    }
    schedules.recordEvent(
        officeId,
        principal.membershipId(),
        request.enabled() ? "SCHEDULE_SAVED" : "SCHEDULE_STOPPED",
        now);
    return response(principal);
  }

  private void requireAvailable(StaffPrincipal principal) {
    if (!enabled) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    permissions.requireOwner(principal);
  }

  private ExportScheduleResponse response(StaffPrincipal principal) {
    long officeId = principal.officeId();
    Optional<Run> latest = schedules.findLastRun(officeId);
    return schedules
        .find(officeId)
        .map(
            schedule ->
                new ExportScheduleResponse(
                    true,
                    schedule.enabled(),
                    schedule.frequency(),
                    schedule.tables(),
                    TimeRules.toDisplayOffset(schedule.nextRunAt()),
                    schedule.scheduledByMembershipId(),
                    schedule.stoppedReason(),
                    schedule.version(),
                    latest
                        .map(run -> lastRun(run, schedule, principal.membershipId()))
                        .orElse(null)))
        .orElseGet(
            () ->
                new ExportScheduleResponse(
                    false, false, null, List.of(), null, null, null, 0, null));
  }

  private LastRun lastRun(Run run, Schedule schedule, long membershipId) {
    return new LastRun(
        run.exportId(),
        run.status(),
        run.tables(),
        TimeRules.toDisplayOffset(run.scheduledFor()),
        TimeRules.toDisplayOffset(run.completedAt()),
        TimeRules.toDisplayOffset(run.fileExpiresAt()),
        run.failureReason(),
        run.status().equals("COMPLETED")
            && run.hasFile()
            && clock.instant().isBefore(run.fileExpiresAt()),
        (run.status().equals("FAILED") || run.status().equals("CANCELLED"))
            && schedule.enabled()
            && schedule.scheduledByMembershipId() == membershipId
            && !schedules.officeClosed(schedule.officeId())
            && !writeRestriction.businessDataWriteBlocked(schedule.officeId()));
  }
}
