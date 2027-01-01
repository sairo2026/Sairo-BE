package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.property.service.PropertyReferenceService;
import com.sairo.be.domain.visit.entity.PropertyAccessApproval;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.LockWaitLimit;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ApprovalAccess {

  public static String lockKey(Long approvalId) {
    return "visit:approval:" + approvalId;
  }

  private final PropertyReferenceService propertyReferences;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final AdvisoryLock advisoryLock;
  private final LockWaitLimit waitLimit;
  private final DeputyAssignmentGate assignmentGate;
  private final EntityManager entityManager;

  public ApprovalAccess(
      PropertyReferenceService propertyReferences,
      PropertyAccessApprovalRepository approvalRepository,
      AdvisoryLock advisoryLock,
      LockWaitLimit waitLimit,
      DeputyAssignmentGate assignmentGate,
      EntityManager entityManager) {
    this.propertyReferences = propertyReferences;
    this.approvalRepository = approvalRepository;
    this.advisoryLock = advisoryLock;
    this.waitLimit = waitLimit;
    this.assignmentGate = assignmentGate;
    this.entityManager = entityManager;
  }

  public void requireOwnProperty(StaffPrincipal principal, Long propertyId) {
    propertyReferences
        .find(propertyId)
        .filter(summary -> summary.officeId().equals(principal.officeId()))
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  /** 같은 사무소 매물이어야 하고, 중개보조원은 담당 매물일 때만 읽을 수 있다. */
  public void requireReadableProperty(StaffPrincipal principal, Long propertyId) {
    requireOwnProperty(principal, propertyId);
    assignmentGate.requireAssignedProperties(principal, List.of(propertyId));
  }

  public PropertyAccessApproval view(StaffPrincipal principal, Long propertyId, Long approvalId) {
    requireReadableProperty(principal, propertyId);
    return approvalRepository
        .findByIdAndPropertyId(approvalId, propertyId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public PropertyAccessApproval lock(StaffPrincipal principal, Long propertyId, Long approvalId) {
    requireOwnProperty(principal, propertyId);
    lockKeyOf(approvalId);
    return latest(approvalRepository.findForUpdate(approvalId, propertyId))
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  public Optional<PropertyAccessApproval> lockLatest(Long approvalId) {
    lockKeyOf(approvalId);
    return latest(approvalRepository.findForUpdateById(approvalId));
  }

  private void lockKeyOf(Long approvalId) {
    waitLimit.refresh();
    advisoryLock.lockForTransaction(lockKey(approvalId));
    waitLimit.refresh();
  }

  private Optional<PropertyAccessApproval> latest(Optional<PropertyAccessApproval> locked) {
    locked.ifPresent(entityManager::refresh);
    return locked;
  }

  public void requireAgentOrOwner(StaffPrincipal principal) {
    if (principal.role() == StaffRole.DEPUTY) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }
}
