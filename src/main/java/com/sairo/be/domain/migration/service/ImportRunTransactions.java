package com.sairo.be.domain.migration.service;

import static com.sairo.be.global.port.OfficeConsentRestriction.CUSTOMER_DATA_SAVE;

import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportRecordLink;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportRowResult;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.OfficeConsentRestriction;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class ImportRunTransactions {

  static final int CUSTOMER_GROUP_SIZE = 8;

  record CustomerRow(int number, NormalizedRow normalized) {}

  // 신규 고객만 작은 단위로 처리한다. 배치와 소속 잠금이 끝날 때까지 세대 교체와 권한 회수가 직렬화된다.
  // 개별 고객의 입력 검증, 동의 검사와 생성 이력은 일반 반입 서비스에서 그대로 수행한다.
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean writeNewCustomers(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      List<CustomerRow> rows,
      Instant generation) {
    if (batch.getTargetType() != ImportTargetType.CUSTOMER
        || !batch.getOfficeId().equals(principal.officeId())
        || rows.size() != CUSTOMER_GROUP_SIZE) {
      throw new BusinessException(ErrorCode.INVALID_REQUEST);
    }
    requireOwnedExecution(batch.getId(), generation);
    permissions.require(principal, batch.getId());
    checkWriteAccess(batch);
    List<String> ids = rows.stream().map(r -> r.normalized().sourceId()).toList();
    if (!linkRepository
        .findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            batch.getOfficeId(), sourceSystem, ImportTargetType.CUSTOMER, ids)
        .isEmpty()) {
      return false;
    }
    for (CustomerRow row : rows) {
      long target = create(principal, ImportTargetType.CUSTOMER, row.normalized(), null);
      linkRepository.save(
          ImportRecordLink.of(
              batch.getId(),
              batch.getOfficeId(),
              sourceSystem,
              ImportTargetType.CUSTOMER,
              row.normalized().sourceId(),
              target));
      saveResult(batch, row.number(), ImportRowOutcome.SUCCEEDED, null, null, null, false);
    }
    checkWriteAccess(batch);
    return true;
  }

  public enum RowDisposition {
    CREATED,
    LINKED
  }

  private final ImportPermissions permissions;
  private final ImportBatchRepository batchRepository;
  private final ImportRecordLinkRepository linkRepository;
  private final ImportRowResultRepository rowResultRepository;
  private final CustomerImportService customerImportService;
  private final PropertyImportService propertyImportService;
  private final ImportRecordBodyBuilder bodyBuilder;
  private final Clock clock;
  private final OfficeConsentRestriction consentRestriction;
  private final OfficeWriteRestriction writeRestriction;

  public ImportRunTransactions(
      ImportPermissions permissions,
      ImportBatchRepository batchRepository,
      ImportRecordLinkRepository linkRepository,
      ImportRowResultRepository rowResultRepository,
      CustomerImportService customerImportService,
      PropertyImportService propertyImportService,
      ImportRecordBodyBuilder bodyBuilder,
      Clock clock,
      OfficeConsentRestriction consentRestriction,
      OfficeWriteRestriction writeRestriction) {
    this.permissions = permissions;
    this.batchRepository = batchRepository;
    this.linkRepository = linkRepository;
    this.rowResultRepository = rowResultRepository;
    this.customerImportService = customerImportService;
    this.propertyImportService = propertyImportService;
    this.bodyBuilder = bodyBuilder;
    this.clock = clock;
    this.consentRestriction = consentRestriction;
    this.writeRestriction = writeRestriction;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public RowDisposition writeRow(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      NormalizedRow normalized,
      int rowNumber,
      boolean resultRecorded,
      Long managingMembershipId,
      Instant generation) {
    requireOwnedExecution(batch.getId(), generation);
    permissions.require(principal, batch.getId());
    checkWriteAccess(batch);
    ImportTargetType type = batch.getTargetType();
    String sourceId = normalized.sourceId();
    Optional<ImportRecordLink> existing =
        linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(
            batch.getOfficeId(), sourceSystem, type, sourceId);
    if (existing.isPresent()) {
      saveResult(
          batch,
          rowNumber,
          ImportRowOutcome.SKIPPED,
          null,
          ImportSkipReason.ALREADY_IMPORTED,
          existing.get().getTargetEntityId(),
          resultRecorded);
      return RowDisposition.LINKED;
    }
    long targetId = create(principal, type, normalized, managingMembershipId);
    linkRepository.save(
        ImportRecordLink.of(
            batch.getId(), batch.getOfficeId(), sourceSystem, type, sourceId, targetId));
    saveResult(batch, rowNumber, ImportRowOutcome.SUCCEEDED, null, null, null, resultRecorded);
    return RowDisposition.CREATED;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordSkipped(
      StaffPrincipal principal,
      ImportBatch batch,
      int rowNumber,
      ImportSkipReason reason,
      Long matchedEntityId,
      boolean resultRecorded,
      Instant generation) {
    requireOwnedExecution(batch.getId(), generation);
    permissions.require(principal, batch.getId());
    saveResult(
        batch, rowNumber, ImportRowOutcome.SKIPPED, null, reason, matchedEntityId, resultRecorded);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordFailure(
      StaffPrincipal principal,
      ImportBatch batch,
      int rowNumber,
      String reason,
      boolean resultRecorded,
      Instant generation) {
    requireOwnedExecution(batch.getId(), generation);
    permissions.require(principal, batch.getId());
    saveResult(batch, rowNumber, ImportRowOutcome.FAILED, reason, null, null, resultRecorded);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void finish(long batchId, Instant generation) {
    ImportBatch batch = lock(batchId);
    if (!ownsExecution(batch, generation)) {
      return;
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    batch.finishExecution(
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SUCCEEDED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.FAILED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED),
        now,
        linkRepository.existsByBatchId(batchId));
    batchRepository.saveAndFlush(batch);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markFailed(long batchId, Instant generation) {
    ImportBatch batch = lock(batchId);
    if (!ownsExecution(batch, generation)) {
      return;
    }
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    batch.failExecution(
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SUCCEEDED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.FAILED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED),
        now,
        linkRepository.existsByBatchId(batchId));
    batchRepository.saveAndFlush(batch);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean markFailedIfStale(long batchId, java.time.Duration staleAfter) {
    ImportBatch batch = lock(batchId);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Instant since = now.minus(staleAfter);
    if (batch.getStatus() != com.sairo.be.domain.migration.entity.ImportBatchStatus.EXECUTING
        || !batch.getUpdatedAt().isBefore(since)
        || rowResultRepository.existsUpdatedSince(batchId, since)) {
      return false;
    }
    batch.failExecution(
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SUCCEEDED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.FAILED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED),
        now,
        linkRepository.existsByBatchId(batchId));
    batchRepository.saveAndFlush(batch);
    return true;
  }

  public static class StaleExecutionException extends RuntimeException {
    public StaleExecutionException() {
      super("IMPORT_EXECUTION_NOT_OWNED");
    }
  }

  private void checkWriteAccess(ImportBatch batch) {
    if (writeRestriction.businessDataWriteBlocked(batch.getOfficeId())) {
      throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
    consentRestriction.requireWriteAllowed(batch.getOfficeId(), CUSTOMER_DATA_SAVE);
  }

  private void requireOwnedExecution(long batchId, Instant generation) {
    if (!ownsExecution(lock(batchId), generation)) {
      throw new StaleExecutionException();
    }
  }

  private boolean ownsExecution(ImportBatch batch, Instant generation) {
    return batch.getStatus() == com.sairo.be.domain.migration.entity.ImportBatchStatus.EXECUTING
        && generation != null
        && generation.equals(batch.getUpdatedAt());
  }

  private ImportBatch lock(long batchId) {
    return batchRepository
        .findForUpdateById(batchId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private long create(
      StaffPrincipal principal,
      ImportTargetType type,
      NormalizedRow normalized,
      Long managingMembershipId) {
    return switch (type) {
      case CUSTOMER -> {
        LocalDate retention =
            TimeRules.displayDate(clock.instant())
                .plusYears(ImportRecordBodyBuilder.RETENTION_YEARS);
        yield customerImportService.create(
            principal, bodyBuilder.customer(principal, normalized.values(), retention));
      }
      case PROPERTY ->
          propertyImportService.create(
              principal, bodyBuilder.property(normalized.values(), managingMembershipId));
      case CONTRACT -> throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    };
  }

  private void saveResult(
      ImportBatch batch,
      int rowNumber,
      ImportRowOutcome outcome,
      String reason,
      ImportSkipReason skipReason,
      Long matchedEntityId,
      boolean resultRecorded) {
    ImportRowResult row =
        resultRecorded
            ? rowResultRepository
                .findByBatchIdAndSourceRowNumber(batch.getId(), rowNumber)
                .orElse(null)
            : null;
    if (row == null) {
      rowResultRepository.save(
          switch (outcome) {
            case SUCCEEDED ->
                ImportRowResult.succeeded(batch.getId(), batch.getOfficeId(), rowNumber);
            case FAILED ->
                ImportRowResult.failed(batch.getId(), batch.getOfficeId(), rowNumber, reason);
            case SKIPPED ->
                ImportRowResult.skipped(
                    batch.getId(), batch.getOfficeId(), rowNumber, skipReason, matchedEntityId);
          });
      return;
    }
    switch (outcome) {
      case SUCCEEDED -> row.markSucceeded();
      case FAILED -> row.markFailed(reason);
      case SKIPPED -> row.markSkipped(skipReason, matchedEntityId);
    }
    rowResultRepository.save(row);
  }
}
