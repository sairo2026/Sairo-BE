package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.contract.service.ContractImportService;
import com.sairo.be.domain.customer.service.CustomerImportService;
import com.sairo.be.domain.migration.dto.response.ImportCancelResponse;
import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportBatchStatus;
import com.sairo.be.domain.migration.entity.ImportNotCancelledItem;
import com.sairo.be.domain.migration.entity.ImportRecordLink;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.mapper.ImportBatchMapper;
import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportLinkJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportRecordLinkRepository;
import com.sairo.be.domain.property.service.PropertyImportService;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.ImportedRecordState;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Service
public class ImportCancelService {

  private static final ImportLinkJdbcRepository.SavedCustomer UNTOUCHED =
      new ImportLinkJdbcRepository.SavedCustomer(1, List.of());

  private final ImportGuard guard;
  private final ImportRecordLinkRepository linkRepository;
  private final ImportLinkJdbcRepository linkJdbcRepository;
  private final ImportBatchJdbcRepository jdbcRepository;
  private final CustomerImportService customerImportService;
  private final PropertyImportService propertyImportService;
  private final ContractImportService contractImportService;
  private final EntityManager entityManager;
  private final Clock clock;

  public ImportCancelService(
      ImportGuard guard,
      ImportRecordLinkRepository linkRepository,
      ImportLinkJdbcRepository linkJdbcRepository,
      ImportBatchJdbcRepository jdbcRepository,
      CustomerImportService customerImportService,
      PropertyImportService propertyImportService,
      ContractImportService contractImportService,
      EntityManager entityManager,
      Clock clock) {
    this.guard = guard;
    this.linkRepository = linkRepository;
    this.linkJdbcRepository = linkJdbcRepository;
    this.jdbcRepository = jdbcRepository;
    this.customerImportService = customerImportService;
    this.propertyImportService = propertyImportService;
    this.contractImportService = contractImportService;
    this.entityManager = entityManager;
    this.clock = clock;
  }

  @Transactional
  public ImportCancelResponse cancel(StaffPrincipal principal, Long batchId, Long expectedVersion) {
    ImportBatch batch = guard.lock(principal.officeId(), batchId);
    guard.requirePermission(principal, batchId);
    if (principal.role() != StaffRole.OWNER) {
      guard.requireNotManagedBySupport(batchId);
    }
    guard.requireVersionIfPresent(batch, expectedVersion);
    Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
    boolean finished =
        batch.getStatus() == ImportBatchStatus.COMPLETED
            || batch.getStatus() == ImportBatchStatus.FAILED;
    if (!finished || !batch.isCancelWindowOpen(now)) {
      throw new BusinessException(ErrorCode.IMPORT_NOT_CANCELLABLE);
    }
    List<ImportRecordLink> removable = new ArrayList<>();
    List<ImportRecordLink> orphaned = new ArrayList<>();
    List<ImportNotCancelledItem> notCancelled = new ArrayList<>();
    List<ImportRecordLink> links = linkRepository.findByBatchIdOrderByIdDesc(batchId);
    for (ImportRecordLink link : links) {
      if (!batch.getOfficeId().equals(link.getOfficeId())
          || batch.getTargetType() != link.getTargetEntityType()) {
        throw new BusinessException(ErrorCode.IMPORT_NOT_CANCELLABLE);
      }
    }
    // 잠금을 기다리는 동안 커밋된 사진 등은 같은 SQL의 EXISTS에서 보이지 않는다.
    // 먼저 부모 행을 일정한 순서로 잠근 뒤 별도 SQL로 최신 버전과 연결을 확인한다.
    List<Long> ids = links.stream().map(ImportRecordLink::getTargetEntityId).toList();
    Set<Long> locked =
        jdbcRepository.lockCancellationTargets(principal.officeId(), batch.getTargetType(), ids);
    if (batch.getTargetType() == ImportTargetType.CONTRACT) {
      contractImportService.lockTasks(principal.officeId(), ids);
    }
    Map<Long, ImportLinkJdbcRepository.SavedCustomer> customers =
        batch.getTargetType() == ImportTargetType.CUSTOMER
            ? linkJdbcRepository.findImportedCustomers(batchId)
            : Map.of();
    for (ImportRecordLink link : links) {
      ImportedRecordState state =
          inspect(principal.officeId(), link, customers.getOrDefault(link.getId(), UNTOUCHED));
      if (state.exists() != locked.contains(link.getTargetEntityId())) {
        throw new BusinessException(ErrorCode.IMPORT_NOT_CANCELLABLE);
      }
      if (!state.exists()) {
        orphaned.add(link);
      } else if (state.isRemovable()) {
        removable.add(link);
      } else {
        notCancelled.add(
            new ImportNotCancelledItem(
                link.getTargetEntityType().name(),
                link.getTargetEntityId(),
                state.blocker().name()));
      }
    }
    if (removable.isEmpty()) {
      throw new BusinessException(ErrorCode.IMPORT_NOT_CANCELLABLE);
    }
    List<Instant> settledTimes = new ArrayList<>();
    for (ImportRecordLink link : removable) {
      settledTimes.addAll(remove(link));
    }
    if (!settledTimes.isEmpty()) {
      contractImportService.recalculate(principal.officeId(), settledTimes);
    }
    linkRepository.deleteAll(removable);
    linkRepository.deleteAll(orphaned);
    linkRepository.flush();
    entityManager.flush();
    jdbcRepository.markCancelled(
        batchId, clock.instant().truncatedTo(ChronoUnit.MICROS), removable.size(), notCancelled);
    entityManager.refresh(batch);
    return ImportBatchMapper.toCancel(batch, removable.size(), notCancelled);
  }

  private ImportedRecordState inspect(
      Long officeId, ImportRecordLink link, ImportLinkJdbcRepository.SavedCustomer saved) {
    return switch (link.getTargetEntityType()) {
      case CUSTOMER ->
          customerImportService.inspect(
              officeId, link.getTargetEntityId(), saved.version(), saved.demandIds());
      case PROPERTY ->
          propertyImportService.inspect(
              officeId,
              link.getTargetEntityId(),
              linkJdbcRepository.findImportedOffer(link.getId()));
      case CONTRACT -> contractImportService.inspect(officeId, link.getTargetEntityId());
    };
  }

  private List<Instant> remove(ImportRecordLink link) {
    return switch (link.getTargetEntityType()) {
      case CUSTOMER -> {
        customerImportService.remove(link.getTargetEntityId());
        yield List.of();
      }
      case PROPERTY -> {
        propertyImportService.remove(link.getTargetEntityId());
        yield List.of();
      }
      case CONTRACT -> contractImportService.remove(link.getOfficeId(), link.getTargetEntityId());
    };
  }
}
