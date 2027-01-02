package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportSessionRepository;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Next;
import com.sairo.be.domain.migration.repository.ImportSessionRepository.Session;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.LogMasking;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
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
  private static final int OFFICE_LIMIT = 10;

  private static final class CannotStart extends RuntimeException {
    private final long batchId;
    private final ErrorCode code;

    private final Session session;

    private CannotStart(Session session, long batchId, ErrorCode code) {
      super(null, null, false, false);
      this.session = session;
      this.batchId = batchId;
      this.code = code;
    }
  }

  private final ImportSessionRepository sessions;
  private final ImportSupportJdbcRepository members;
  private final ImportExecutionService executionService;
  private final ImportWriteGate gate;
  private final StaffWorkRuntime runtime;
  private final TransactionTemplate transaction;
  private final Clock clock;
  private final StaffWorkQueue queue;

  public ImportSessionRunner(
      ImportSessionRepository sessions,
      ImportSupportJdbcRepository members,
      ImportExecutionService executionService,
      ImportWriteGate gate,
      StaffWorkRuntime runtime,
      PlatformTransactionManager transactionManager,
      Clock clock,
      ImportJobExecutor importExecutor) {
    this.queue = new StaffWorkQueue("import-session", importExecutor);
    this.sessions = sessions;
    this.members = members;
    this.executionService = executionService;
    this.gate = gate;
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
    sessions.runningInOfficeOf(event.batchId(), OFFICE_LIMIT).forEach(this::dispatch);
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
    try {
      transaction.executeWithoutResult(status -> startNext(sessionId));
    } catch (CannotStart blocked) {
      if (blocked.code != ErrorCode.RATE_LIMITED) {
        transaction.executeWithoutResult(
            status ->
                sessions.stop(
                    blocked.session, reason(blocked.code), blocked.batchId, clock.instant()));
      }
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
      boolean finished = session.runFiles() > 0 && session.runPosition() >= session.runFiles();
      sessions.stop(session, finished ? null : CANNOT_START, null, clock.instant());
      return;
    }
    long batchId = next.get().batchId();
    long version = next.get().version();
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
      throw new CannotStart(session, batchId, exception.getErrorCode());
    }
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
