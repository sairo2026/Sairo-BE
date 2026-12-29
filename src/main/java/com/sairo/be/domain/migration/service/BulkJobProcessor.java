package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.BulkItemResult;
import com.sairo.be.domain.migration.entity.BulkJobKind;
import com.sairo.be.domain.migration.entity.BulkJobStatus;
import com.sairo.be.domain.migration.repository.BulkJobRepository;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Item;
import com.sairo.be.domain.migration.repository.BulkJobRepository.Job;
import com.sairo.be.domain.property.service.PropertyCommandService;
import com.sairo.be.domain.property.service.PropertyLifecycleService;
import com.sairo.be.domain.task.service.WorkAssignmentService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.NotificationPublisher;
import com.sairo.be.global.port.NotificationPublisher.Notice;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.LogMasking;
import com.sairo.be.global.support.OfficeMembershipLock;
import java.time.Clock;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Component
public class BulkJobProcessor {

  static final String PERMISSION_REVOKED = "PERMISSION_REVOKED";
  static final String INTERNAL_ERROR = "INTERNAL_ERROR";

  private static final class Stopped extends RuntimeException {
    private final String reason;

    private Stopped(String reason) {
      super(reason, null, false, false);
      this.reason = reason;
    }
  }

  private record Outcome(BulkItemResult result, String reason) {}

  private final BulkJobRepository repository;
  private final ImportPermissions permissions;
  private final PropertyCommandService properties;
  private final PropertyLifecycleService lifecycle;
  private final WorkAssignmentService assignments;
  private final OfficeMembershipLock officeLock;
  private final OfficeWriteRestriction writeRestriction;
  private final OfficeConsentRestriction consent;
  private final NotificationPublisher notifications;
  private final TransactionTemplate transactions;
  private final Clock clock;

  public BulkJobProcessor(
      BulkJobRepository repository,
      ImportPermissions permissions,
      PropertyCommandService properties,
      PropertyLifecycleService lifecycle,
      WorkAssignmentService assignments,
      OfficeMembershipLock officeLock,
      OfficeWriteRestriction writeRestriction,
      OfficeConsentRestriction consent,
      NotificationPublisher notifications,
      PlatformTransactionManager manager,
      Clock clock) {
    this.repository = repository;
    this.permissions = permissions;
    this.properties = properties;
    this.lifecycle = lifecycle;
    this.assignments = assignments;
    this.officeLock = officeLock;
    this.writeRestriction = writeRestriction;
    this.consent = consent;
    this.notifications = notifications;
    this.transactions = new TransactionTemplate(manager);
    this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
  }

  boolean processItem(Job job, StaffPrincipal actor, int token, Item item) {
    try {
      return owned(
          job,
          token,
          () -> {
            requireStillAllowed(job, actor);
            Outcome outcome = perform(job, actor, item);
            repository.record(
                job.id(), item.itemNo(), outcome.result(), outcome.reason(), clock.instant());
          });
    } catch (Stopped stopped) {
      fail(job, token, stopped.reason);
      return false;
    } catch (BusinessException exception) {
      return recordFailure(job, token, item, reason(job.kind(), exception.getErrorCode()));
    } catch (DataAccessException exception) {
      log.warn(
          "일괄 작업 항목 저장에 실패했습니다. jobId={} failureType={} sqlState={}",
          job.id(),
          exception.getClass().getSimpleName(),
          LogMasking.sqlState(exception));
      return recordFailure(job, token, item, "TEMPORARY_ERROR");
    }
  }

  void complete(Job job, int token) {
    owned(job, token, () -> close(job.id(), BulkJobStatus.COMPLETED, null));
  }

  void fail(Job job, int token, String reason) {
    owned(job, token, () -> close(job.id(), BulkJobStatus.FAILED, reason));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void cancel(long jobId) {
    Job job =
        repository
            .lock(jobId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (job.status() == BulkJobStatus.CANCELLED) {
      return;
    }
    if (!job.status().active()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    close(jobId, BulkJobStatus.CANCELLED, null);
  }

  private boolean recordFailure(Job job, int token, Item item, String reason) {
    return owned(
        job,
        token,
        () ->
            repository.record(
                job.id(), item.itemNo(), BulkItemResult.FAILED, reason, clock.instant()));
  }

  private boolean owned(Job job, int token, Runnable action) {
    return Boolean.TRUE.equals(
        transactions.execute(
            tx -> {
              officeLock.lockShared(job.officeId());
              Optional<Job> current = repository.lock(job.id());
              if (current.isEmpty()
                  || current.get().status() != BulkJobStatus.RUNNING
                  || current.get().runToken() != token) {
                return false;
              }
              action.run();
              return true;
            }));
  }

  private void requireStillAllowed(Job job, StaffPrincipal actor) {
    try {
      if (job.sourceBatchId() != null) {
        permissions.require(actor, job.sourceBatchId());
      }
      if (job.sourceBatchId() == null || job.kind() != BulkJobKind.PROPERTY_ACTIVATE) {
        permissions.requireAgentOrOwner(actor);
      }
    } catch (BusinessException exception) {
      throw new Stopped(PERMISSION_REVOKED);
    }
    if (writeRestriction.businessDataWriteBlocked(job.officeId())) {
      throw new Stopped(ErrorCode.OFFICE_WRITE_RESTRICTED.name());
    }
    if (consent.customerDataWriteBlocked(job.officeId())) {
      throw new Stopped(ErrorCode.SUBPROCESSING_CONSENT_REQUIRED.name());
    }
  }

  private Outcome perform(Job job, StaffPrincipal actor, Item item) {
    return switch (job.kind()) {
      case PROPERTY_ACTIVATE -> {
        String status =
            properties
                .activateInBulk(
                    actor, item.targetId(), item.targetVersion(), job.managingMembershipId())
                .status();
        yield switch (status) {
          case "ACTIVATED" -> new Outcome(BulkItemResult.SUCCEEDED, null);
          case "ALREADY_ACTIVE" -> new Outcome(BulkItemResult.UNCHANGED, status);
          default -> new Outcome(BulkItemResult.FAILED, status);
        };
      }
      case PROPERTY_ASSIGN, CUSTOMER_ASSIGN ->
          changed(
              assignments.assignInBulk(
                  actor,
                  job.kind().targetType(),
                  item.targetId(),
                  item.targetVersion(),
                  job.managingMembershipId(),
                  job.onlyUnassigned()),
              "ALREADY_ASSIGNED");
      case PROPERTY_CATEGORY ->
          changed(
              lifecycle.changeCategoryInBulk(
                  actor, item.targetId(), item.targetVersion(), job.categoryId()),
              "ALREADY_IN_CATEGORY");
    };
  }

  private static Outcome changed(boolean changed, String unchangedReason) {
    return changed
        ? new Outcome(BulkItemResult.SUCCEEDED, null)
        : new Outcome(BulkItemResult.UNCHANGED, unchangedReason);
  }

  private static String reason(BulkJobKind kind, ErrorCode code) {
    return switch (code) {
      case RESOURCE_NOT_FOUND,
          VERSION_CONFLICT,
          PROPERTY_ARCHIVED,
          CUSTOMER_ARCHIVED,
          INVALID_TRANSITION ->
          code.name();
      default -> kind.assigns() ? "MANAGER_UNAVAILABLE" : ErrorCode.INVALID_REQUEST.name();
    };
  }

  private void close(long jobId, BulkJobStatus status, String reason) {
    repository.close(jobId, status, reason, clock.instant());
    Job job = repository.lock(jobId).orElseThrow();
    Long manager = job.managingMembershipId();
    int fresh = job.succeeded() - job.announced();
    if (manager == null || manager == job.runByMembershipId() || fresh <= 0) {
      return;
    }
    repository.markAnnounced(jobId, job.succeeded());
    String message =
        switch (job.kind()) {
          case CUSTOMER_ASSIGN -> "고객 " + fresh + "명의 담당자로 지정되었습니다.";
          case PROPERTY_ASSIGN -> "매물 " + fresh + "건의 담당자로 지정되었습니다.";
          default -> "담당자가 비어 있던 매물의 담당자로 지정되었습니다. 매물 " + fresh + "건이 활성화되었습니다.";
        };
    notifications.publishToMembership(
        manager, new Notice(job.officeId(), null, "ASSIGNEE_CHANGED", message, "NONE", null));
  }
}
