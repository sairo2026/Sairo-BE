package com.sairo.be.global.port;

import java.time.Instant;

public interface DesignatedWorkMove {

  enum Kind {
    CONTRACT,
    VISIT
  }

  enum Result {
    MOVED,
    MOVED_NEEDS_RESCHEDULE,
    ALREADY_ASSIGNED,
    ASSIGNEE_CHANGED,
    VERSION_CONFLICT,
    CLOSED,
    NOT_FOUND
  }

  record Outcome(Result result, Long version) {}

  record Request(
      long officeId,
      long id,
      Long expectedVersion,
      Long assignmentEventId,
      long fromMembershipId,
      long toMembershipId,
      long actorMembershipId,
      Instant now) {}

  Kind kind();

  boolean accepts(long officeId, long membershipId);

  Outcome move(Request request);
}
