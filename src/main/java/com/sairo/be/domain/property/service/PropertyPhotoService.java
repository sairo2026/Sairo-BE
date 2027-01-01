package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.PropertyPhotoOrderResponse;
import com.sairo.be.domain.property.dto.response.PropertyPhotoResponse;
import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.PropertyPhoto;
import com.sairo.be.domain.property.mapper.PropertyMapper;
import com.sairo.be.domain.property.repository.PropertyPhotoRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.port.OfficeWriteRestriction;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.support.InputRules;
import com.sairo.be.global.support.OfficeMembershipLock;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

@Profile("!migrate")
@Service
public class PropertyPhotoService {

  private static final Logger log = LoggerFactory.getLogger(PropertyPhotoService.class);
  public static final int MAX_PHOTOS = 20;
  private static final int DESCRIPTION_MAX = 500;

  private final PropertyRepository propertyRepository;
  private final PropertyPhotoRepository photoRepository;
  private final PendingFiles pendingFiles;
  private final PendingFileCleaner cleaner;
  private final PropertyGuard guard;
  private final PropertyViewAssembler assembler;
  private final ObjectStorage objectStorage;
  private final Clock clock;
  private final TransactionTemplate writes;
  private final OfficeMembershipLock officeLock;
  private final OfficeWriteRestriction writeRestriction;

  public PropertyPhotoService(
      PropertyRepository propertyRepository,
      PropertyPhotoRepository photoRepository,
      PendingFiles pendingFiles,
      PropertyGuard guard,
      PropertyViewAssembler assembler,
      ObjectStorage objectStorage,
      Clock clock,
      PlatformTransactionManager transactions,
      OfficeMembershipLock officeLock,
      OfficeWriteRestriction writeRestriction) {
    this.propertyRepository = propertyRepository;
    this.photoRepository = photoRepository;
    this.pendingFiles = pendingFiles;
    this.cleaner = new PendingFileCleaner(pendingFiles, objectStorage);
    this.guard = guard;
    this.assembler = assembler;
    this.objectStorage = objectStorage;
    this.clock = clock;
    this.writes = new TransactionTemplate(transactions);
    this.officeLock = officeLock;
    this.writeRestriction = writeRestriction;
  }

  public PropertyPhotoResponse upload(
      StaffPrincipal principal,
      Long propertyId,
      MultipartFile file,
      String descriptionInput,
      Integer sortOrderInput) {
    PhotoSanitizer.Sanitized sanitized = sanitize(file);
    String description = description(descriptionInput);
    requireTarget(principal, propertyId);
    return store(principal, propertyId, sanitized, description, sortOrderInput, Supplier::get);
  }

  void checkPartAccess(StaffPrincipal principal, Long propertyId) {
    writes.executeWithoutResult(
        status -> {
          lockUploader(principal);
          requireTarget(principal, propertyId);
        });
  }

  private void requireTarget(StaffPrincipal principal, Long propertyId) {
    requireCapacity(find(principal, propertyId));
  }

  private Property find(StaffPrincipal principal, Long propertyId) {
    return propertyRepository
        .findByIdAndOfficeId(propertyId, principal.officeId())
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  PropertyPhotoResponse finishUpload(
      StaffPrincipal principal,
      Long propertyId,
      byte[] original,
      String descriptionInput,
      Integer sortOrder,
      Function<Supplier<Long>, Long> once) {
    String description = description(descriptionInput);
    if (original == null) {
      // 완료 응답을 잃어버린 경우 사진 수가 이미 20장이어도 기존 행은 찾을 수 있어야 한다.
      return writes.execute(
          status -> {
            Property property = lockTarget(principal, propertyId);
            Long id =
                once.apply(
                    () -> {
                      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
                    });
            return currentPhoto(property, id);
          });
    }
    writes.executeWithoutResult(
        status -> {
          lockUploader(principal);
          requireTarget(principal, propertyId);
        });
    PhotoSanitizer.Sanitized sanitized = PhotoSanitizer.sanitize(original);
    java.util.Arrays.fill(original, (byte) 0);
    return store(principal, propertyId, sanitized, description, sortOrder, once);
  }

  private PropertyPhotoResponse store(
      StaffPrincipal principal,
      Long propertyId,
      PhotoSanitizer.Sanitized sanitized,
      String description,
      Integer sortOrderInput,
      Function<Supplier<Long>, Long> once) {
    // 저장소 전송 중에는 매물 행을 잠그지 않는다. 등록 직전에 잠금을 잡고 상태와 개수를 다시 검사한다.
    String key = "properties/" + propertyId + "/" + UUID.randomUUID() + "." + sanitized.extension();
    PendingUpload pending = new PendingUpload(key);
    pendingFiles.reserve(pending.file);
    try {
      objectStorage.put(key, sanitized.content(), sanitized.contentType(), ObjectStorage.PUT_LIMIT);
      pending.stored = true;
      return writes.execute(
          status -> {
            pending.trackCompletion();
            Property property = lockTarget(principal, propertyId);
            Long id =
                once.apply(
                    () -> {
                      requireCapacity(property);
                      int sortOrder =
                          sortOrderInput != null ? sortOrderInput : nextSortOrder(propertyId);
                      pending.photo =
                          photoRepository.saveAndFlush(
                              PropertyPhoto.of(propertyId, key, description, sortOrder));
                      pendingFiles.register(pending.file);
                      property.touch();
                      propertyRepository.saveAndFlush(property);
                      return pending.photo.getId();
                    });
            return pending.photo == null
                ? currentPhoto(property, id)
                : toResponse(pending.photo, property);
          });
    } finally {
      // PUT 응답 유실과 트랜잭션 시작 실패에도 같은 키를 정리한다.
      pending.release();
    }
  }

  private int nextSortOrder(Long propertyId) {
    int max = photoRepository.findMaxSortOrder(propertyId);
    // 동일 순번은 사진 ID 오름차순이므로 최댓값에서도 새 사진이 마지막에 놓인다.
    return max == Integer.MAX_VALUE ? max : max + 1;
  }

  private Property lockTarget(StaffPrincipal principal, Long propertyId) {
    lockUploader(principal);
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    guard.requireNotArchived(property);
    if (writeRestriction.businessDataWriteBlocked(principal.officeId())) {
      throw new BusinessException(ErrorCode.OFFICE_WRITE_RESTRICTED);
    }
    return property;
  }

  private PropertyPhotoResponse currentPhoto(Property property, Long id) {
    PropertyPhoto photo =
        photoRepository
            .findByIdAndPropertyId(id, property.getId())
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    return toResponse(photo, property);
  }

  private void lockUploader(StaffPrincipal principal) {
    // 소속 변경·탈퇴의 사무소 배타 잠금과 직렬화한다. 매물 잠금보다 먼저 획득한다.
    officeLock.lockShared(principal.officeId());
    if (principal.role() == null
        || !principal.role().isAgentOrOwner()
        || photoRepository
            .lockApprovedUploader(
                principal.membershipId(),
                principal.userId(),
                principal.officeId(),
                principal.role().name())
            .isEmpty()) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  private void requireCapacity(Property property) {
    guard.requireNotArchived(property);
    if (photoRepository.countByPropertyId(property.getId()) >= MAX_PHOTOS) {
      throw invalid("file", FieldErrorCode.OUT_OF_RANGE, "사진은 매물당 20장까지 올릴 수 있습니다.");
    }
  }

  // 같은 요청을 두 서버가 처리해도 사진 행을 등록한 서버의 객체만 남긴다.
  private final class PendingUpload implements TransactionSynchronization {
    private final PendingFile file;
    private boolean stored;
    private boolean committing;
    private Integer completion = STATUS_ROLLED_BACK;
    private boolean released;
    private PropertyPhoto photo;

    private PendingUpload(String key) {
      this.file = new PendingFile(PendingFiles.Kind.PROPERTY_PHOTO, 0, key);
    }

    private void trackCompletion() {
      TransactionSynchronizationManager.registerSynchronization(this);
      completion = null;
    }

    private void release() {
      released = true;
      if (completion != null) {
        settle(completion);
      }
    }

    @Override
    public void beforeCommit(boolean readOnly) {
      committing = true;
    }

    @Override
    public void afterCompletion(int status) {
      completion = status;
      if (released) {
        settle(status);
      }
    }

    private void settle(int status) {
      if (photo == null || (status == STATUS_ROLLED_BACK && !committing)) {
        cleaner.discard(file, stored);
      } else if (status != STATUS_COMMITTED) {
        log.warn("매물 사진 등록 커밋 여부를 확인할 수 없어 저장소 객체를 유지합니다.");
      }
    }
  }

  @Transactional
  public PropertyPhotoResponse update(
      StaffPrincipal principal,
      Long propertyId,
      Long photoId,
      long expectedVersion,
      JsonNode body) {
    if (body == null || !body.isObject()) {
      throw invalid("body", FieldErrorCode.TYPE_MISMATCH, "JSON 객체여야 합니다.");
    }
    for (String name : body.propertyNames()) {
      if (!"description".equals(name) && !"sortOrder".equals(name)) {
        throw invalid(name, FieldErrorCode.NOT_ALLOWED, "허용되지 않는 필드입니다.");
      }
    }
    if (!body.has("description") && !body.has("sortOrder")) {
      throw invalid("body", FieldErrorCode.REQUIRED, "description 또는 sortOrder를 보내야 합니다.");
    }
    Integer sortOrder = null;
    if (body.has("sortOrder")) {
      JsonNode node = body.get("sortOrder");
      if (!node.isIntegralNumber() || !node.canConvertToInt()) {
        throw invalid("sortOrder", FieldErrorCode.TYPE_MISMATCH, "정수여야 합니다.");
      }
      sortOrder = node.intValue();
    }
    String description = null;
    if (body.has("description") && !body.get("description").isNull()) {
      JsonNode node = body.get("description");
      if (!node.isString()) {
        throw invalid("description", FieldErrorCode.TYPE_MISMATCH, "문자열이어야 합니다.");
      }
      description = description(node.asString());
    }
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    guard.requireNotArchived(property);
    guard.requireVersion(property, expectedVersion);
    PropertyPhoto photo =
        photoRepository
            .findByIdAndPropertyId(photoId, propertyId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (body.has("description")) {
      photo.changeDescription(description);
    }
    if (sortOrder != null) {
      photo.changeSortOrder(sortOrder);
    }
    PropertyPhoto saved = photoRepository.saveAndFlush(photo);
    property.touch();
    return toResponse(saved, propertyRepository.saveAndFlush(property));
  }

  @Transactional
  public PropertyPhotoOrderResponse makeCover(
      StaffPrincipal principal, Long propertyId, Long photoId, long expectedVersion) {
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    guard.requireNotArchived(property);
    List<PropertyPhoto> photos =
        new ArrayList<>(photoRepository.findByPropertyIdOrderBySortOrderAscIdAsc(propertyId));
    PropertyPhoto cover =
        photos.stream()
            .filter(photo -> photo.getId().equals(photoId))
            .findFirst()
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (photos.getFirst() != cover) {
      guard.requireVersion(property, expectedVersion);
      photos.remove(cover);
      photos.addFirst(cover);
      for (int i = 0; i < photos.size(); i++) {
        photos.get(i).changeSortOrder(i + 1);
      }
      photoRepository.saveAllAndFlush(photos);
      property.touch();
      property = propertyRepository.saveAndFlush(property);
    }
    return new PropertyPhotoOrderResponse(
        propertyId,
        photos.stream()
            .map(photo -> new PropertyPhotoOrderResponse.Item(photo.getId(), photo.getSortOrder()))
            .toList(),
        property.getVersion());
  }

  public void delete(StaffPrincipal principal, Long propertyId, Long photoId) {
    PendingFile deleted = writes.execute(status -> remove(principal, propertyId, photoId));
    cleaner.deleteAfterCommit(List.of(deleted));
  }

  private PendingFile remove(StaffPrincipal principal, Long propertyId, Long photoId) {
    Property property = guard.lockProperty(principal.officeId(), propertyId);
    guard.requireNotArchived(property);
    PropertyPhoto photo =
        photoRepository
            .findByIdAndPropertyId(photoId, propertyId)
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    photoRepository.delete(photo);
    property.touch();
    propertyRepository.saveAndFlush(property);
    PendingFile pending =
        new PendingFile(PendingFiles.Kind.PROPERTY_PHOTO, photoId, photo.getObjectKey());
    pendingFiles.enqueue(pending);
    return pending;
  }

  private PropertyPhotoResponse toResponse(PropertyPhoto photo, Property property) {
    Instant expiresAt = clock.instant().plus(PropertyViewAssembler.PHOTO_URL_TTL);
    return PropertyMapper.toPhotoResponse(
        photo, property, assembler.signedUrl(photo.getObjectKey()), expiresAt);
  }

  private static PhotoSanitizer.Sanitized sanitize(MultipartFile file) {
    if (file == null || file.isEmpty()) {
      throw invalid("file", FieldErrorCode.REQUIRED, "파일이 필요합니다.");
    }
    PhotoSanitizer.requireSize(file.getSize());
    try {
      return PhotoSanitizer.sanitize(file.getBytes());
    } catch (IOException e) {
      throw invalid("file", FieldErrorCode.INVALID_FORMAT, "파일을 읽을 수 없습니다.");
    }
  }

  private static String description(String input) {
    if (input == null) {
      return null;
    }
    String normalized = InputRules.requireText("description", input, 0, DESCRIPTION_MAX);
    return normalized.isEmpty() ? null : normalized;
  }

  private static BusinessException invalid(String field, FieldErrorCode code, String message) {
    return BusinessException.withFieldErrors(
        ErrorCode.INVALID_REQUEST, List.of(new FieldErrorItem(field, code, message)));
  }
}
