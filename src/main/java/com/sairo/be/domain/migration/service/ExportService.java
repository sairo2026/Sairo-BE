package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.dto.request.ExportCreateRequest;
import com.sairo.be.domain.migration.dto.request.ExportPolicyUpdateRequest;
import com.sairo.be.domain.migration.dto.response.ExportAllowedTablesResponse;
import com.sairo.be.domain.migration.dto.response.ExportCreateResponse;
import com.sairo.be.domain.migration.dto.response.ExportEventsResponse;
import com.sairo.be.domain.migration.dto.response.ExportListItem;
import com.sairo.be.domain.migration.dto.response.ExportResultResponse;
import com.sairo.be.domain.migration.dto.response.ExportSummaryResponse;
import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository;
import com.sairo.be.domain.migration.repository.ExportJobJdbcRepository.Row;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.OfficeReturnPeriod;
import com.sairo.be.global.port.OfficeReturnPeriod.DownloadWindow;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.security.StepUpState;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.StatusFilter;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class ExportService {

  public static final Duration FILE_RETENTION = Duration.ofHours(24);
  public static final Duration DOWNLOAD_URL_VALIDITY = Duration.ofMinutes(10);

  private static final int EVENT_LIMIT = 200;

  public enum Status {
    PENDING,
    COMPLETED,
    FAILED,
    CANCELLED
  }

  private final ImportPermissions permissions;
  private final ExportJobJdbcRepository jobRepository;
  private final ExportDispatcher dispatcher;
  private final ObjectStorage objectStorage;
  private final OfficeReturnPeriod returnPeriod;
  private final OfficeWriteRestriction writeRestriction;
  private final StepUpState stepUpState;
  private final AdvisoryLock advisoryLock;
  private final Clock clock;

  public ExportService(
      ImportPermissions permissions,
      ExportJobJdbcRepository jobRepository,
      ExportDispatcher dispatcher,
      ObjectStorage objectStorage,
      OfficeReturnPeriod returnPeriod,
      OfficeWriteRestriction writeRestriction,
      StepUpState stepUpState,
      AdvisoryLock advisoryLock,
      Clock clock) {
    this.permissions = permissions;
    this.jobRepository = jobRepository;
    this.dispatcher = dispatcher;
    this.objectStorage = objectStorage;
    this.returnPeriod = returnPeriod;
    this.writeRestriction = writeRestriction;
    this.stepUpState = stepUpState;
    this.advisoryLock = advisoryLock;
    this.clock = clock;
  }

  @Transactional
  public ExportCreateResponse create(StaffPrincipal principal, HttpSession session, JsonNode body) {
    permissions.requireAgentOrOwner(principal);
    ExportCreateRequest request = ImportSupportRequestParser.exportCreate(body);
    boolean owner = principal.role() == StaffRole.OWNER;
    if (request.scope().equals("FULL")) {
      if (!owner) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
      stepUpState.require(session);
    } else if (!owner) {
      requireAllowed(principal.officeId(), request.tables());
    }
    return start(principal, request.scope(), request.tables(), request.from(), request.to(), null)
        .orElseThrow();
  }

  private Optional<ExportCreateResponse> start(
      StaffPrincipal principal,
      String scope,
      List<String> tables,
      LocalDate from,
      LocalDate to,
      Long retryOfId) {
    Instant created = now();
    return jobRepository
        .insert(
            principal.officeId(),
            principal.membershipId(),
            scope,
            scope.equals("FULL") ? null : tables,
            from,
            to,
            retryOfId,
            created,
            created.plus(FILE_RETENTION))
        .map(
            id -> {
              jobRepository.recordEvent(
                  principal.officeId(), id, principal.membershipId(), "REQUESTED", created);
              dispatcher.dispatch(id);
              return new ExportCreateResponse(
                  id,
                  Status.PENDING.name(),
                  null,
                  null,
                  TimeRules.toDisplayOffset(created.plus(FILE_RETENTION)));
            });
  }

  @Transactional
  public ExportCreateResponse retry(StaffPrincipal principal, HttpSession session, Long exportId) {
    Row job = visible(principal, exportId);
    if (!job.status().equals(Status.FAILED.name())
        && !job.status().equals(Status.CANCELLED.name())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (job.scope().equals("FULL")) {
      stepUpState.require(session);
    }
    if (job.scheduled()) {
      if (!jobRepository.activeSchedule(job.officeId(), principal.membershipId(), true)) {
        throw new BusinessException(ErrorCode.INVALID_TRANSITION);
      }
      if (writeRestriction.businessDataWriteBlocked(job.officeId())) {
        throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
      }
    }
    Optional<ExportCreateResponse> started =
        start(principal, job.scope(), job.tableCodes(), job.from(), job.to(), job.id());
    if (started.isPresent()) {
      jobRepository.recordEvent(
          principal.officeId(), job.id(), principal.membershipId(), "RETRIED", now());
    }
    return started.orElseGet(
        () -> {
          Row existing = jobRepository.findRetry(job.id()).orElseThrow();
          visible(principal, existing.id());
          return new ExportCreateResponse(
              existing.id(),
              existing.status(),
              null,
              null,
              TimeRules.toDisplayOffset(existing.fileExpiresAt()));
        });
  }

  @Transactional
  public ExportResultResponse cancel(StaffPrincipal principal, Long exportId) {
    Row job = visible(principal, exportId);
    if (jobRepository.cancelPending(exportId, now())) {
      jobRepository.recordEvent(
          principal.officeId(), exportId, principal.membershipId(), "CANCELLED", now());
    }
    Row current = visible(principal, job.id());
    if (!current.status().equals(Status.CANCELLED.name())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return toResult(principal, current, null, null);
  }

  @Transactional
  public ExportSummaryResponse summary(StaffPrincipal principal) {
    permissions.requireAgentOrOwner(principal);
    Long creator = principal.role() == StaffRole.OWNER ? null : principal.membershipId();
    return new ExportSummaryResponse(
        TimeRules.toDisplayOffset(
            jobRepository.lastCompleted(principal.officeId(), creator).orElse(null)),
        jobRepository.countPending(principal.officeId(), creator));
  }

  @Transactional
  public ExportEventsResponse events(StaffPrincipal principal, Long exportId) {
    Row job = visible(principal, exportId);
    return new ExportEventsResponse(
        jobRepository.events(job.id(), EVENT_LIMIT).stream()
            .map(
                event ->
                    new ExportEventsResponse.Item(
                        event.action(),
                        event.actorMembershipId(),
                        TimeRules.toDisplayOffset(event.occurredAt())))
            .toList());
  }

  private Row visible(StaffPrincipal principal, Long exportId) {
    permissions.requireAgentOrOwner(principal);
    Row job =
        jobRepository
            .findByIdAndOffice(exportId, principal.officeId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (principal.role() != StaffRole.OWNER) {
      if (job.scheduled()
          || job.createdByMembershipId() != principal.membershipId()
          || job.scope().equals("FULL")) {
        throw new BusinessException(ErrorCode.FORBIDDEN);
      }
      requireAllowed(principal.officeId(), job.tableCodes());
    }
    return job;
  }

  private ExportResultResponse toResult(
      StaffPrincipal principal, Row job, String url, Instant urlExpiresAt) {
    return new ExportResultResponse(
        job.id(),
        job.status(),
        url,
        TimeRules.toDisplayOffset(urlExpiresAt),
        TimeRules.toDisplayOffset(job.fileExpiresAt()),
        job.failureReason(),
        job.tableCodes(),
        job.from(),
        job.to(),
        cancellable(job),
        retryable(job) && (!job.scheduled() || scheduleRetryAllowed(principal)),
        job.scheduled());
  }

  private boolean scheduleRetryAllowed(StaffPrincipal principal) {
    return jobRepository.activeSchedule(principal.officeId(), principal.membershipId(), false)
        && !writeRestriction.businessDataWriteBlocked(principal.officeId());
  }

  private static boolean cancellable(Row job) {
    return job.status().equals(Status.PENDING.name());
  }

  private static boolean retryable(Row job) {
    return job.status().equals(Status.FAILED.name())
        || job.status().equals(Status.CANCELLED.name());
  }

  @Transactional
  public ExportResultResponse get(StaffPrincipal principal, HttpSession session, Long exportId) {
    Row job = visible(principal, exportId);
    Instant now = clock.instant();
    if (!now.isBefore(job.fileExpiresAt())) {
      throw new BusinessException(ErrorCode.EXPORT_EXPIRED);
    }
    String url = null;
    Instant urlExpiresAt = null;
    if (job.status().equals(Status.COMPLETED.name())) {
      if (job.fileObjectKey() == null) {
        throw new BusinessException(ErrorCode.EXPORT_EXPIRED);
      }
      if (job.scheduled()) {
        stepUpState.require(session);
      }
      advisoryLock.lockForTransaction(
          "export-download:" + job.id() + ":" + principal.membershipId());
      now = clock.instant();
      if (Duration.between(now, job.fileExpiresAt()).toSeconds() < 1) {
        throw new BusinessException(ErrorCode.EXPORT_EXPIRED);
      }
      DownloadWindow window =
          returnPeriod.downloadWindow(principal.officeId(), now, DOWNLOAD_URL_VALIDITY);
      if (job.fileExpiresAt().isBefore(window.expiresAt())) {
        window = new DownloadWindow(now, job.fileExpiresAt(), true);
      }
      try {
        url = window.issueNoStoreUrl(objectStorage, job.fileObjectKey());
      } catch (IllegalArgumentException e) {
        throw new BusinessException(ErrorCode.EXPORT_EXPIRED);
      }
      urlExpiresAt = window.expiresAt();
      recordDownload(principal, job.id(), now);
    }
    return toResult(principal, job, url, urlExpiresAt);
  }

  @Transactional
  public PageResponse<ExportListItem> list(
      StaffPrincipal principal, String status, Integer page, Integer size) {
    permissions.requireAgentOrOwner(principal);
    PageQuery pageQuery = PageQuery.of(page, size);
    Set<Status> statuses = StatusFilter.parse(status, Status.class, EnumSet.allOf(Status.class));
    List<String> names = statuses.stream().map(Status::name).toList();
    Long creator = principal.role() == StaffRole.OWNER ? null : principal.membershipId();
    Instant now = clock.instant();
    List<Row> rows =
        jobRepository.list(
            principal.officeId(),
            creator,
            names,
            now,
            (long) pageQuery.page() * pageQuery.size(),
            pageQuery.size());
    long total = jobRepository.count(principal.officeId(), creator, names, now);
    boolean scheduledRetry =
        rows.stream().anyMatch(row -> row.scheduled() && retryable(row))
            && scheduleRetryAllowed(principal);
    return PageResponse.of(
        rows.stream()
            .map(
                row ->
                    new ExportListItem(
                        row.id(),
                        row.scope(),
                        row.status(),
                        TimeRules.toDisplayOffset(row.createdAt()),
                        TimeRules.toDisplayOffset(row.fileExpiresAt()),
                        row.tableCodes(),
                        row.from(),
                        row.to(),
                        row.failureReason(),
                        cancellable(row),
                        retryable(row) && (!row.scheduled() || scheduledRetry),
                        row.createdByMembershipId(),
                        row.scheduled()))
            .toList(),
        pageQuery.page(),
        pageQuery.size(),
        total);
  }

  @Transactional
  public ExportAllowedTablesResponse allowedTables(StaffPrincipal principal) {
    permissions.requireAgentOrOwner(principal);
    return tablesFor(principal.role() == StaffRole.OWNER, principal.officeId());
  }

  @Transactional
  public ExportAllowedTablesResponse updatePolicy(StaffPrincipal principal, JsonNode body) {
    permissions.requireOwner(principal);
    ExportPolicyUpdateRequest request = ImportSupportRequestParser.exportPolicy(body);
    advisoryLock.lockForTransaction("export-policy:" + principal.officeId());
    jobRepository.replaceAllowedTables(principal.officeId(), request.allowedTables());
    return tablesFor(true, principal.officeId());
  }

  private ExportAllowedTablesResponse tablesFor(boolean owner, Long officeId) {
    Set<String> allowed = jobRepository.findAllowedTables(officeId);
    return new ExportAllowedTablesResponse(
        Arrays.stream(ExportTables.values())
            .filter(table -> owner || allowed.contains(table.name()))
            .map(
                table ->
                    new ExportAllowedTablesResponse.Table(
                        table.name(), table.label(), allowed.contains(table.name())))
            .toList());
  }

  private void recordDownload(StaffPrincipal principal, long exportId, Instant now) {
    if (!jobRepository.hasEventSince(
        exportId, principal.membershipId(), "DOWNLOAD_ISSUED", now.minus(DOWNLOAD_URL_VALIDITY))) {
      jobRepository.recordEvent(
          principal.officeId(), exportId, principal.membershipId(), "DOWNLOAD_ISSUED", now());
    }
  }

  private void requireAllowed(Long officeId, List<String> tables) {
    advisoryLock.lockSharedForTransaction("export-policy:" + officeId);
    if (!jobRepository.findAllowedTables(officeId).containsAll(tables)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
