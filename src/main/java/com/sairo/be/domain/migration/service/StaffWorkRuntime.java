package com.sairo.be.domain.migration.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class StaffWorkRuntime {

  private final String mode;
  private final boolean batchEnabled;

  public StaffWorkRuntime(
      @Value("${sairo.db.runtime-mode:LEGACY}") String mode,
      @Value("${sairo.batch.enabled:false}") boolean batchEnabled) {
    this.mode = mode;
    this.batchEnabled = batchEnabled;
  }

  public boolean canRunStaffWork() {
    return !"OPERATOR".equals(mode);
  }

  public boolean polls() {
    return "MEMBER".equals(mode) || (canRunStaffWork() && batchEnabled);
  }
}
