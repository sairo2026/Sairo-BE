package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ApproverSelectionRepository;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.persistence.EntityManager;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Profile("!migrate")
@Component
public class VisitScheduleLocks {

  private final AdvisoryLock advisoryLock;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final VisitCoordinationRepository coordinationRepository;
  private final ApproverSelectionRepository selectionRepository;
  private final FeasibilityContextFactory contextFactory;
  private final EntityManager entityManager;

  public VisitScheduleLocks(
      AdvisoryLock advisoryLock,
      PropertyAccessApprovalRepository approvalRepository,
      VisitCoordinationRepository coordinationRepository,
      ApproverSelectionRepository selectionRepository,
      FeasibilityContextFactory contextFactory,
      EntityManager entityManager) {
    this.advisoryLock = advisoryLock;
    this.approvalRepository = approvalRepository;
    this.coordinationRepository = coordinationRepository;
    this.selectionRepository = selectionRepository;
    this.contextFactory = contextFactory;
    this.entityManager = entityManager;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean forConfirmation(Long coordinationId, Long approvalId, String... propertyKey) {
    Set<String> people = peopleKeys(coordinationId);
    Set<String> all = new LinkedHashSet<>(people);
    all.add(ApprovalAccess.lockKey(approvalId));
    all.addAll(List.of(propertyKey));
    lockKeys(all);
    approvalRepository.findForUpdateById(approvalId);
    Set<Long> coordinations = new TreeSet<>(Set.of(coordinationId));
    selectionRepository
        .pendingOfApproval(approvalId)
        .forEach(row -> coordinations.add(row.coordinationId()));
    coordinations.forEach(coordinationRepository::findForUpdateById);
    return peopleKeys(coordinationId).equals(people);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean forCoordination(Long coordinationId) {
    Set<String> people = peopleKeys(coordinationId);
    lockKeys(people);
    coordinationRepository.findForUpdateById(coordinationId);
    return peopleKeys(coordinationId).equals(people);
  }

  private void lockKeys(Set<String> keys) {
    advisoryLock.lockAllForTransaction(keys);
    entityManager.flush();
    entityManager.clear();
  }

  private Set<String> peopleKeys(Long coordinationId) {
    Set<String> keys = new LinkedHashSet<>();
    coordinationRepository.findById(coordinationId).ifPresent(found -> addPeople(keys, found));
    return keys;
  }

  private void addPeople(Set<String> keys, VisitCoordination coordination) {
    keys.add(
        ScheduleLockKeys.manager(
            coordination.getOfficeId(), coordination.getManagerMembershipId()));
    if (coordination.getCustomerId() != null) {
      keys.addAll(
          contextFactory.customerLockKeys(
              coordination.getOfficeId(), coordination.getId(), coordination.getCustomerId()));
    }
  }
}
