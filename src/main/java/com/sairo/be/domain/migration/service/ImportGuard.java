package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.entity.ImportBatch;
import com.sairo.be.domain.migration.entity.ImportTargetType;
import com.sairo.be.domain.migration.repository.ImportBatchRepository;
import com.sairo.be.domain.migration.repository.ImportSupportLinkRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportGuard {

  private final ImportPermissions permissions;
  private final ImportBatchRepository batchRepository;
  private final ImportSupportLinkRepository supportLinkRepository;

  public ImportGuard(
      ImportPermissions permissions,
      ImportBatchRepository batchRepository,
      ImportSupportLinkRepository supportLinkRepository) {
    this.permissions = permissions;
    this.batchRepository = batchRepository;
    this.supportLinkRepository = supportLinkRepository;
  }

  public void requirePermission(StaffPrincipal principal, Long batchId) {
    permissions.require(principal, batchId);
  }

  public void requireOwner(StaffPrincipal principal) {
    permissions.requireOwner(principal);
  }

  public void requireTypeAllowed(StaffPrincipal principal, ImportTargetType type) {
    if (type == ImportTargetType.CONTRACT) {
      permissions.requireAgentOrOwner(principal);
    }
  }

  public ImportBatch find(Long officeId, Long batchId) {
    return batchRepository
        .findByIdAndOfficeId(batchId, officeId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public Optional<ImportBatch> lockIfPresent(Long officeId, Long batchId) {
    return batchRepository.findForUpdate(batchId, officeId);
  }

  public ImportBatch lock(Long officeId, Long batchId) {
    return lockIfPresent(officeId, batchId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public boolean managedBySupport(Long batchId) {
    return supportLinkRepository.findActive(batchId).isPresent();
  }

  public void requireNotManagedBySupport(Long batchId) {
    if (managedBySupport(batchId)) {
      throw new BusinessException(ErrorCode.IMPORT_MANAGED_BY_SUPPORT);
    }
  }

  public void requireEditable(ImportBatch batch) {
    if (!batch.getStatus().isEditable()) {
      throw new BusinessException(ErrorCode.INVALID_TRANSITION);
    }
    requireFileAvailable(batch);
  }

  public void requireFileAvailable(ImportBatch batch) {
    if (batch.getFileDeletedAt() != null) {
      throw new BusinessException(ErrorCode.IMPORT_FILE_DELETED);
    }
  }

  public void requireVersion(ImportBatch batch, long expectedVersion) {
    if (batch.getVersion() != expectedVersion) {
      throw BusinessException.versionConflict(batch.getVersion());
    }
  }

  public void requireVersionIfPresent(ImportBatch batch, Long expectedVersion) {
    if (expectedVersion != null && !batch.onlyCorrectedSince(expectedVersion)) {
      requireVersion(batch, expectedVersion);
    }
  }
}
