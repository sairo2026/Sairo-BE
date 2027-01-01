package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.customer.service.CustomerReferenceService;
import com.sairo.be.domain.visit.repository.VisitLockRepository;
import com.sairo.be.domain.visit.repository.VisitLockRepository.Head;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.LockWaitLimit;
import com.sairo.be.global.support.OfficeMembershipLock;
import jakarta.persistence.EntityManager;
import java.util.Collection;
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

  private final LockWaitLimit waitLimit;
  private final OfficeMembershipLock officeLock;
  private final AdvisoryLock advisoryLock;
  private final VisitLockRepository repository;
  private final CustomerReferenceService customerReferences;
  private final EntityManager entityManager;

  public VisitScheduleLocks(
      LockWaitLimit waitLimit,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      VisitLockRepository repository,
      CustomerReferenceService customerReferences,
      EntityManager entityManager) {
    this.waitLimit = waitLimit;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.repository = repository;
    this.customerReferences = customerReferences;
    this.entityManager = entityManager;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void join(LockWaitLimit.Attempts attempts) {
    waitLimit.join(attempts);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Set<Long> offices(Collection<Long> coordinationIds, Long... officeIds) {
    Set<Long> offices = new TreeSet<>(List.of(officeIds));
    repository.heads(coordinationIds).forEach(head -> offices.add(head.officeId()));
    for (Long officeId : offices) {
      waitLimit.applyToTransaction();
      officeLock.lockShared(officeId);
    }
    waitLimit.applyToTransaction();
    return offices;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void keys(Collection<String> keys) {
    advisoryLock.lockAllForTransaction(keys, waitLimit::applyToTransaction);
    waitLimit.applyToTransaction();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void approvals(Collection<Long> approvalIds) {
    for (Long approvalId : new TreeSet<>(approvalIds)) {
      waitLimit.applyToTransaction();
      advisoryLock.lockForTransaction(ApprovalAccess.lockKey(approvalId));
      waitLimit.applyToTransaction();
      repository.lockApproval(approvalId);
    }
    waitLimit.applyToTransaction();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void coordination(Long coordinationId) {
    waitLimit.attempts().until(() -> repository.tryLockCoordination(coordinationId));
    waitLimit.applyToTransaction();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void property(Long officeId, Long propertyId) {
    waitLimit.attempts().until(() -> repository.tryLockProperty(officeId, propertyId));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void candidates(Collection<Long> propertyIds) {
    LockWaitLimit.Attempts attempts = waitLimit.attempts();
    for (Long propertyId : new TreeSet<>(propertyIds)) {
      attempts.until(() -> repository.tryShareProperty(propertyId));
    }
    waitLimit.applyToTransaction();
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean coordinations(
      Set<Long> offices,
      Collection<Long> coordinationIds,
      Long customerCoordinationId,
      String... extraKeys) {
    List<Head> heads = repository.heads(coordinationIds);
    if (heads.isEmpty()) {
      return true;
    }
    if (!heads.stream().allMatch(head -> offices.contains(head.officeId()))) {
      return false;
    }
    Set<String> keys = keys(heads, customerCoordinationId);
    Set<String> all = new LinkedHashSet<>(keys);
    all.addAll(List.of(extraKeys));
    LockWaitLimit.Attempts attempts = waitLimit.attempts();
    advisoryLock.lockAllForTransaction(all, attempts);
    entityManager.flush();
    entityManager.clear();
    heads.forEach(head -> attempts.until(() -> repository.tryLockCoordination(head.id())));
    waitLimit.applyToTransaction();
    return keys(repository.heads(coordinationIds), customerCoordinationId).equals(keys);
  }

  private Set<String> keys(List<Head> heads, Long customerCoordinationId) {
    Set<String> keys = new LinkedHashSet<>();
    for (Head head : heads) {
      keys.add(ScheduleLockKeys.manager(head.officeId(), head.managerMembershipId()));
      if (head.id().equals(customerCoordinationId) && head.customerId() != null) {
        keys.add(
            ScheduleLockKeys.customer(
                head.officeId(), customerReferences.finalId(head.officeId(), head.customerId())));
      }
    }
    return keys;
  }
}
