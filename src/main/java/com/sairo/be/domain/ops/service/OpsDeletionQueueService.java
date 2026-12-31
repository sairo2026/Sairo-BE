package com.sairo.be.domain.ops.service;

import static com.sairo.be.domain.legal.service.DeletionTargetService.RESULT_PENDING;
import static com.sairo.be.global.support.TimeRules.toDisplayOffset;

import com.sairo.be.domain.legal.service.DeletionHoldService;
import com.sairo.be.domain.legal.service.DeletionTargetService;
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
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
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
  private static final StorageResults NOTHING_PURGED =
      new StorageResults(FAILED, SUCCESS, SUCCESS, SUCCESS);
  private static final String LOCK_TIMEOUT = "55P03";
  private static final Duration RETRY_PAUSE = Duration.ofMillis(200);

  private final OpsDeletionQueueRepository repository;
  private final DeletionTargetService targets;
  private final OperatorAccountRepository accounts;
  private final OpsAuditLogRepository auditLog;
  private final OperatorStepUpState stepUp;
  private final OperatorDecisionGuard decisions;
  private final DeletionHoldService holds;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final Duration followUpLockWait;
  private final Duration followUpLimit;

  private record Execution(Row row, Plan plan, long operatorId, Instant now, int retryCount) {

    boolean recordedIn(Row current) {
      return now.equals(current.executedAt())
          && Objects.equals(current.executedByOperatorId(), operatorId)
          && current.retryCount() == retryCount;
    }

    boolean untouched(Row current) {
      return Objects.equals(row.executedAt(), current.executedAt())
          && Objects.equals(row.executedByOperatorId(), current.executedByOperatorId())
          && Objects.equals(row.result(), current.result())
          && Objects.equals(row.cancelledAt(), current.cancelledAt())
          && Objects.equals(row.holdRequestVersion(), current.holdRequestVersion())
          && row.retryCount() == current.retryCount();
    }
  }

  public OpsDeletionQueueService(
      OpsDeletionQueueRepository repository,
      DeletionTargetService targets,
      OperatorAccountRepository accounts,
      OpsAuditLogRepository auditLog,
      OperatorStepUpState stepUp,
      OperatorDecisionGuard decisions,
      DeletionHoldService holds,
      TransactionTemplate transaction,
      Clock clock,
      @Value("${sairo.ops.deletion.follow-up-lock-wait:30s}") Duration followUpLockWait,
      @Value("${sairo.ops.deletion.follow-up-limit:10m}") Duration followUpLimit) {
    this.repository = repository;
    this.targets = targets;
    this.accounts = accounts;
    this.auditLog = auditLog;
    this.stepUp = stepUp;
    this.decisions = decisions;
    this.holds = holds;
    this.transaction = transaction;
    this.clock = clock;
    this.followUpLockWait = followUpLockWait;
    this.followUpLimit = followUpLimit;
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
            .map(row -> item(row, null))
            .toList();
    return PageResponse.of(items, page.page(), page.size(), repository.count(filter));
  }

  @Transactional(readOnly = true)
  public DeletionQueueItem get(long queueId) {
    Row row = repository.find(queueId).orElseThrow(OpsDeletionQueueService::notFound);
    boolean unfinished =
        row.executedAt() != null
            && row.cancelledAt() == null
            && (row.result() == null || FAILED.equals(row.result()));
    if (!unfinished) {
      return item(row, List.of());
    }
    Instant now = now();
    return item(
        row, holdReasons(row, targets.plan(row.targetType(), row.targetId(), now), now).toList());
  }

  private Stream<String> holdReasons(Row row, Plan plan, Instant now) {
    return Stream.concat(
        plan.holdReasons().stream(),
        holds
            .activeHolds(row.targetType(), row.targetId(), officeScope(row), row.id(), now)
            .stream()
            .map(
                hold ->
                    "파기 건 "
                        + hold.queueId()
                        + "번의 보류("
                        + toDisplayOffset(hold.expiresAt()).toLocalDate()
                        + "까지): "
                        + hold.reason()));
  }

  @Transactional
  public DeletionQueuePreviewResponse preview(long operatorId, long queueId) {
    Row row = repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
    Instant now = now();
    Plan plan = targets.plan(row.targetType(), row.targetId(), now);
    long targetCount = row.result() == null ? plan.targetCount() : row.targetCount();
    long excludedCount = EXCLUDED.equals(row.result()) ? row.excludedCount() : 0;
    if (pending(row)) {
      repository.updateCounts(queueId, targetCount, excludedCount);
    }
    auditLog.insert(operatorId, "DELETION_QUEUE_PREVIEWED", TARGET, queueId, null, now);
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
                holdReasons(row, plan, now),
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
    AtomicReference<Execution> started = new AtomicReference<>();
    AtomicReference<Row> attempted = new AtomicReference<>();
    Row purged;
    try {
      purged =
          LockedChange.execute(
              transaction,
              "DELETION_QUEUE_LOCK_DISCONNECTED",
              () -> lockExecutable(operatorId, queueId, session),
              execution -> {
                started.set(execution);
                attempted.set(purge(execution));
                return attempted.get();
              });
    } catch (RuntimeException e) {
      if (started.get() == null) {
        throw e;
      }
      purged = settle(started.get(), attempted.get(), e);
    }
    return response(filesPending(purged) ? deleteFiles(started.get(), purged) : purged);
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
        || now.isBefore(row.scheduledAt())) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Plan plan = targets.plan(row.targetType(), row.targetId(), now);
    if (!plan.supported() || held(row, plan, now)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    confirmAuthority.run();
    return new Execution(
        row, plan, operatorId, now, retry ? row.retryCount() + 1 : row.retryCount());
  }

  private boolean held(Row row, Plan plan, Instant now) {
    return holds.hasActiveHold(row.targetType(), row.targetId(), officeScope(row), 0L, now)
        || !plan.holdReasons().isEmpty();
  }

  private Row purge(Execution execution) {
    Row row = execution.row();
    repository.updateCounts(row.id(), execution.plan().targetCount(), 0);
    return record(
        execution, results(targets.purge(row.targetType(), row.targetId(), execution.plan())));
  }

  private Row record(Execution execution, StorageResults results) {
    long queueId = execution.row().id();
    repository.executed(
        queueId, execution.operatorId(), execution.now(), results, execution.retryCount());
    auditLog.insert(
        execution.operatorId(),
        "DELETION_QUEUE_EXECUTED",
        TARGET,
        queueId,
        describe(results),
        execution.now());
    return repository.find(queueId).orElseThrow(OpsDeletionQueueService::notFound);
  }

  private Row settle(Execution execution, Row attempted, RuntimeException failure) {
    long queueId = execution.row().id();
    log.warn(
        "DELETION_QUEUE_PURGE_FAILED traceId={} queueId={} error={} sqlState={}",
        TraceIds.currentOrNew(),
        queueId,
        failure.getClass().getSimpleName(),
        LogMasking.sqlState(failure));
    Row current;
    try {
      current = recordOutcome(execution, attempted);
    } catch (RuntimeException e) {
      log.error(
          "DELETION_QUEUE_RESULT_UNKNOWN traceId={} queueId={} sqlState={}",
          TraceIds.currentOrNew(),
          queueId,
          LogMasking.sqlState(e));
      failure.addSuppressed(e);
      throw failure;
    }
    if (current == null) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return current;
  }

  private Row recordOutcome(Execution execution, Row attempted) {
    long queueId = execution.row().id();
    try {
      return afterPurge(queueId, () -> outcome(execution, attempted, lockWithHolds(queueId)));
    } catch (RuntimeException e) {
      if (!lockTimedOut(e)) {
        throw e;
      }
      return afterPurge(queueId, () -> outcome(execution, attempted, lockRow(queueId)));
    }
  }

  private Row outcome(Execution execution, Row attempted, Row current) {
    if (execution.untouched(current)) {
      return record(execution, NOTHING_PURGED);
    }
    if (execution.recordedIn(current)) {
      return current;
    }
    return attempted != null
            && auditLog.recorded(
                execution.operatorId(),
                "DELETION_QUEUE_EXECUTED",
                TARGET,
                current.id(),
                execution.now())
        ? attempted
        : null;
  }

  private Row deleteFiles(Execution execution, Row purged) {
    long queueId = purged.id();
    try {
      return afterPurge(
          queueId,
          () -> {
            Row row = lockWithHolds(queueId);
            Instant now = now();
            if (!execution.recordedIn(row)) {
              return purged;
            }
            if (row.result() != null
                || held(row, targets.plan(row.targetType(), row.targetId(), now), now)) {
              return row;
            }
            StorageResults results = results(targets.deleteFiles(row.targetType(), row.targetId()));
            repository.filesDeleted(queueId, results.file(), results.temporaryExport());
            auditLog.insert(
                execution.operatorId(),
                "DELETION_QUEUE_FILES_DELETED",
                TARGET,
                queueId,
                describe(results),
                now);
            return repository.find(queueId).orElseThrow(OpsDeletionQueueService::notFound);
          });
    } catch (RuntimeException e) {
      log.warn(
          "DELETION_QUEUE_FILES_NOT_RECORDED traceId={} queueId={} error={} sqlState={}",
          TraceIds.currentOrNew(),
          queueId,
          e.getClass().getSimpleName(),
          LogMasking.sqlState(e));
      return purged;
    }
  }

  private Row afterPurge(long queueId, Supplier<Row> work) {
    long started = System.nanoTime();
    while (true) {
      try {
        return transaction.execute(
            status -> {
              repository.limitLockWait(followUpLockWait);
              return work.get();
            });
      } catch (RuntimeException e) {
        boolean retryable = lockTimedOut(e) || e instanceof CannotCreateTransactionException;
        if (!retryable || System.nanoTime() - started >= followUpLimit.toNanos()) {
          throw e;
        }
        log.warn(
            "DELETION_QUEUE_FOLLOW_UP_RETRIED traceId={} queueId={} sqlState={}",
            TraceIds.currentOrNew(),
            queueId,
            LogMasking.sqlState(e));
        pause(e);
      }
    }
  }

  private static void pause(RuntimeException failure) {
    try {
      Thread.sleep(RETRY_PAUSE);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw failure;
    }
  }

  private static boolean lockTimedOut(RuntimeException failure) {
    return LOCK_TIMEOUT.equals(LogMasking.sqlState(failure));
  }

  private Row lockWithHolds(long queueId) {
    holds.lock();
    return lockRow(queueId);
  }

  private Row lockRow(long queueId) {
    return repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
  }

  private static boolean filesPending(Row row) {
    return RESULT_PENDING.equals(row.fileResult())
        || RESULT_PENDING.equals(row.temporaryExportResult());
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

  private static DeletionQueueExecuteResponse response(Row row) {
    return new DeletionQueueExecuteResponse(
        row.id(),
        row.result(),
        toDisplayOffset(row.executedAt()),
        row.storageResult(),
        row.searchIndexResult(),
        row.fileResult(),
        row.temporaryExportResult(),
        row.retryCount(),
        toDisplayOffset(row.verifiedAt()));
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
    if (hidesFailure(row.storageResult(), results.storage())
        || hidesFailure(row.searchIndexResult(), results.searchIndex())
        || hidesFailure(row.fileResult(), results.file())
        || hidesFailure(row.temporaryExportResult(), results.temporaryExport())) {
      throw new BusinessException(ErrorCode.VERIFICATION_INCOMPLETE);
    }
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

  private static boolean hidesFailure(String executed, String verified) {
    return FAILED.equals(executed) && !FAILED.equals(verified);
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
    return repository.lock(queueId).orElseThrow(OpsDeletionQueueService::notFound);
  }

  private static boolean pending(Row row) {
    return row.cancelledAt() == null && row.executedAt() == null && row.result() == null;
  }

  private void requireActivePrivacy(long operatorId) {
    if (!accounts.isActiveWithRole(operatorId, OperatorRole.PRIVACY)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private static DeletionQueueItem item(Row row, List<String> holdReasons) {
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
        toDisplayOffset(row.createdAt()),
        holdReasons);
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }

  private Instant now() {
    return clock.instant().truncatedTo(ChronoUnit.MICROS);
  }
}
