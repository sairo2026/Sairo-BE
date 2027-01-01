package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.PropertyUpdateResponse;
import com.sairo.be.domain.property.entity.EntityLifecycleEvent;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.PropertyCategory;
import com.sairo.be.domain.property.entity.PropertyFieldValue;
import com.sairo.be.domain.property.entity.RegistrationStage;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.EntityLifecycleEventRepository;
import com.sairo.be.domain.property.repository.PropertyArchiveRepository;
import com.sairo.be.domain.property.repository.PropertyFieldValueRepository;
import com.sairo.be.domain.property.repository.PropertyPhotoRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.ApplyGrantPort;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.DeletionOutcome;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class PropertyLifecycleService {

  private final PropertyRepository propertyRepository;
  private final PropertyArchiveRepository archiveRepository;
  private final EntityLifecycleEventRepository lifecycleEventRepository;
  private final PropertyPhotoRepository photoRepository;
  private final PropertyFieldValueRepository fieldValueRepository;
  private final PropertyGuard guard;
  private final PropertyViewAssembler assembler;
  private final ManagingMemberDirectory managingMemberDirectory;
  private final PendingFiles pendingFiles;
  private final PendingFileCleaner cleaner;
  private final TransactionTemplate transaction;
  private final ApplyGrantPort applyGrants;
  private final OfficeMembershipLock officeLock;
  private final WorkEditService edits;
  private final Clock clock;

  public PropertyLifecycleService(
      PropertyRepository propertyRepository,
      PropertyArchiveRepository archiveRepository,
      EntityLifecycleEventRepository lifecycleEventRepository,
      PropertyPhotoRepository photoRepository,
      PropertyFieldValueRepository fieldValueRepository,
      PropertyGuard guard,
      PropertyViewAssembler assembler,
      ManagingMemberDirectory managingMemberDirectory,
      PendingFiles pendingFiles,
      ObjectStorage objectStorage,
      TransactionTemplate transaction,
      ApplyGrantPort applyGrants,
      OfficeMembershipLock officeLock,
      WorkEditService edits,
      Clock clock) {
    this.propertyRepository = propertyRepository;
    this.archiveRepository = archiveRepository;
    this.lifecycleEventRepository = lifecycleEventRepository;
    this.photoRepository = photoRepository;
    this.fieldValueRepository = fieldValueRepository;
    this.guard = guard;
    this.assembler = assembler;
    this.managingMemberDirectory = managingMemberDirectory;
    this.pendingFiles = pendingFiles;
    this.cleaner = new PendingFileCleaner(pendingFiles, objectStorage);
    this.transaction = transaction;
    this.applyGrants = applyGrants;
    this.officeLock = officeLock;
    this.edits = edits;
    this.clock = clock;
  }

  public void delete(
      StaffPrincipal principal,
      Long propertyId,
      Long expectedVersion,
      DeletionOutcome expectedOutcome) {
    cleaner.deleteAfterCommit(
        transaction.execute(
            status -> deleteOrArchive(principal, propertyId, expectedVersion, expectedOutcome)));
  }

  private List<PendingFile> deleteOrArchive(
      StaffPrincipal principal,
      Long propertyId,
      Long expectedVersion,
      DeletionOutcome expectedOutcome) {
    officeLock.lockShared(principal.officeId());
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    edits.requireEditor(
        principal, "PROPERTY", propertyId, property.getManagingMembershipId(), true);
    if (expectedVersion != null) {
      guard.requireVersion(property, expectedVersion);
    }
    guard.requireNotArchived(property);
    if (archiveRepository.hasActiveCoordination(principal.officeId(), propertyId)) {
      throw new BusinessException(ErrorCode.PROPERTY_HAS_ACTIVE_COORDINATION);
    }
    if (archiveRepository.hasSignedContract(principal.officeId(), propertyId)) {
      throw new BusinessException(ErrorCode.PROPERTY_HAS_ACTIVE_CONTRACT);
    }
    DeletionOutcome outcome =
        property.getRegistrationStage() == RegistrationStage.DRAFT
                && !archiveRepository.hasReferences(principal.officeId(), propertyId)
            ? DeletionOutcome.DELETE
            : DeletionOutcome.ARCHIVE;
    outcome.requireExpected(expectedOutcome);
    if (outcome == DeletionOutcome.DELETE) {
      List<PendingFile> photos =
          photoRepository.findByPropertyIdOrderBySortOrderAscIdAsc(propertyId).stream()
              .map(
                  photo ->
                      new PendingFile(
                          PendingFiles.Kind.PROPERTY_PHOTO, photo.getId(), photo.getObjectKey()))
              .toList();
      archiveRepository.deleteDraftRows(propertyId);
      photos.forEach(pendingFiles::enqueue);
      return photos;
    }
    Instant now = clock.instant();
    property.archive(now);
    applyGrants.revokeForArchivedProperty(propertyId);
    lifecycleEventRepository.save(
        EntityLifecycleEvent.propertyArchived(
            principal.officeId(), propertyId, now, principal.membershipId()));
    propertyRepository.saveAndFlush(property);
    return List.of();
  }

  @Transactional
  public PropertyUpdateResponse restore(
      StaffPrincipal principal, Long propertyId, Long expectedVersion) {
    officeLock.lockShared(principal.officeId());
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    edits.requireEditor(
        principal, "PROPERTY", propertyId, property.getManagingMembershipId(), true);
    if (expectedVersion != null) {
      guard.requireVersion(property, expectedVersion);
    }
    if (!property.isArchived()) {
      throw new BusinessException(ErrorCode.PROPERTY_NOT_ARCHIVED);
    }
    boolean valid = property.getAddress() != null && managerValid(principal, property);
    property.restore(valid ? property.getRegistrationStage() : RegistrationStage.DRAFT);
    lifecycleEventRepository.save(
        EntityLifecycleEvent.propertyRestored(
            principal.officeId(), propertyId, clock.instant(), principal.membershipId()));
    Property saved = propertyRepository.saveAndFlush(property);
    return PropertyMapper.toUpdate(assembler.assemble(saved, false));
  }

  @Transactional
  public PropertyUpdateResponse changeCategory(
      StaffPrincipal principal, Long propertyId, long expectedVersion, JsonNode body) {
    Property saved =
        applyCategory(principal, propertyId, expectedVersion, readCategoryId(body)).property();
    return PropertyMapper.toUpdate(assembler.assemble(saved, false));
  }

  @Transactional
  public boolean changeCategoryInBulk(
      StaffPrincipal principal, Long propertyId, long expectedVersion, Long categoryId) {
    return applyCategory(principal, propertyId, expectedVersion, categoryId).changed();
  }

  private record CategoryChange(Property property, boolean changed) {}

  private CategoryChange applyCategory(
      StaffPrincipal principal, Long propertyId, long expectedVersion, Long newCategoryId) {
    officeLock.lockShared(principal.officeId());
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    edits.requireEditor(
        principal, "PROPERTY", propertyId, property.getManagingMembershipId(), true);
    guard.requireNotArchived(property);
    guard.requireVersion(property, expectedVersion);
    PropertyCategory target = guard.requireUsableCategory(principal.officeId(), newCategoryId);
    if (target.getId().equals(property.getCategoryId())) {
      return new CategoryChange(property, false);
    }
    Long previousCategoryId = property.getCategoryId();
    fieldValueRepository
        .findByPropertyIdAndArchived(propertyId, false)
        .forEach(PropertyFieldValue::archive);
    property.changeCategory(target.getId());
    lifecycleEventRepository.save(
        EntityLifecycleEvent.categoryChanged(
            principal.officeId(),
            propertyId,
            previousCategoryId,
            target.getId(),
            clock.instant(),
            principal.membershipId()));
    fieldValueRepository.flush();
    return new CategoryChange(propertyRepository.saveAndFlush(property), true);
  }

  private boolean managerValid(StaffPrincipal principal, Property property) {
    if (property.getManagingMembershipId() == null) {
      return false;
    }
    return managingMemberDirectory
        .find(property.getManagingMembershipId())
        .filter(member -> member.officeId().equals(principal.officeId()))
        .filter(ManagingMemberDirectory.ManagingMember::canManageProperty)
        .isPresent();
  }

  private static Long readCategoryId(JsonNode body) {
    if (body == null || !body.isObject()) {
      throw invalid("body", FieldErrorCode.TYPE_MISMATCH, "JSON 객체여야 합니다.");
    }
    for (String name : body.propertyNames()) {
      if (!"categoryId".equals(name)) {
        throw invalid(name, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 필드입니다.");
      }
    }
    JsonNode node = body.get("categoryId");
    if (node == null || node.isNull()) {
      throw invalid("categoryId", FieldErrorCode.REQUIRED, "필수 입력입니다.");
    }
    if (!node.isIntegralNumber() || !node.canConvertToLong()) {
      throw invalid("categoryId", FieldErrorCode.TYPE_MISMATCH, "정수여야 합니다.");
    }
    return node.longValue();
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
