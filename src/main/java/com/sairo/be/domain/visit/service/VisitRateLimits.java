package com.sairo.be.domain.visit.service;

import com.sairo.be.global.support.RateLimitRule;
import java.time.Duration;

public final class VisitRateLimits {

  public static final RateLimitRule PUBLIC_LINK_IP =
      RateLimitRule.of("visit-public-link-ip", 120, Duration.ofSeconds(60));
  public static final RateLimitRule PUBLIC_LINK_TOKEN =
      RateLimitRule.of("visit-public-link-token", 60, Duration.ofSeconds(60));

  public static final RateLimitRule PRIVACY_INTAKE_LINK =
      RateLimitRule.of("visit-privacy-intake-link", 3, Duration.ofDays(1));
  public static final RateLimitRule PRIVACY_INTAKE_IP =
      RateLimitRule.of("visit-privacy-intake-ip", 5, Duration.ofHours(1));
  public static final RateLimitRule PRIVACY_STATUS_IP =
      RateLimitRule.of("visit-privacy-status-ip", 30, Duration.ofHours(1));
  public static final RateLimitRule PRIVACY_STATUS_CODE =
      RateLimitRule.of("visit-privacy-status-code", 10, Duration.ofHours(1));
  public static final RateLimitRule GUEST_CONSENT_WRITE_SUBJECT =
      RateLimitRule.of("visit-guest-consent-write-subject", 20, Duration.ofHours(1));
  public static final RateLimitRule REQUEST_SUBMIT_MEMBER =
      RateLimitRule.of("visit-request-submit-member", 20, Duration.ofSeconds(60));

  public static final RateLimitRule APPROVER_SELECT_APPROVAL =
      RateLimitRule.of("visit-approver-select-approval", 10, Duration.ofSeconds(60));

  private VisitRateLimits() {}
}
