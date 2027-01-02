package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportSessionPolicy {

  private static final Duration WAIT_AT_MOST = Duration.ofHours(24);

  public static final int DEFAULT_MAX_FILES = 200;
  private static final int HIGHEST_MAX_FILES = 1_000;

  private final boolean enabled;
  private final boolean continueEnabled;
  private final int maxFiles;

  public ImportSessionPolicy(
      @Value("${sairo.migration.sessions-enabled:false}") boolean enabled,
      @Value("${sairo.migration.session-continue-enabled:false}") boolean continueEnabled,
      @Value("${sairo.migration.session-max-files:" + DEFAULT_MAX_FILES + "}") int maxFiles) {
    if (maxFiles < 1 || maxFiles > HIGHEST_MAX_FILES) {
      throw new IllegalArgumentException(
          "sairo.migration.session-max-files는 1부터 " + HIGHEST_MAX_FILES + "까지입니다.");
    }
    this.maxFiles = maxFiles;
    this.enabled = enabled;
    this.continueEnabled = enabled && continueEnabled;
  }

  public boolean enabled() {
    return enabled;
  }

  public boolean continueEnabled() {
    return continueEnabled;
  }

  public int maxFiles() {
    return maxFiles;
  }

  public Instant waitingSince(Instant now) {
    return continueEnabled ? now.minus(WAIT_AT_MOST) : null;
  }

  public void requireEnabled() {
    require(enabled);
  }

  public void requireContinueEnabled() {
    require(continueEnabled);
  }

  private static void require(boolean open) {
    if (!open) {
      throw new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
    }
  }
}
