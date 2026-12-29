package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.ApproverSelectionRepository;
import com.sairo.be.domain.visit.repository.PropertyAccessApprovalRepository;
import com.sairo.be.domain.visit.repository.ScheduleBusyRepository;
import com.sairo.be.domain.visit.repository.ScheduleItemRepository;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.AdvisoryLock;
import jakarta.persistence.EntityManager;
import java.util.ArrayList;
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

  public record Locked(VisitCoordination coordination, boolean unchanged) {}

  private final VisitCoordinationRepository coordinationRepository;
  private final PropertyAccessApprovalRepository approvalRepository;
  private final ApproverSelectionRepository selectionRepository;
  private final ScheduleItemRepository itemRepository;
  private final ScheduleBusyRepository busyRepository;
  private final AdvisoryLock advisoryLock;
  private final EntityManager entityManager;

  public VisitScheduleLocks(
      VisitCoordinationRepository coordinationRepository,
      PropertyAccessApprovalRepository approvalRepository,
      ApproverSelectionRepository selectionRepository,
      ScheduleItemRepository itemRepository,
      ScheduleBusyRepository busyRepository,
      AdvisoryLock advisoryLock,
      EntityManager entityManager) {
    this.coordinationRepository = coordinationRepository;
    this.approvalRepository = approvalRepository;
    this.selectionRepository = selectionRepository;
    this.itemRepository = itemRepository;
    this.busyRepository = busyRepository;
    this.advisoryLock = advisoryLock;
    this.entityManager = entityManager;
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public Locked lock(Long coordinationId, Long targetApprovalId, String... extraKeys) {
    Set<String> scheduleKeys = scheduleKeys(find(coordinationId));
    TreeSet<Long> approvalIds = new TreeSet<>(itemRepository.scheduledApprovalIds(coordinationId));
    if (targetApprovalId != null) {
      approvalIds.add(targetApprovalId);
    }
    List<String> keys = new ArrayList<>(scheduleKeys);
    keys.addAll(List.of(extraKeys));
    approvalIds.forEach(id -> keys.add(ApprovalAccess.lockKey(id)));
    advisoryLock.lockAllForTransaction(keys);
    entityManager.flush();
    entityManager.clear();

    approvalIds.forEach(approvalRepository::findForUpdateById);
    TreeSet<Long> coordinationIds = new TreeSet<>();
    coordinationIds.add(coordinationId);
    if (targetApprovalId != null) {
      selectionRepository
          .pendingOfApproval(targetApprovalId)
          .forEach(row -> coordinationIds.add(row.coordinationId()));
    }
    lockCoordinations(coordinationIds);
    VisitCoordination locked = find(coordinationId);
    return new Locked(
        locked,
        scheduleKeys(locked).equals(scheduleKeys)
            && approvalIds.containsAll(itemRepository.scheduledApprovalIds(coordinationId)));
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void lockCoordinations(Collection<Long> coordinationIds) {
    new TreeSet<>(coordinationIds).forEach(coordinationRepository::findForUpdateById);
  }

  private VisitCoordination find(Long coordinationId) {
    return coordinationRepository
        .findById(coordinationId)
        .orElseThrow(() -> new BusinessException(ErrorCode.RESOURCE_NOT_FOUND));
  }

  private Set<String> scheduleKeys(VisitCoordination coordination) {
    Set<String> keys = new LinkedHashSet<>();
    if (coordination.getCustomerId() != null) {
      keys.add(
          ScheduleLockKeys.customer(
              coordination.getOfficeId(),
              busyRepository.rootCustomer(coordination.getCustomerId())));
    }
    keys.add(
        ScheduleLockKeys.manager(
            coordination.getOfficeId(), coordination.getManagerMembershipId()));
    return keys;
  }
}
