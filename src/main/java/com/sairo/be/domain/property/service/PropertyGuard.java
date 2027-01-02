package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.entity.Property;
import com.sairo.be.domain.property.entity.PropertyCategory;
import com.sairo.be.domain.property.repository.PropertyCategoryRepository;
import com.sairo.be.domain.property.repository.PropertyRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.security.StaffPrincipal;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class PropertyGuard {

  private final PropertyRepository propertyRepository;
  private final PropertyCategoryRepository categoryRepository;
  private final ManagingMemberDirectory managingMemberDirectory;

  public PropertyGuard(
      PropertyRepository propertyRepository,
      PropertyCategoryRepository categoryRepository,
      ManagingMemberDirectory managingMemberDirectory) {
    this.propertyRepository = propertyRepository;
    this.categoryRepository = categoryRepository;
    this.managingMemberDirectory = managingMemberDirectory;
  }

  public Property lockProperty(Long officeId, Long propertyId) {
    return propertyRepository
        .findForUpdate(propertyId, officeId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public void requireNotArchived(Property property) {
    if (property.isArchived()) {
      throw new BusinessException(ErrorCode.PROPERTY_ARCHIVED);
    }
  }

  public void requireVersion(Property property, long expectedVersion) {
    if (property.getVersion() != expectedVersion) {
      throw BusinessException.versionConflict(property.getVersion());
    }
  }

  public PropertyCategory requireVisibleCategory(Long officeId, Long categoryId) {
    return categoryRepository
        .findById(categoryId)
        .filter(category -> category.isVisibleTo(officeId))
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public PropertyCategory requireUsableCategory(Long officeId, Long categoryId) {
    PropertyCategory category = requireVisibleCategory(officeId, categoryId);
    if (!category.isActive()) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "categoryId", FieldErrorCode.NOT_ALLOWED, "비활성 카테고리는 선택할 수 없습니다.")));
    }
    return category;
  }

  public PropertyCategory unclassifiedCategory() {
    return categoryRepository
        .findByOfficeIdIsNullAndCode(PropertyCategory.UNCLASSIFIED_CODE)
        .or(
            () -> {
              categoryRepository.addUnclassified();
              return categoryRepository.findByOfficeIdIsNullAndCode(
                  PropertyCategory.UNCLASSIFIED_CODE);
            })
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public boolean isUnclassified(Property property) {
    return categoryRepository
        .findById(property.getCategoryId())
        .filter(PropertyCategory::isUnclassified)
        .isPresent();
  }

  public void requireClassified(Property property) {
    if (isUnclassified(property)) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "categoryId", FieldErrorCode.REQUIRED, "카테고리를 고른 뒤 활성으로 바꿀 수 있습니다.")));
    }
  }

  public void validateManagingMember(Long officeId, Long membershipId) {
    if (membershipId == null) {
      return;
    }
    ManagingMemberDirectory.ManagingMember member =
        managingMemberDirectory
            .find(membershipId)
            .filter(found -> found.officeId().equals(officeId))
            .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
    if (!member.canManageProperty()) {
      throw BusinessException.withFieldErrors(
          ErrorCode.INVALID_REQUEST,
          List.of(
              new FieldErrorItem(
                  "managingMembershipId",
                  FieldErrorCode.NOT_ALLOWED,
                  "승인된 대표 또는 직원만 담당자로 지정할 수 있습니다.")));
    }
  }

  public Long approvedOwner(Long officeId) {
    return managingMemberDirectory.approvedOwner(officeId).orElse(null);
  }

  public Long defaultManager(StaffPrincipal principal) {
    return canManage(principal.officeId(), principal.membershipId())
        ? principal.membershipId()
        : approvedOwner(principal.officeId());
  }

  public boolean canManage(Long officeId, Long membershipId) {
    return membershipId != null
        && managingMemberDirectory
            .find(membershipId)
            .filter(member -> officeId.equals(member.officeId()))
            .filter(ManagingMemberDirectory.ManagingMember::canManageProperty)
            .isPresent();
  }
}
