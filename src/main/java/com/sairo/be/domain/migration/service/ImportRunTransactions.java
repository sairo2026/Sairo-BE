package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.contract.entity.PartySide;
import com.sairo.be.domain.contract.service.ContractImportService;
import com.sairo.be.domain.customer.repository.CustomerImportRepository;
import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportRecordLink;
import com.sairo.be.domain.migration.entity.ImportRowOutcome;
import com.sairo.be.domain.migration.entity.ImportRowResult;
import com.sairo.be.domain.migration.entity.ImportSkipReason;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import com.sairo.be.domain.migration.repository.ImportRowResultRepository;
import com.sairo.be.domain.migration.service.NormalizedRow.RowWarning;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.domain.property.service.PropertyImportService.ImportedOffer;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.node.ObjectNode;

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
    officeLock.lockShared(batch.getOfficeId());
    requireWritable(principal, batch);
    List<String> ids = rows.stream().map(r -> r.normalized().sourceId()).toList();
    if (!linkRepository
        .findByOfficeIdAndSourceSystemAndSourceTypeAndSourceIdIn(
            batch.getOfficeId(), sourceSystem, ImportTargetType.CUSTOMER, ids)
        .isEmpty()) {
      return false;
    }
    for (CustomerRow row : rows) {
      managers.requireUnchanged(batch.getOfficeId(), row.normalized());
    }
    if (lockSameCustomer(batch.getOfficeId(), rows.stream().map(CustomerRow::normalized).toList())
        .isPresent()) {
      return false;
    }
    for (CustomerRow row : rows) {
      createAndRecord(principal, batch, sourceSystem, row.normalized(), row.number(), false, null);
    }
    requireWritable(principal, batch);
    return true;
  }

  public enum RowDisposition {
    CREATED,
    LINKED
  }

  static final String INTERRUPTED = "실행 중 오류가 발생해 일부 줄을 처리하지 못했습니다.";
  static final String PERMISSION_REVOKED = "가져오기 권한이 없어 멈췄습니다. 저장한 줄은 그대로 있습니다.";
  static final String WRITE_RESTRICTED = "사무소가 읽기만 가능한 상태라 멈췄습니다. 저장한 줄은 그대로 있습니다.";
  static final String CONSENT_REQUIRED = "필수 동의가 없어 멈췄습니다. 저장한 줄은 그대로 있습니다.";
  static final String STOPPED = "실행을 멈췄습니다. 저장한 줄은 그대로 있습니다.";

  private final ImportPermissions permissions;
  private final ImportBatchRepository batchRepository;
  private final ImportRecordLinkRepository linkRepository;
  private final ImportRowResultRepository rowResultRepository;
  private final CustomerImportService customerImportService;
  private final PropertyImportService propertyImportService;
  private final ContractImportService contractImportService;
  private final ImportRecordBodyBuilder bodyBuilder;
  private final Clock clock;
  private final ImportWriteGate gate;
  private final ImportBatchJdbcRepository batches;
  private final ImportLinkJdbcRepository links;
  private final PropertyManagerLinker managers;
  private final OfficeMembershipLock officeLock;
  private final ContractImportLinker contractLinker;
  private final AdvisoryLock advisoryLock;

  public ImportRunTransactions(
      ImportPermissions permissions,
      ImportBatchRepository batchRepository,
      ImportRecordLinkRepository linkRepository,
      ImportRowResultRepository rowResultRepository,
      CustomerImportService customerImportService,
      PropertyImportService propertyImportService,
      ContractImportService contractImportService,
      ImportRecordBodyBuilder bodyBuilder,
      Clock clock,
      ImportWriteGate gate,
      ImportBatchJdbcRepository batches,
      ImportLinkJdbcRepository links,
      PropertyManagerLinker managers,
      OfficeMembershipLock officeLock,
      ContractImportLinker contractLinker,
      AdvisoryLock advisoryLock) {
    this.permissions = permissions;
    this.batchRepository = batchRepository;
    this.linkRepository = linkRepository;
    this.rowResultRepository = rowResultRepository;
    this.customerImportService = customerImportService;
    this.propertyImportService = propertyImportService;
    this.contractImportService = contractImportService;
    this.bodyBuilder = bodyBuilder;
    this.clock = clock;
    this.gate = gate;
    this.batches = batches;
    this.links = links;
    this.managers = managers;
    this.officeLock = officeLock;
    this.contractLinker = contractLinker;
    this.advisoryLock = advisoryLock;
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
    officeLock.lockShared(batch.getOfficeId());
    requireWritable(principal, batch);
    ImportTargetType type = batch.getTargetType();
    String sourceId = normalized.sourceId();
    Optional<ImportRecordLink> existing =
        linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(
            batch.getOfficeId(), sourceSystem, type, sourceId);
    if (existing.isPresent() && !targetExists(batch, existing.get().getTargetEntityId())) {
      linkRepository.deleteWithoutTarget(existing.get().getId());
      existing =
          linkRepository.findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(
              batch.getOfficeId(), sourceSystem, type, sourceId);
    }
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
    managers.requireUnchanged(batch.getOfficeId(), normalized);
    if (type == ImportTargetType.PROPERTY) {
      managers.requireRecoveryChoice(batch.getOfficeId(), normalized, managingMembershipId);
    }
    Optional<Long> same =
        switch (type) {
          case CONTRACT -> contractLinker.lockSameContract(batch.getOfficeId(), normalized);
          case CUSTOMER -> lockSameCustomer(batch.getOfficeId(), List.of(normalized));
          case PROPERTY -> Optional.empty();
        };
    if (same.isPresent()) {
      saveResult(
          batch,
          rowNumber,
          ImportRowOutcome.SKIPPED,
          null,
          ImportSkipReason.DUPLICATE_EXISTING,
          same.get(),
          resultRecorded);
      return RowDisposition.LINKED;
    }
    return createAndRecord(
        principal,
        batch,
        sourceSystem,
        normalized,
        rowNumber,
        resultRecorded,
        managingMembershipId);
  }

  private boolean targetExists(ImportBatch batch, Long targetId) {
    return !batches
        .lockCancellationTargets(batch.getOfficeId(), batch.getTargetType(), List.of(targetId))
        .isEmpty();
  }

  private Optional<Long> lockSameCustomer(long officeId, List<NormalizedRow> rows) {
    List<CustomerImportRepository.ContactKey> keys =
        rows.stream().flatMap(row -> ImportDuplicateClassifier.contactKeys(row).stream()).toList();
    if (keys.isEmpty()) {
      return Optional.empty();
    }
    advisoryLock.lockDistinctForTransaction(
        keys.stream()
            .map(
                key ->
                    "import-customer:"
                        + officeId
                        + ":"
                        + key.normalizedName()
                        + "|"
                        + key.phoneDigits())
            .toList());
    List<Long> found = matchingCustomers(officeId, keys);
    if (found.isEmpty()) {
      return Optional.empty();
    }
    Set<Long> locked = batches.lockCancellationTargets(officeId, ImportTargetType.CUSTOMER, found);
    return Optional.of(
        matchingCustomers(officeId, keys).stream()
            .filter(locked::contains)
            .findFirst()
            .orElseThrow(MatchChangedException::new));
  }

  private List<Long> matchingCustomers(
      long officeId, List<CustomerImportRepository.ContactKey> keys) {
    return customerImportService
        .findExistingMatches(
            officeId,
            keys.stream()
                .map(CustomerImportRepository.ContactKey::normalizedName)
                .distinct()
                .toList(),
            keys)
        .stream()
        .map(CustomerImportService.ExistingMatch::customerId)
        .distinct()
        .toList();
  }

  private boolean stillMatches(
      ImportBatch batch, NormalizedRow normalized, ImportSkipReason reason, Long targetId) {
    if (!targetExists(batch, targetId)) {
      return false;
    }
    return batch.getTargetType() != ImportTargetType.CUSTOMER
        || reason != ImportSkipReason.DUPLICATE_EXISTING
        || matchingCustomers(batch.getOfficeId(), ImportDuplicateClassifier.contactKeys(normalized))
            .contains(targetId);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean alreadyFinished(long batchId, List<Integer> rowNumbers, Instant generation) {
    requireOwnedExecution(batchId, generation);
    return rowResultRepository.findFinishedRowNumbers(batchId).containsAll(rowNumbers);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Optional<ImportRowOutcome> recordedOutcome(
      long batchId, int rowNumber, String failureReason, Instant generation) {
    requireOwnedExecution(batchId, generation);
    return rowResultRepository
        .findByBatchIdAndSourceRowNumber(batchId, rowNumber)
        .filter(
            row ->
                row.getResult() != ImportRowOutcome.FAILED
                    || failureReason.equals(row.getFailureReason()))
        .map(ImportRowResult::getResult);
  }

  private RowDisposition createAndRecord(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      NormalizedRow normalized,
      int rowNumber,
      boolean resultRecorded,
      Long managingMembershipId) {
    ImportTargetType type = batch.getTargetType();
    String sourceId = normalized.sourceId();
    long targetId = create(principal, type, normalized, managingMembershipId);
    ImportRecordLink link =
        linkRepository.saveAndFlush(
            ImportRecordLink.of(
                batch.getId(), batch.getOfficeId(), sourceSystem, type, sourceId, targetId));
    if (type == ImportTargetType.PROPERTY) {
      recordSavedProperty(link.getId(), targetId, normalized);
    } else if (type == ImportTargetType.CUSTOMER) {
      recordSavedCustomer(link.getId(), targetId, normalized.values());
    } else if (normalized.customerIssue() != null) {
      links.recordSavedContract(link.getId(), rowNumber, normalized.customerIssue());
      if (!normalized.customersToLink().isEmpty()) {
        saveResult(
            batch,
            rowNumber,
            ImportRowOutcome.FAILED,
            NormalizedRow.summary(normalized.customersToLink()),
            null,
            null,
            resultRecorded);
        return RowDisposition.CREATED;
      }
    }
    saveResult(batch, rowNumber, ImportRowOutcome.SUCCEEDED, null, null, null, resultRecorded);
    return RowDisposition.CREATED;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean recordSkipped(
      StaffPrincipal principal,
      ImportBatch batch,
      String sourceSystem,
      NormalizedRow normalized,
      int rowNumber,
      ImportSkipReason reason,
      Long matchedEntityId,
      boolean resultRecorded,
      Instant generation) {
    requireOwnedExecution(batch.getId(), generation);
    officeLock.lockShared(batch.getOfficeId());
    requireWritable(principal, batch);
    if (matchedEntityId != null && !stillMatches(batch, normalized, reason, matchedEntityId)) {
      return false;
    }
    if (matchedEntityId != null
        && batch.getTargetType() == ImportTargetType.CONTRACT
        && linkedCustomers(
            batch, sourceSystem, normalized, rowNumber, matchedEntityId, resultRecorded)) {
      return true;
    }
    saveResult(
        batch, rowNumber, ImportRowOutcome.SKIPPED, null, reason, matchedEntityId, resultRecorded);
    return true;
  }

  private boolean linkedCustomers(
      ImportBatch batch,
      String sourceSystem,
      NormalizedRow normalized,
      int rowNumber,
      long contractId,
      boolean resultRecorded) {
    Set<PartySide> unlinked =
        contractImportService.linkCustomers(
            batch.getOfficeId(), contractId, ContractImportLinker.parties(normalized));
    Optional<ImportRecordLink> own =
        linkRepository
            .findByOfficeIdAndSourceSystemAndSourceTypeAndSourceId(
                batch.getOfficeId(), sourceSystem, batch.getTargetType(), normalized.sourceId())
            .filter(link -> link.getBatchId().equals(batch.getId()))
            .filter(link -> Objects.equals(links.findSavedContractRow(link.getId()), rowNumber));
    if (own.isEmpty()) {
      return false;
    }
    List<RowWarning> remaining =
        normalized.customersToLink().stream()
            .filter(issue -> unlinked.contains(ContractImportLinker.sideOf(issue)))
            .toList();
    links.recordSavedContract(
        own.get().getId(),
        rowNumber,
        remaining.isEmpty()
            ? normalized.nameOnlyCustomer()
            : ContractImportLinker.CUSTOMER_LINK_REQUIRED);
    saveResult(
        batch,
        rowNumber,
        remaining.isEmpty() ? ImportRowOutcome.SUCCEEDED : ImportRowOutcome.FAILED,
        remaining.isEmpty() ? null : NormalizedRow.summary(remaining),
        null,
        null,
        resultRecorded);
    return true;
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public ImportRowOutcome recordFailure(
      StaffPrincipal principal,
      ImportBatch batch,
      int rowNumber,
      String reason,
      boolean resultRecorded,
      Instant generation) {
    requireOwnedExecution(batch.getId(), generation);
    officeLock.lockShared(batch.getOfficeId());
    requireWritable(principal, batch);
    Optional<ImportRowOutcome> saved =
        rowResultRepository
            .findByBatchIdAndSourceRowNumber(batch.getId(), rowNumber)
            .map(ImportRowResult::getResult);
    if (saved.isPresent() && saved.get() != ImportRowOutcome.FAILED) {
      return saved.get();
    }
    saveResult(batch, rowNumber, ImportRowOutcome.FAILED, reason, null, null, saved.isPresent());
    return ImportRowOutcome.FAILED;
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
        batch.getTargetType() == ImportTargetType.CONTRACT
            ? links.findContractRowsToLink(batchId).size()
            : 0,
        now,
        linkRepository.existsByBatchId(batchId));
    batchRepository.saveAndFlush(batch);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void markFailed(long batchId, Instant generation, String reason) {
    ImportBatch batch = lock(batchId);
    if (!ownsExecution(batch, generation)) {
      return;
    }
    fail(batch, reason);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean markFailedIfStale(
      long batchId,
      java.time.Duration staleAfter,
      java.time.Duration resumeDeadline,
      int maxAttempts) {
    ImportBatch batch = lock(batchId);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Instant since = now.minus(staleAfter);
    if (batch.getStatus() != com.sairo.be.domain.migration.entity.ImportBatchStatus.EXECUTING
        || !batch.getUpdatedAt().isBefore(since)
        || (batch.getRunHeartbeatAt() != null && !batch.getRunHeartbeatAt().isBefore(since))
        || rowResultRepository.existsUpdatedSince(batchId, since)
        || batches.isResumable(batchId, resumeDeadline, maxAttempts)) {
      return false;
    }
    fail(batch, INTERRUPTED);
    return true;
  }

  public record Resume(
      long officeId,
      Long membershipId,
      Long managingMembershipId,
      Long mappingVersionId,
      Instant generation) {}

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public Optional<Resume> takeOver(long batchId, java.time.Duration staleAfter, int maxAttempts) {
    ImportBatch batch = lock(batchId);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    Instant since = now.minus(staleAfter);
    if (batch.getStatus() != com.sairo.be.domain.migration.entity.ImportBatchStatus.EXECUTING
        || batch.getRunMembershipId() == null
        || batch.getRunHeartbeatAt() == null
        || !batches.ownsRunInfo(batchId)
        || !batch.getRunHeartbeatAt().isBefore(since)
        || !batch.getUpdatedAt().isBefore(since)
        || rowResultRepository.existsUpdatedSince(batchId, since)) {
      return Optional.empty();
    }
    if (batch.getRunAttempts() != null && batch.getRunAttempts() >= maxAttempts) {
      fail(batch, INTERRUPTED);
      return Optional.empty();
    }
    batch.resumeExecution(now);
    batchRepository.saveAndFlush(batch);
    Instant generation = batchRepository.findUpdatedAtById(batchId);
    batches.markGeneration(batchId, generation);
    return Optional.of(
        new Resume(
            batch.getOfficeId(),
            batch.getRunMembershipId(),
            batch.getRunManagingMembershipId(),
            batch.getRunMappingVersionId(),
            generation));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void fail(ImportBatch batch, String reason) {
    long batchId = batch.getId();
    batch.failExecution(
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SUCCEEDED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.FAILED),
        (int) rowResultRepository.countByBatchIdAndResult(batchId, ImportRowOutcome.SKIPPED),
        clock.instant().truncatedTo(ChronoUnit.MICROS),
        linkRepository.existsByBatchId(batchId),
        reason);
    batchRepository.saveAndFlush(batch);
  }

  public static class StaleExecutionException extends RuntimeException {
    public StaleExecutionException() {
      super("IMPORT_EXECUTION_NOT_OWNED");
    }
  }

  public static class MatchChangedException extends RuntimeException {
    public MatchChangedException() {
      super("IMPORT_MATCH_CHANGED");
    }
  }

  void requireWritable(StaffPrincipal principal, ImportBatch batch) {
    gate.require(principal, batch.getId());
    if (batch.getTargetType() == ImportTargetType.CONTRACT) {
      permissions.requireAgentOrOwner(principal);
    }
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
        ObjectNode body = bodyBuilder.customer(principal, normalized.values(), retention);
        if (managingMembershipId != null) {
          body.put("managingMembershipId", managingMembershipId);
        }
        yield customerImportService.create(
            principal, body, CustomerDemandReader.bodies(normalized.values()));
      }
      case PROPERTY -> {
        ObjectNode body = bodyBuilder.property(normalized.values(), managingMembershipId);
        if (normalized.managerIssue() != null) {
          body.putNull("managingMembershipId");
        }
        yield propertyImportService.create(
            principal, body, normalized.managerMembershipId(), offer(normalized.values()));
      }
      case CONTRACT ->
          contractImportService.create(
              principal,
              normalized.contract().propertyId(),
              bodyBuilder.contract(
                  principal, normalized.values(), normalized.contract(), managingMembershipId),
              normalized.contract().endedOn());
    };
  }

  private void recordSavedCustomer(long linkId, long customerId, Map<String, Object> values) {
    Object roles = values.get(ImportTargetFields.CUSTOMER_ROLE);
    if (roles != null || values.get(ImportTargetFields.CUSTOMER_DEMAND_DEAL_TYPE) != null) {
      links.recordSavedCustomer(linkId, customerId, (String) roles);
    }
  }

  private void recordSavedProperty(long linkId, long propertyId, NormalizedRow row) {
    Object manager = row.values().get(ImportTargetFields.PROPERTY_MANAGER_NAME);
    String dealIssue = row.dealIssue();
    if (manager != null
        || dealIssue != null
        || row.values().get(ImportTargetFields.PROPERTY_DEAL_TYPE) != null) {
      links.recordSavedProperty(
          linkId,
          propertyId,
          manager == null ? null : PropertyManagerLinker.compact(manager.toString()),
          row.managerIssue(),
          dealIssue);
    }
  }

  private static ImportedOffer offer(Map<String, Object> values) {
    return values.get(ImportTargetFields.PROPERTY_DEAL_TYPE) instanceof String dealType
        ? new ImportedOffer(
            dealType,
            (Long) values.get(ImportTargetFields.PROPERTY_SALE_PRICE),
            (Long) values.get(ImportTargetFields.PROPERTY_DEPOSIT),
            (Long) values.get(ImportTargetFields.PROPERTY_MONTHLY_RENT))
        : null;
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
