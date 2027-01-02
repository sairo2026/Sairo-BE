package com.sairo.be.global.support;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class WorkEditPolicy {

  private final boolean assignedOnly;

  public WorkEditPolicy(@Value("${sairo.work.assigned-edit-only:false}") boolean assignedOnly) {
    this.assignedOnly = assignedOnly;
  }

  public boolean assignedOnly() {
    return assignedOnly;
  }
}
