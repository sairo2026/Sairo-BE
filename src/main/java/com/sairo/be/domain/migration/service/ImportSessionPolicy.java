package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportSessionPolicy {

  private final boolean enabled;

  public ImportSessionPolicy(@Value("${sairo.migration.sessions-enabled:false}") boolean enabled) {
    this.enabled = enabled;
  }

  public boolean enabled() {
    return enabled;
  }

  public void requireEnabled() {
    if (!enabled) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
