package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.legal.service.StoredFileRetentionRepository;
import com.sairo.be.domain.legal.service.StoredFileRetentionRepository.Row;
import com.sairo.be.domain.legal.service.StoredFileRetentionService;
import com.sairo.be.domain.legal.service.StoredFileRetentionService.OriginalCheck;
import com.sairo.be.domain.ops.dto.request.OpsFileRetentionRequests.HoldRequest;
import com.sairo.be.domain.ops.dto.request.OpsFileRetentionRequests.ReleaseRequest;
import com.sairo.be.domain.ops.dto.response.OpsFileRetentionResponses.Item;
import com.sairo.be.domain.ops.dto.response.OpsFileRetentionResponses.Summary;
import com.sairo.be.domain.ops.repository.OpsAuditLogRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.TraceIds;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.security.OperatorStepUpState;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.PageQuery;
import com.sairo.be.global.support.PageResponse;
import com.sairo.be.global.support.TimeRules;
import jakarta.servlet.http.HttpSession;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Service
public class OpsFileRetentionService {

  private static final Logger log = LoggerFactory.getLogger(OpsFileRetentionService.class);
  private static final Set<String> STATES =
      Set.of("PENDING", "OVERDUE", "HELD", "FAILED", "DELETED");
  private static final Set<String> TYPES =
      Set.of(
          StoredFileRetentionRepository.REGISTRATION_EVIDENCE,
          StoredFileRetentionRepository.IMPORT_SOURCE_FILE);

  private final com.sairo.be.domain.legal.service.DeletionHoldService holds;
  private final StoredFileRetentionRepository repository;
  private final StoredFileRetentionService retentionService;
  private final OpsAuditLogRepository auditLogRepository;
  private final OperatorDecisionGuard decisions;
  private final OperatorStepUpState stepUp;
  private final TransactionTemplate transaction;
  private final Clock clock;

  public OpsFileRetentionService(
      com.sairo.be.domain.legal.service.DeletionHoldService holds,
      StoredFileRetentionRepository repository,
      StoredFileRetentionService retentionService,
      OpsAuditLogRepository auditLogRepository,
      OperatorDecisionGuard decisions,
      OperatorStepUpState stepUp,
      TransactionTemplate transaction,
      Clock clock) {
    this.holds = holds;
    this.repository = repository;
    this.retentionService = retentionService;
    this.auditLogRepository = auditLogRepository;
    this.decisions = decisions;
    this.stepUp = stepUp;
    this.transaction = transaction;
    this.clock = clock;
  }

  @Transactional(readOnly = true)
  public Summary summary() {
    var summary = repository.summary(clock.instant());
    return new Summary(
        retentionService.deleteEnabled(),
        summary.pending(),
        summary.overdue(),
        summary.held(),
        summary.deleted(),
        TimeRules.toDisplayOffset(summary.oldestOverdueDueAt()));
  }

  @Transactional(readOnly = true)
  public PageResponse<Item> list(String targetType, String state, PageQuery page) {
    String type = blankToNull(targetType);
    String filter = blankToNull(state);
    if ((type != null && !TYPES.contains(type)) || (filter != null && !STATES.contains(filter))) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    Instant now = clock.instant();
    return PageResponse.of(
        repository.list(type, filter, now, page.size(), (long) page.page() * page.size()).stream()
            .map(OpsFileRetentionService::toItem)
            .toList(),
        page.page(),
        page.size(),
        repository.count(type, filter, now));
  }

  public Item hold(long operatorId, long id, HoldRequest request, HttpSession session) {
    stepUp.require(session);
    long seenVersion = seenVersion(id, request.holdVersion());
    OriginalCheck check = retentionService.checkOriginals(id);
    return changeAfterLock(
        () -> lockUnchanged(operatorId, id, seenVersion, session),
        current -> hold(operatorId, id, request, current, check));
  }

  private Item hold(
      long operatorId, long id, HoldRequest request, Row current, OriginalCheck check) {
    if (check.refusal() != null) {
      throw new BusinessException(check.refusal());
    }
    Instant now = clock.instant();
    if (repository.hold(
            id,
            now.plus(Duration.ofDays(request.days())),
            request.reason().strip(),
            operatorId,
            now,
            check.claim(),
            check.attempts())
        == 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    Item held = find(id);
    auditLogRepository.insert(
        operatorId,
        "FILE_RETENTION_HELD",
        "FILE_RETENTION",
        id,
        holdNumber(held.holdVersion())
            + "; days="
            + request.days()
            + "; "
            + reasonPresence(request.reason())
            + (current.holdReason() == null ? "" : "; 이전 " + holdNumber(current.holdVersion())),
        now);
    return held;
  }

  public Item release(long operatorId, long id, ReleaseRequest request, HttpSession session) {
    stepUp.require(session);
    return changeAfterLock(
        () ->
            lockUnchanged(
                operatorId,
                id,
                seenVersion(id, request == null ? null : request.holdVersion()),
                session),
        current -> release(operatorId, id, request, current));
  }

  private Item release(long operatorId, long id, ReleaseRequest request, Row current) {
    Instant now = clock.instant();
    if (repository.release(id, operatorId, now) == 0) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
    auditLogRepository.insert(
        operatorId,
        "FILE_RETENTION_RELEASED",
        "FILE_RETENTION",
        id,
        holdNumber(current.holdVersion())
            + "; "
            + reasonPresence(request == null ? null : request.reason()),
        now);
    return find(id);
  }

  private static String holdNumber(long version) {
    return "보류 기록=" + (version == 0 ? "없음" : version);
  }

  private static String reasonPresence(String reason) {
    String text = blankToNull(reason);
    return text == null ? "사유 없음" : "사유 있음(" + text.codePointCount(0, text.length()) + "자)";
  }

  private long seenVersion(long id, Long requested) {
    return requested != null ? requested : row(id).holdVersion();
  }

  private Item changeAfterLock(Supplier<Row> lock, Function<Row, Item> change) {
    AtomicReference<String> disconnected = new AtomicReference<>();
    try {
      return transaction.execute(
          status -> {
            Row current;
            try {
              current = lock.get();
            } catch (DataAccessException e) {
              String state = LogMasking.sqlState(e);
              if (state.startsWith("08") || state.startsWith("57P0")) {
                disconnected.set(state);
              }
              throw e;
            }
            return change.apply(current);
          });
    } catch (RuntimeException e) {
      if (disconnected.get() == null) {
        throw e;
      }
      log.warn(
          "FILE_RETENTION_LOCK_DISCONNECTED traceId={} sqlState={}",
          TraceIds.currentOrNew(),
          disconnected.get());
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE);
    }
  }

  private Row lockUnchanged(long operatorId, long id, long seenVersion, HttpSession session) {
    decisions.begin(operatorId, session, OperatorRole.PRIVACY);
    holds.lock();
    repository.lockRow(id);
    Row row = row(id);
    if (seenVersion != row.holdVersion()) {
      throw BusinessException.versionConflict(row.holdVersion());
    }
    if (holds.storedFileDeletionInFlight(id)) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    return row;
  }

  private Row row(long id) {
    return repository
        .find(id)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Item find(long id) {
    return toItem(row(id));
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value.strip();
  }

  private static Item toItem(Row row) {
    return new Item(
        row.id(),
        row.targetType(),
        row.targetId(),
        row.officeId(),
        row.ruleCode(),
        TimeRules.toDisplayOffset(row.anchorAt()),
        TimeRules.toDisplayOffset(row.dueAt()),
        row.status(),
        row.objectCount(),
        row.attemptCount(),
        TimeRules.toDisplayOffset(row.lastAttemptAt()),
        row.lastErrorCode(),
        TimeRules.toDisplayOffset(row.deletedAt()),
        TimeRules.toDisplayOffset(row.holdUntil()),
        row.holdReason(),
        row.holdVersion());
  }
}
