package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Next;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Session;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.SkippedFile;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.StoppedFile;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Component
public class ImportSessionRunner implements DisposableBean {

  static final String PERMISSION_REVOKED = "PERMISSION_REVOKED";
  static final String FILE_DELETED = "FILE_DELETED";
  static final String FILE_CHANGED = "FILE_CHANGED";
  static final String CANNOT_START = "CANNOT_START";
  static final String STOPPED = "STOPPED";
  static final String INTERRUPTED = "INTERRUPTED";
  static final String MANAGED_BY_SUPPORT = "MANAGED_BY_SUPPORT";
  static final String EARLIER_FILES_UNFINISHED = "EARLIER_FILES_UNFINISHED";
  private static final Set<ErrorCode> FILE_ONLY =
      Set.of(
          ErrorCode.VERSION_CONFLICT,
          ErrorCode.INVALID_TRANSITION,
          ErrorCode.INVALID_REQUEST,
          ErrorCode.IMPORT_FILE_DELETED,
          ErrorCode.IMPORT_MANAGED_BY_SUPPORT);
  private static final Map<String, String> FILE_REASONS =
      Map.of(
          ImportRunTransactions.PERMISSION_REVOKED,
          PERMISSION_REVOKED,
          ImportRunTransactions.WRITE_RESTRICTED,
          ErrorCode.OFFICE_WRITE_RESTRICTED.name(),
          ImportRunTransactions.CONSENT_REQUIRED,
          ErrorCode.SUBPROCESSING_CONSENT_REQUIRED.name(),
          ImportRunTransactions.STOPPED,
          STOPPED,
          ImportRunTransactions.INTERRUPTED,
          INTERRUPTED);
  private static final int OFFICE_LIMIT = 10;

  private static final class CannotStart extends RuntimeException {
    private final Next file;
    private final ErrorCode code;

    private final Session session;

    private CannotStart(Session session, Next file, ErrorCode code) {
      super(null, null, false, false);
      this.session = session;
      this.file = file;
      this.code = code;
    }
  }

  private final ImportSessionRepository sessions;
  private final ImportSupportJdbcRepository members;
  private final ImportExecutionService executionService;
  private final ImportWriteGate gate;
  private final ImportSessionPolicy policy;
  private final StaffWorkRuntime runtime;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final StaffWorkQueue queue;

  public ImportSessionRunner(
      ImportSessionRepository sessions,
      ImportSupportJdbcRepository members,
      ImportExecutionService executionService,
      ImportWriteGate gate,
      ImportSessionPolicy policy,
      StaffWorkRuntime runtime,
      PlatformTransactionManager transactionManager,
      Clock clock,
      ImportJobExecutor importExecutor) {
    this.queue = new StaffWorkQueue("import-session", importExecutor);
    this.sessions = sessions;
    this.members = members;
    this.executionService = executionService;
    this.gate = gate;
    this.policy = policy;
    this.runtime = runtime;
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
  }

  @EventListener
  public void onFinished(ImportRunFinishedEvent event) {
    if (!runtime.canRunStaffWork()) {
      return;
    }
    sessions
        .runningInOfficeOf(event.batchId(), OFFICE_LIMIT, policy.waitingSince(clock.instant()))
        .forEach(this::dispatch);
  }

  public void dispatch(long sessionId) {
    queue.submit(
        sessionId,
        () -> {
          advanceAll(List.of(sessionId));
          return false;
        });
  }

  @Override
  public void destroy() {
    queue.shutdown();
  }

  public void advanceAll(List<Long> sessionIds) {
    for (Long sessionId : sessionIds) {
      try {
        advance(sessionId);
      } catch (RuntimeException exception) {
        log.error(
            "가져오기 묶음을 이어 실행하지 못했습니다. sessionId={} failureType={} sqlState={}",
            sessionId,
            exception.getClass().getSimpleName(),
            LogMasking.sqlState(exception));
      }
    }
  }

  public void advance(long sessionId) {
    while (skipped(sessionId)) {
      if (Thread.currentThread().isInterrupted()) {
        return;
      }
    }
  }

  private boolean skipped(long sessionId) {
    try {
      transaction.executeWithoutResult(status -> startNext(sessionId));
      return false;
    } catch (CannotStart blocked) {
      if (blocked.code == ErrorCode.RATE_LIMITED) {
        return false;
      }
      boolean skip = policy.continueEnabled() && FILE_ONLY.contains(blocked.code);
      transaction.executeWithoutResult(
          status -> {
            if (skip) {
              sessions.skip(blocked.session, blocked.file, skipReason(blocked.code));
            } else {
              sessions.stop(
                  blocked.session, reason(blocked.code), blocked.file.batchId(), clock.instant());
            }
          });
      return skip;
    }
  }

  private void startNext(long sessionId) {
    Optional<Session> found = sessions.lockRunning(sessionId);
    if (found.isEmpty() || sessions.hasExecuting(sessionId)) {
      return;
    }
    Session session = found.get();
    Optional<Next> next = sessions.next(sessionId);
    if (next.isEmpty()) {
      finish(session);
      return;
    }
    long batchId = next.get().batchId();
    long version = next.get().version();
    Instant waitingSince = policy.waitingSince(clock.instant());
    if (waitingSince != null
        && next.get().targetType() == ImportTargetType.CONTRACT
        && !sessions.waitingFor(sessionId, 1).isEmpty()) {
      if (session.updatedAt().isBefore(waitingSince)) {
        sessions.stop(session, EARLIER_FILES_UNFINISHED, batchId, clock.instant());
      }
      return;
    }
    Optional<StaffPrincipal> principal =
        members.findMemberPrincipal(session.runMembershipId(), session.officeId());
    if (principal.isEmpty()) {
      sessions.stop(session, PERMISSION_REVOKED, batchId, clock.instant());
      return;
    }
    Long managing =
        next.get().targetType() == ImportTargetType.CUSTOMER
            ? null
            : session.runManagingMembershipId();
    try {
      sessions.advance(session);
      gate.require(principal.get(), batchId);
      if (ImportSessionRepository.RETRY.equals(session.runMode())) {
        executionService.retryConfirmed(principal.get(), batchId, version, managing);
      } else {
        executionService.execute(principal.get(), batchId, version, managing);
      }
    } catch (BusinessException exception) {
      throw new CannotStart(session, next.get(), exception.getErrorCode());
    }
  }

  private void finish(Session session) {
    if (session.runFiles() == 0 || session.runPosition() < session.runFiles()) {
      sessions.stop(session, CANNOT_START, null, clock.instant());
      return;
    }
    Optional<StoppedFile> stopped = sessions.stoppedFile(session.id(), FILE_REASONS.keySet());
    if (stopped.isEmpty() && !session.skippedFiles().isEmpty()) {
      SkippedFile last = session.skippedFiles().getLast();
      sessions.stop(session, last.reason(), last.batchId(), clock.instant());
      return;
    }
    sessions.stop(
        session,
        stopped
            .map(file -> file.last() ? FILE_REASONS.get(file.failureReason()) : INTERRUPTED)
            .orElse(null),
        stopped.map(StoppedFile::batchId).orElse(null),
        clock.instant());
  }

  private static String skipReason(ErrorCode code) {
    return code == ErrorCode.IMPORT_MANAGED_BY_SUPPORT ? MANAGED_BY_SUPPORT : reason(code);
  }

  private static String reason(ErrorCode code) {
    return switch (code) {
      case FORBIDDEN, RESOURCE_NOT_FOUND -> PERMISSION_REVOKED;
      case OFFICE_WRITE_RESTRICTED, SUBPROCESSING_CONSENT_REQUIRED -> code.name();
      case IMPORT_FILE_DELETED -> FILE_DELETED;
      case VERSION_CONFLICT, INVALID_TRANSITION -> FILE_CHANGED;
      default -> CANNOT_START;
    };
  }
}
