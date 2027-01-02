package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.migration.dto.response.ImportExecuteResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportBatchMapper;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import java.time.Clock;
import java.time.Instant;
import java.util.function.Consumer;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ImportExecutionService {

  private final ImportGuard guard;
  private final ImportMonthlyPolicy monthlyPolicy;
  private final ImportBatchRepository batchRepository;
  private final ImportRowResultRepository rowResultRepository;
  private final ImportTechnicalProtection technicalProtection;
  private final ImportRunDispatcher dispatcher;
  private final ImportRunTransactions transactions;
  private final Clock clock;
  private final AdvisoryLock advisoryLock;

  private final OfficeConsentRestriction consentRestriction;
  private final ImportFileReader fileReader;

  public ImportExecutionService(
      ImportGuard guard,
      ImportMonthlyPolicy monthlyPolicy,
      ImportBatchRepository batchRepository,
      ImportRowResultRepository rowResultRepository,
      ImportTechnicalProtection technicalProtection,
      ImportRunDispatcher dispatcher,
      ImportRunTransactions transactions,
      Clock clock,
      AdvisoryLock advisoryLock,
      OfficeConsentRestriction consentRestriction,
      ImportFileReader fileReader) {
    this.fileReader = fileReader;
    this.consentRestriction = consentRestriction;
    this.guard = guard;
    this.monthlyPolicy = monthlyPolicy;
    this.batchRepository = batchRepository;
    this.rowResultRepository = rowResultRepository;
    this.technicalProtection = technicalProtection;
    this.dispatcher = dispatcher;
    this.transactions = transactions;
    this.clock = clock;
    this.advisoryLock = advisoryLock;
  }

  @Transactional
  public ImportExecuteResponse execute(
      StaffPrincipal principal, Long batchId, Long expectedVersion) {
    return execute(principal, batchId, expectedVersion, null);
  }

  @Transactional
  public ImportExecuteResponse execute(
      StaffPrincipal principal, Long batchId, Long expectedVersion, Long managingMembershipId) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    advisoryLock.lockForTransaction("import-quota:" + principal.officeId());
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    guard.requireNotManagedBySupport(batchId);
    if (batch.getStatus() != ImportBatchStatus.MAPPING
        && batch.getStatus() != ImportBatchStatus.PREVIEW) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    guard.requireFileAvailable(batch);
    guard.requireVersionIfPresent(batch, expectedVersion);
    guard.requireTypeAllowed(principal, batch.getTargetType());
    technicalProtection.requireExecutionSlot(principal.officeId());
    monthlyPolicy.requireAvailable(principal.officeId(), batchId);
    fileReader.requireNoSensitiveMapping(fileReader.latestMapping(batch));
    if (managingMembershipId != null
        && (managingMembershipId <= 0 || batch.getTargetType() == ImportTargetType.CUSTOMER)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    if (managingMembershipId != null) {
      batch.assignTo(managingMembershipId);
    } else {
      batch.assignTo(principal.role() == StaffRole.DEPUTY ? null : principal.membershipId());
    }
    batch.startExecution(principal.membershipId(), managingMembershipId, null, clock.instant());
    ImportBatch saved = batchRepository.saveAndFlush(batch);
    Instant generation = batchRepository.findUpdatedAtById(batchId);
    dispatcher.dispatch(batchId, principal, false, null, generation, managingMembershipId);
    return ImportBatchMapper.toExecute(saved);
  }

  @Transactional
  public ImportExecuteResponse retryFailed(
      StaffPrincipal principal, Long batchId, Long expectedVersion) {
    return retryFailed(principal, batchId, expectedVersion, null);
  }

  @Transactional
  public ImportExecuteResponse retryFailed(
      StaffPrincipal principal, Long batchId, Long expectedVersion, Long managingMembershipId) {
    return retry(
        principal,
        batchId,
        managingMembershipId,
        batch -> guard.requireVersionIfPresent(batch, expectedVersion));
  }

  @Transactional
  public ImportExecuteResponse retryConfirmed(
      StaffPrincipal principal, Long batchId, long version, Long managingMembershipId) {
    return retry(
        principal, batchId, managingMembershipId, batch -> guard.requireVersion(batch, version));
  }

  private ImportExecuteResponse retry(
      StaffPrincipal principal,
      Long batchId,
      Long managingMembershipId,
      Consumer<ImportBatch> versionCheck) {
    consentRestriction.requireWriteAllowed(principal.officeId(), CUSTOMER_DATA_SAVE);
    advisoryLock.lockForTransaction("import-quota:" + principal.officeId());
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    guard.requireNotManagedBySupport(batchId);
    if (batch.getStatus() != ImportBatchStatus.COMPLETED
        && batch.getStatus() != ImportBatchStatus.FAILED) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    guard.requireFileAvailable(batch);
    versionCheck.accept(batch);
    long finished =
        rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SUCCEEDED)
            + rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED);
    long total = batch.getRowCount() == null ? 0 : batch.getRowCount();
    if (total - finished <= 0) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    guard.requireTypeAllowed(principal, batch.getTargetType());
    technicalProtection.requireExecutionSlot(principal.officeId());
    monthlyPolicy.requireAvailable(principal.officeId(), batchId);
    if (managingMembershipId != null
        && (managingMembershipId <= 0 || batch.getTargetType() == ImportTargetType.CUSTOMER)) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    Long assignee = managingMembershipId;
    if (assignee != null) {
      batch.assignTo(assignee);
    } else if (batch.getAssigneeMembershipId() != null
        && batchRepository.canBeAssigned(principal.officeId(), batch.getAssigneeMembershipId())) {
      assignee = batch.getAssigneeMembershipId();
    }
    batch.startExecution(principal.membershipId(), assignee, null, clock.instant());
    ImportBatch saved = batchRepository.saveAndFlush(batch);
    Instant generation = batchRepository.findUpdatedAtById(batchId);
    dispatcher.dispatch(batchId, principal, true, null, generation, assignee);
    return ImportBatchMapper.toExecute(saved);
  }

  @Transactional
  public ImportExecuteResponse stop(StaffPrincipal principal, Long batchId, Long expectedVersion) {
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    guard.requireNotManagedBySupport(batchId);
    if (batch.getStatus() != ImportBatchStatus.EXECUTING) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    guard.requireVersionIfPresent(batch, expectedVersion);
    transactions.fail(batch, ImportRunTransactions.STOPPED);
    return ImportBatchMapper.toExecute(batch);
  }
}
