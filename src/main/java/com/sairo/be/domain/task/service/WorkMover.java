package com.sairo.be.domain.task.service;

import com.sairo.be.domain.task.dto.response.HandoverResponses.MoveResult;
import com.sairo.be.domain.task.repository.WorkRepository;
import com.sairo.be.domain.task.repository.WorkRepository.Member;
import com.sairo.be.domain.task.repository.WorkRepository.Target;
import com.sairo.be.global.port.DesignatedWorkMove;
import com.sairo.be.global.port.DesignatedWorkMove.Outcome;
import com.sairo.be.global.support.WorkAssignmentEvents;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
class WorkMover {

  record Move(long officeId, long actor, long from, long to, Instant now) {}

  record Moved(MoveResult result, Long eventId) {}

  private static final String MOVED = "MOVED";
  private static final String MOVED_NEEDS_RESCHEDULE = "MOVED_NEEDS_RESCHEDULE";

  private final WorkRepository workRepository;
  private final WorkAssignmentEvents events;
  private final List<DesignatedWorkMove> moves;

  WorkMover(
      WorkRepository workRepository, WorkAssignmentEvents events, List<DesignatedWorkMove> moves) {
    this.workRepository = workRepository;
    this.events = events;
    this.moves = moves;
  }

  Set<String> acceptable(long officeId, Member member) {
    Set<String> types = new HashSet<>();
    if (member.approved()) {
      types.add("TASK");
    }
    if (member.agentOrOwner()) {
      types.addAll(List.of("CUSTOMER", "PROPERTY"));
    }
    moves.stream()
        .filter(move -> move.accepts(officeId, member.id()))
        .forEach(move -> types.add(move.kind().name()));
    return types;
  }

  Moved move(Move move, String type, long id, Long version, Long eventId) {
    for (DesignatedWorkMove candidate : moves) {
      if (candidate.kind().name().equals(type)) {
        Outcome outcome =
            candidate.move(
                new DesignatedWorkMove.Request(
                    move.officeId(),
                    id,
                    version,
                    eventId,
                    move.from(),
                    move.to(),
                    move.actor(),
                    move.now()));
        MoveResult result =
            new MoveResult(type, id, outcome.result().name(), outcome.version(), null);
        return new Moved(result, moved(result) ? record(move, type, id) : null);
      }
    }
    Target target = workRepository.lock(move.officeId(), type, id).orElse(null);
    if (target == null) {
      return new Moved(new MoveResult(type, id, "NOT_FOUND", null, null), null);
    }
    String refusal = refusal(move, target, version);
    if (refusal == null
        && eventId != null
        && !events.isLatest(move.officeId(), type, id, eventId)) {
      refusal = "ASSIGNEE_CHANGED";
    }
    if (refusal != null) {
      return new Moved(new MoveResult(type, id, refusal, target.version(), null), null);
    }
    workRepository.setAssignee(move.officeId(), type, id, move.to(), move.now());
    return new Moved(
        new MoveResult(type, id, MOVED, target.version() + 1, null), record(move, type, id));
  }

  private static String refusal(Move move, Target target, Long version) {
    if (target.assignee() != null && target.assignee() == move.to()) {
      return "ALREADY_ASSIGNED";
    }
    if (target.assignee() == null || target.assignee() != move.from()) {
      return "ASSIGNEE_CHANGED";
    }
    if (target.blocked()) {
      return "NOT_TRANSFERABLE";
    }
    if (!target.open()) {
      return "CLOSED";
    }
    return version != null && version != target.version() ? "VERSION_CONFLICT" : null;
  }

  private long record(Move move, String type, long id) {
    return events.recordAssignment(
        move.officeId(), type, id, "HANDOVER", move.from(), move.to(), move.actor(), move.now());
  }

  private static boolean moved(MoveResult result) {
    return MOVED.equals(result.result()) || MOVED_NEEDS_RESCHEDULE.equals(result.result());
  }
}
