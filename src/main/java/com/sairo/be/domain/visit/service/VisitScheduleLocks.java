package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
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
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 방문 잠금 순서: 구성원(offices), 승인(approvals), 신청 허용 행, 담당자·고객·매물 키와 조율 행(coordinations), 상태 집계. */
@Profile("!migrate")
@Component
public class VisitScheduleLocks {

  private final LockWaitLimit waitLimit;
  private final OfficeMembershipLock officeLock;
  private final AdvisoryLock advisoryLock;
  private final VisitLockRepository repository;
  private final ScheduleBusyRepository busyRepository;
  private final EntityManager entityManager;

  public VisitScheduleLocks(
      LockWaitLimit waitLimit,
      OfficeMembershipLock officeLock,
      AdvisoryLock advisoryLock,
      VisitLockRepository repository,
      ScheduleBusyRepository busyRepository,
      EntityManager entityManager) {
    this.waitLimit = waitLimit;
    this.officeLock = officeLock;
    this.advisoryLock = advisoryLock;
    this.repository = repository;
    this.busyRepository = busyRepository;
    this.entityManager = entityManager;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Set<Long> offices(Collection<Long> coordinationIds, Long... officeIds) {
    waitLimit.applyToTransaction();
    Set<Long> offices = new TreeSet<>(List.of(officeIds));
    repository.heads(coordinationIds).forEach(head -> offices.add(head.officeId()));
    officeLock.lockSharedAll(offices);
    return offices;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void approvals(Collection<Long> approvalIds) {
    for (Long approvalId : new TreeSet<>(approvalIds)) {
      advisoryLock.lockForTransaction(ApprovalAccess.lockKey(approvalId));
      repository.lockApproval(approvalId);
    }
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
    advisoryLock.lockAllForTransaction(all);
    entityManager.flush();
    entityManager.clear();
    repository.lockCoordinations(coordinationIds);
    return keys(repository.heads(coordinationIds), customerCoordinationId).equals(keys);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public boolean cancellation(
      Long officeId, Long coordinationId, Supplier<List<Long>> reopenedCoordinations) {
    Set<Long> offices = offices(reopenedCoordinations.get(), officeId);
    Set<Long> ids = new TreeSet<>(reopenedCoordinations.get());
    ids.add(coordinationId);
    if (!repository.heads(ids).stream().allMatch(head -> offices.contains(head.officeId()))) {
      return false;
    }
    entityManager.flush();
    entityManager.clear();
    repository.lockCoordinations(ids);
    return true;
  }

  private Set<String> keys(List<Head> heads, Long customerCoordinationId) {
    Set<String> keys = new LinkedHashSet<>();
    for (Head head : heads) {
      keys.add(ScheduleLockKeys.manager(head.officeId(), head.managerMembershipId()));
      if (head.id().equals(customerCoordinationId) && head.customerId() != null) {
        keys.add(
            ScheduleLockKeys.customer(
                head.officeId(), busyRepository.rootCustomer(head.customerId())));
      }
    }
    return keys;
  }
}
