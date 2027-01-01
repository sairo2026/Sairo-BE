package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.property.service.PropertyReferenceService;
import com.sairo.be.domain.property.service.PropertyReferenceService.PropertySummary;
import com.sairo.be.domain.visit.repository.VisitLockRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.StaffPrincipal;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class CandidateAdmission {

  private final PropertyReferenceService propertyReferences;
  private final CrossOfficeCandidateGate crossOfficeGate;
  private final VisitLockRepository lockRepository;

  public CandidateAdmission(
      PropertyReferenceService propertyReferences,
      CrossOfficeCandidateGate crossOfficeGate,
      VisitLockRepository lockRepository) {
    this.propertyReferences = propertyReferences;
    this.crossOfficeGate = crossOfficeGate;
    this.lockRepository = lockRepository;
  }

  public Set<Long> inScope(StaffPrincipal principal, Collection<Long> propertyIds) {
    Map<Long, Long> offices = lockRepository.propertyOffices(propertyIds);
    return propertyIds.stream()
        .filter(propertyId -> allowed(principal, propertyId, offices.get(propertyId)))
        .collect(Collectors.toSet());
  }

  public void requireInScope(StaffPrincipal principal, Collection<Long> propertyIds) {
    if (!inScope(principal, propertyIds).containsAll(propertyIds)) {
      throw new BusinessException(ErrorCode.CANDIDATE_NOT_ALLOWED);
    }
  }

  private boolean allowed(StaffPrincipal principal, Long propertyId, Long officeId) {
    return officeId != null
        && (officeId.equals(principal.officeId())
            || crossOfficeGate.isAllowed(
                principal.officeId(), principal.membershipId(), propertyId, officeId));
  }

  public PropertySummary admit(StaffPrincipal principal, Long propertyId) {
    PropertySummary property =
        propertyReferences
            .findVisitCandidate(propertyId)
            .orElseThrow(() -> new BusinessException(ErrorCode.CANDIDATE_NOT_ALLOWED));
    if (!allowed(principal, propertyId, property.officeId())) {
      throw new BusinessException(ErrorCode.CANDIDATE_NOT_ALLOWED);
    }
    return property;
  }
}
