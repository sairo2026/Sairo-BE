package com.sairo.be.domain.ops.service;

import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.legal.service.DeletionHoldService;
import com.sairo.be.domain.legal.service.DeletionTargetService;
import com.sairo.be.domain.legal.service.DeletionTargetService.NotStartedException;
import com.sairo.be.domain.legal.service.DeletionTargetService.Outcome;
import com.sairo.be.domain.legal.service.DeletionTargetService.Plan;
import com.sairo.be.domain.ops.dto.request.OpsPrivacyOpsRequests.DeletionQueueCancelRequest;
import com.sairo.be.domain.ops.dto.request.OpsPrivacyOpsRequests.DeletionQueueExcludeRequest;
import com.sairo.be.domain.ops.dto.request.OpsPrivacyOpsRequests.DeletionQueueVerifyRequest;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.DeletionQueueCancelResponse;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.DeletionQueueExcludeResponse;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.DeletionQueueExecuteResponse;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.DeletionQueueItem;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.DeletionQueuePreviewResponse;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.DeletionQueueVerifyResponse;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.ObjectRef;
import com.sairo.be.domain.ops.dto.response.OpsPrivacyOpsResponses.TargetRef;
import com.sairo.be.domain.ops.repository.OperatorAccountRepository;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository.Filter;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository.Purge;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository.Row;
import com.sairo.be.domain.ops.repository.OpsDeletionQueueRepository.StorageResults;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.TraceIds;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 파기 큐의 조회·미리보기·보존 예외·실행·검증·취소다(OPS-13). 실행자와 다른 활성 개인정보담당이 검증하기 전에는 결과를 SUCCESS로 적지 않는다. */
@Profile("!migrate")
@Service
public class OpsDeletionQueueService {

  private static final Logger log = LoggerFactory.getLogger(OpsDeletionQueueService.class);
  private static final String TARGET = "DELETION_QUEUE";
  private static final Set<String> STATES =
      Set.of("PENDING", "AWAITING_VERIFICATION", "CANCELLED", "SUCCESS", "FAILED", "EXCLUDED");
  private static final String SUCCESS = "SUCCESS";
  private static final String EXCLUDED = "EXCLUDED";
  private static final String FAILED = "FAILED";
  private static final String PURGED_COUNT = "파기 대상 수 ";

  private final OpsDeletionQueueRepository repository;
  private final DeletionTargetService targets;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final OperatorDecisionGuard decisions;
  private final DeletionHoldService holds;
  private final TransactionTemplate transaction;
  private final Clock clock;

  private record Execution(Row row, Plan plan, Instant now, boolean retry, String transaction) {}

  public OpsDeletionQueueService(
      OpsDeletionQueueRepository repository,
      DeletionTargetService targets,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorStepUpState stepUp,
      OperatorDecisionGuard decisions,
      DeletionHoldService holds,
      TransactionTemplate transaction,
      Clock clock) {
    this.repository = repository;
    this.targets = targets;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.decisions = decisions;
    this.holds = holds;
    this.transaction = transaction;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public PageResponse<DeletionQueueItem> list(
      Long queueId, String state, String targetType, Long officeId, PageQuery page) {
    Filter filter =
        new Filter(
            OpsQueryParams.positiveId("queueId", queueId),
            OpsQueryParams.oneOf("state", state, STATES),
            OpsQueryParams.code("targetType", targetType),
            OpsQueryParams.positiveId("officeId", officeId));
    List<DeletionQueueItem> items =
        repository.list(filter, page.size(), (long) page.page() * page.size()).stream()
            .map(OpsDeletionQueueService::item)
            .toList();
    return PageResponse.of(items, page.page(), page.size(), repository.count(filter));
  }

  @Transactional(readOnly = true)
  public DeletionQueueItem get(long queueId) {
    return item(repository.find(queueId).orElseThrow(OpsDeletionQueueService::notFound));
  }

  @Transactional
  public DeletionQueuePreviewResponse preview(long operatorId, long queueId) {
    Row row = repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
    Plan plan = targets.plan(row.targetType(), row.targetId(), clock.instant());
    long targetCount = row.result() == null ? plan.targetCount() : row.targetCount();
    long excludedCount = EXCLUDED.equals(row.result()) ? row.excludedCount() : 0;
    if (pending(row) && !purgedWithoutRecord(queueId)) {
      repository.updateCounts(queueId, targetCount, excludedCount);
    }
    auditLog.insert(operatorId, "DELETION_QUEUE_PREVIEWED", TARGET, queueId, null, now());
    return new DeletionQueuePreviewResponse(
        targetCount,
        excludedCount,
        plan.storageTargets().stream()
            .map(target -> new TargetRef(target.targetType(), target.targetId()))
            .toList(),
        plan.searchIndexTargets().stream()
            .map(target -> new TargetRef(target.targetType(), target.targetId()))
            .toList(),
        plan.fileTargets().stream().map(ObjectRef::new).toList(),
        plan.temporaryExportTargets().stream().map(ObjectRef::new).toList(),
        Stream.concat(
                plan.holdReasons().stream(),
                row.exclusionReason() == null ? Stream.empty() : Stream.of(row.exclusionReason()))
            .toList());
  }

  @Transactional
  public DeletionQueueExcludeResponse exclude(
      long operatorId, long queueId, DeletionQueueExcludeRequest body, HttpSession session) {
    Row row = lockAuthorized(operatorId, queueId, session);
    if (body.approvedByOperatorId() == operatorId) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (!accounts.isActiveWithRole(body.approvedByOperatorId(), OperatorRole.PRIVACY)) {
      throw OpsQueryParams.invalid(
          "approvedByOperatorId", FieldErrorCode.NOT_ALLOWED, "활성 개인정보담당이어야 합니다.");
    }
    Instant now = now();
    Instant holdExpiresAt = body.holdExpiresAt().toInstant();
    Instant reviewAt = body.exclusionReviewedAt().toInstant();
    if (!holdExpiresAt.isAfter(now)) {
      throw OpsQueryParams.invalid(
          "holdExpiresAt", FieldErrorCode.OUT_OF_RANGE, "보류 만료 시각은 현재 이후여야 합니다.");
    }
    if (reviewAt.isAfter(holdExpiresAt)) {
      throw OpsQueryParams.invalid(
          "exclusionReviewedAt", FieldErrorCode.OUT_OF_RANGE, "재검토 예정일은 보류 만료 시각 이전이어야 합니다.");
    }
    boolean legacy = legacyHold(row);
    if ((!pending(row) && !legacy) || hasPendingHold(row, now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (holds.fileDeletionInFlight(officeScope(row))) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (legacy && holdExpiresAt.isBefore(row.holdExpiresAt())) {
      throw OpsQueryParams.invalid(
          "holdExpiresAt", FieldErrorCode.OUT_OF_RANGE, "기존 보류 만료 시각보다 앞설 수 없습니다.");
    }
    String reason = body.exclusionReason().strip();
    long version =
        repository.requestHold(
            queueId, reason, operatorId, body.approvedByOperatorId(), holdExpiresAt, reviewAt);
    auditLog.insert(operatorId, "DELETION_QUEUE_HOLD_REQUESTED", TARGET, queueId, reason, now);
    return new DeletionQueueExcludeResponse(
        queueId,
        "PENDING_APPROVAL",
        reason,
        toDisplayOffset(holdExpiresAt),
        toDisplayOffset(reviewAt),
        version);
  }

  public DeletionQueueExcludeResponse approveHold(
      long operatorId, long queueId, long version, HttpSession session) {
    return LockedChange.execute(
        transaction,
        "DELETION_QUEUE_LOCK_DISCONNECTED",
        () -> lockApprovable(operatorId, queueId, version, session),
        row -> approveHold(operatorId, row));
  }

  private Row lockApprovable(long operatorId, long queueId, long version, HttpSession session) {
    Row row = lockAuthorized(operatorId, queueId, session);
    Instant now = now();
    if (!hasPendingHold(row, now) || !Objects.equals(row.holdRequestVersion(), version)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Long holdOfficeId =
        row.officeId() != null
            ? row.officeId()
            : ("OFFICE_DATA".equals(row.targetType()) ? row.targetId() : null);
    if (holds.fileDeletionInFlight(holdOfficeId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (Objects.equals(row.holdRequestedByOperatorId(), operatorId)) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    if (!Objects.equals(row.holdRequestedApproverId(), operatorId)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
    return row;
  }

  private DeletionQueueExcludeResponse approveHold(long operatorId, Row row) {
    repository.approveHold(row.id(), operatorId, Math.max(row.targetCount(), 1));
    auditLog.insert(
        operatorId, "DELETION_QUEUE_EXCLUDED", TARGET, row.id(), row.exclusionReason(), now());
    return new DeletionQueueExcludeResponse(
        row.id(),
        EXCLUDED,
        row.exclusionReason(),
        toDisplayOffset(row.holdExpiresAt()),
        toDisplayOffset(row.exclusionReviewedAt()),
        row.holdRequestVersion());
  }

  private static boolean hasPendingHold(Row row, Instant now) {
    return pending(row) && row.holdRequestVersion() != null && row.holdExpiresAt().isAfter(now);
  }

  private static boolean legacyHold(Row row) {
    return EXCLUDED.equals(row.result()) && row.holdRequestVersion() == null;
  }

  private static Long officeScope(Row row) {
    return "OFFICE_DATA".equals(row.targetType()) ? Long.valueOf(row.targetId()) : row.officeId();
  }

  public DeletionQueueExecuteResponse execute(long operatorId, long queueId, HttpSession session) {
    AtomicBoolean notStarted = new AtomicBoolean();
    try {
      return LockedChange.execute(
          transaction,
          "DELETION_QUEUE_LOCK_DISCONNECTED",
          () -> lockExecutable(operatorId, queueId, session),
          execution -> {
            Outcome outcome;
            try {
              outcome = purge(operatorId, execution);
            } catch (NotStartedException e) {
              notStarted.set(true);
              throw e;
            }
            return recordExecution(operatorId, execution, outcome);
          });
    } catch (RuntimeException e) {
      if (!notStarted.get()) {
        throw e;
      }
      log.warn(
          "DELETION_QUEUE_NOT_STARTED traceId={} sqlState={}",
          TraceIds.currentOrNew(),
          LogMasking.sqlState(e));
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
    }
  }

  private Execution lockExecutable(long operatorId, long queueId, HttpSession session) {
    Runnable confirmAuthority =
        decisions.beginIrreversible(operatorId, session, OperatorRole.PRIVACY);
    holds.lock();
    Row row = repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
    Instant now = now();
    boolean retry = row.executedAt() != null && FAILED.equals(row.result());
    if (row.cancelledAt() != null
        || (row.result() != null && !retry)
        || (row.executedAt() != null && !retry)
        || now.isBefore(row.scheduledAt())
        || purgedWithoutRecord(queueId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (holds.hasActiveHold(row.targetType(), row.targetId(), officeScope(row), 0L, now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Plan plan = targets.plan(row.targetType(), row.targetId(), now);
    if (!plan.supported() || !plan.holdReasons().isEmpty()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    repository.updateCounts(queueId, plan.targetCount(), 0);
    confirmAuthority.run();
    return new Execution(row, plan, now, retry, repository.currentTransaction());
  }

  private Outcome purge(long operatorId, Execution execution) {
    Row row = execution.row();
    Outcome outcome =
        targets.execute(
            row.targetType(),
            row.targetId(),
            execution.plan(),
            () -> recordPurge(operatorId, execution));
    return FAILED.equals(outcome.storageResult()) && purgedWithoutRecord(row.id())
        ? targets.deleteFiles(row.targetType(), row.targetId())
        : outcome;
  }

  private void recordPurge(long operatorId, Execution execution) {
    if (!repository.inProgress(execution.transaction())) {
      throw new IllegalStateException("파기 결과를 기록할 연결이 끊겼습니다.");
    }
    auditLog.insert(
        operatorId,
        OpsDeletionQueueRepository.PURGED,
        TARGET,
        execution.row().id(),
        PURGED_COUNT + execution.plan().targetCount(),
        execution.now());
  }

  private boolean purgedWithoutRecord(long queueId) {
    return repository.unrecordedPurge(queueId).isPresent();
  }

  public boolean completeRecord(long queueId) {
    Row row = repository.lockIfFree(queueId).orElse(null);
    if (row == null || row.cancelledAt() != null) {
      return false;
    }
    Purge purge = repository.unrecordedPurge(queueId).orElse(null);
    boolean retry = row.executedAt() != null && FAILED.equals(row.result());
    if (purge == null || (!pending(row) && !retry)) {
      return false;
    }
    repository.updateCounts(
        queueId, Long.parseLong(purge.detail().substring(PURGED_COUNT.length())), 0);
    StorageResults results = results(targets.purgedOutcome(row.targetType(), row.targetId()));
    repository.executed(
        queueId,
        purge.operatorId(),
        purge.purgedAt(),
        results,
        retry ? row.retryCount() + 1 : row.retryCount());
    auditLog.insert(
        purge.operatorId(),
        "DELETION_QUEUE_EXECUTED",
        TARGET,
        queueId,
        describe(results) + ", 정기 작업이 빠진 기록을 채움, 파기 시각 " + toDisplayOffset(purge.purgedAt()),
        now());
    return true;
  }

  private static StorageResults results(Outcome outcome) {
    return new StorageResults(
        outcome.storageResult(),
        outcome.searchIndexResult(),
        outcome.fileResult(),
        outcome.temporaryExportResult());
  }

  private static String describe(StorageResults results) {
    return "저장소 "
        + results.storage()
        + ", 색인 "
        + results.searchIndex()
        + ", 파일 "
        + results.file()
        + ", 임시 내보내기 "
        + results.temporaryExport();
  }

  private DeletionQueueExecuteResponse recordExecution(
      long operatorId, Execution execution, Outcome outcome) {
    Row row = execution.row();
    long queueId = row.id();
    Instant now = execution.now();
    StorageResults results = results(outcome);
    int retryCount = execution.retry() ? row.retryCount() + 1 : row.retryCount();
    repository.executed(queueId, operatorId, now, results, retryCount);
    auditLog.insert(operatorId, "DELETION_QUEUE_EXECUTED", TARGET, queueId, describe(results), now);
    return new DeletionQueueExecuteResponse(
        queueId,
        null,
        toDisplayOffset(now),
        results.storage(),
        results.searchIndex(),
        results.file(),
        results.temporaryExport(),
        retryCount,
        null);
  }

  @Transactional
  public DeletionQueueVerifyResponse verify(
      long operatorId, long queueId, DeletionQueueVerifyRequest body, HttpSession session) {
    Row row = repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
    if (row.executedAt() == null || row.result() != null || row.cancelledAt() != null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    if (row.executedByOperatorId() != null && row.executedByOperatorId() == operatorId) {
      throw new BusinessException(ErrorCode.SELF_APPROVAL_FORBIDDEN);
    }
    requireActivePrivacy(operatorId);
    stepUp.require(session);
    if (body.storageResult() == null
        || body.searchIndexResult() == null
        || body.fileResult() == null
        || body.temporaryExportResult() == null) {
      throw new BusinessException(ErrorCode.VERIFICATION_INCOMPLETE);
    }
    StorageResults results =
        new StorageResults(
            body.storageResult(),
            body.searchIndexResult(),
            body.fileResult(),
            body.temporaryExportResult());
    boolean success =
        Stream.of(
                results.storage(), results.searchIndex(), results.file(), results.temporaryExport())
            .allMatch(value -> SUCCESS.equals(value) || EXCLUDED.equals(value));
    if (success && targets.hasPendingFiles(row.targetType(), row.targetId())) {
      throw new BusinessException(ErrorCode.VERIFICATION_INCOMPLETE);
    }
    Instant now = now();
    Instant backup = body.backupExpiresAt() == null ? null : body.backupExpiresAt().toInstant();
    String result = success ? SUCCESS : FAILED;
    String evidence = body.evidence().strip();
    repository.verified(
        queueId, result, results, backup, operatorId, success ? now : null, evidence);
    auditLog.insert(
        operatorId, "DELETION_QUEUE_VERIFIED", TARGET, queueId, result + ", 증빙 " + evidence, now);
    return new DeletionQueueVerifyResponse(
        queueId,
        result,
        results.storage(),
        results.searchIndex(),
        results.file(),
        results.temporaryExport(),
        toDisplayOffset(backup),
        operatorId,
        success ? toDisplayOffset(now) : null);
  }

  @Transactional
  public DeletionQueueCancelResponse cancel(
      long operatorId, long queueId, DeletionQueueCancelRequest body, HttpSession session) {
    Row row = lockAuthorized(operatorId, queueId, session);
    Instant now = now();
    if (!pending(row) || hasPendingHold(row, now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    String reason = body.reason().strip();
    repository.cancel(queueId, operatorId, reason, now);
    auditLog.insert(operatorId, "DELETION_QUEUE_CANCELLED", TARGET, queueId, reason, now);
    return new DeletionQueueCancelResponse(queueId, toDisplayOffset(now), operatorId);
  }

  private Row lockAuthorized(long operatorId, long queueId, HttpSession session) {
    decisions.begin(operatorId, session, OperatorRole.PRIVACY);
    holds.lock();
    Row row = repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
    if (purgedWithoutRecord(queueId)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return row;
  }

  private static boolean pending(Row row) {
    return row.cancelledAt() == null && row.executedAt() == null && row.result() == null;
  }

  private void requireActivePrivacy(long operatorId) {
    if (!accounts.isActiveWithRole(operatorId, OperatorRole.PRIVACY)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private static DeletionQueueItem item(Row row) {
    return new DeletionQueueItem(
        row.id(),
        row.targetType(),
        row.targetId(),
        row.officeId(),
        row.reason(),
        toDisplayOffset(row.scheduledAt()),
        toDisplayOffset(row.executedAt()),
        row.executedByOperatorId(),
        row.targetCount(),
        row.excludedCount(),
        row.result(),
        row.storageResult() == null && pending(row) ? "PENDING" : row.storageResult(),
        row.searchIndexResult() == null && pending(row) ? "PENDING" : row.searchIndexResult(),
        row.fileResult() == null && pending(row) ? "PENDING" : row.fileResult(),
        row.temporaryExportResult() == null && pending(row)
            ? "PENDING"
            : row.temporaryExportResult(),
        toDisplayOffset(row.backupExpiresAt()),
        row.retryCount(),
        row.exclusionReason(),
        legacyHold(row) ? null : row.holdApprovedByOperatorId(),
        row.holdRequestedByOperatorId(),
        row.holdRequestedApproverId(),
        row.holdRequestVersion(),
        legacyHold(row)
            ? "LEGACY_UNVERIFIED"
            : row.holdApprovedByOperatorId() != null
                ? "APPROVED"
                : pending(row) && row.holdRequestVersion() != null ? "PENDING_APPROVAL" : null,
        toDisplayOffset(row.holdExpiresAt()),
        toDisplayOffset(row.exclusionReviewedAt()),
        row.verifiedByOperatorId(),
        toDisplayOffset(row.verifiedAt()),
        row.verificationEvidence(),
        toDisplayOffset(row.cancelledAt()),
        row.cancelledByOperatorId(),
        row.cancelReason(),
        toDisplayOffset(row.createdAt()));
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
