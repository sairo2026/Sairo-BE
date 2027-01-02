package com.sairo.be.domain.visit.service;

import com.sairo.be.domain.office.service.DeputyQuotaService;
import com.sairo.be.domain.property.service.ManagingMemberDirectory;
import com.sairo.be.domain.visit.entity.VisitCoordination;
import com.sairo.be.domain.visit.repository.VisitCoordinationRepository;
import com.sairo.be.global.port.DesignatedWorkMove;
import com.sairo.be.global.support.AdvisoryLock;
import com.sairo.be.global.support.WorkAssignmentEvents;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class VisitCoordinationMove implements DesignatedWorkMove {

  private final VisitCoordinationRepository repository;
  private final VisitCoordinationHandover handover;
  private final AdvisoryLock advisoryLock;
  private final ManagingMemberDirectory memberDirectory;
  private final DeputyQuotaService deputyQuotaService;
  private final WorkAssignmentEvents assignmentEvents;

  public VisitCoordinationMove(
      VisitCoordinationRepository repository,
      VisitCoordinationHandover handover,
      AdvisoryLock advisoryLock,
      ManagingMemberDirectory memberDirectory,
      DeputyQuotaService deputyQuotaService,
      WorkAssignmentEvents assignmentEvents) {
    this.repository = repository;
    this.handover = handover;
    this.advisoryLock = advisoryLock;
    this.memberDirectory = memberDirectory;
    this.deputyQuotaService = deputyQuotaService;
    this.assignmentEvents = assignmentEvents;
  }

  @Override
  public Kind kind() {
    return Kind.VISIT;
  }

  @Override
  public boolean accepts(long officeId, long membershipId) {
    return memberDirectory
        .find(membershipId)
        .filter(member -> member.officeId() == officeId && "APPROVED".equals(member.status()))
        .filter(
            member ->
                !"DEPUTY".equals(member.role()) || !deputyQuotaService.current(officeId).exceeded())
        .isPresent();
  }

  @Override
  public Outcome move(Request request) {
    advisoryLock.lockForTransaction(
        ScheduleLockKeys.manager(request.officeId(), request.toMembershipId()));
    VisitCoordination found =
        repository.findForUpdate(request.id(), request.officeId()).orElse(null);
    if (found == null) {
      return new Outcome(Result.NOT_FOUND, null);
    }
    if (found.getManagerMembershipId() == request.toMembershipId()) {
      return new Outcome(Result.ALREADY_ASSIGNED, found.getVersion());
    }
    if (found.getManagerMembershipId() != request.fromMembershipId()
        || (request.assignmentEventId() != null
            && !assignmentEvents.isLatest(
                request.officeId(), kind().name(), request.id(), request.assignmentEventId()))) {
      return new Outcome(Result.ASSIGNEE_CHANGED, found.getVersion());
    }
    if (found.getStatus().isFinished()) {
      return new Outcome(Result.CLOSED, found.getVersion());
    }
    if (request.expectedVersion() != null
        && !request.expectedVersion().equals(found.getVersion())) {
      return new Outcome(Result.VERSION_CONFLICT, found.getVersion());
    }
    boolean reschedule =
        handover.changeManager(
            found, request.toMembershipId(), request.actorMembershipId(), request.now());
    return new Outcome(
        reschedule ? Result.MOVED_NEEDS_RESCHEDULE : Result.MOVED, found.getVersion());
  }
}
