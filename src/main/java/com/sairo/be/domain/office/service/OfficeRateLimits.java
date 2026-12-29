package com.sairo.be.domain.office.service;

import com.sairo.be.global.support.RateLimitRule;
import java.time.Duration;

public final class OfficeRateLimits {

  public static final RateLimitRule SEARCH_USER =
      RateLimitRule.of("office-search-user", 30, Duration.ofMinutes(1));
  public static final RateLimitRule SUGGEST_USER =
      RateLimitRule.of("office-suggest-user", 60, Duration.ofMinutes(1));
  public static final RateLimitRule NUMBER_SEARCH_USER =
      RateLimitRule.of("office-number-search-user", 10, Duration.ofMinutes(10));
  public static final RateLimitRule LOOKUP_USER =
      RateLimitRule.of("office-lookup-user", 10, Duration.ofMinutes(10));

  public static final RateLimitRule REGISTRATION_ATTEMPT_USER =
      RateLimitRule.of("office-registration-attempt-user", 10, Duration.ofMinutes(10));

  public static final RateLimitRule MEMBERSHIP_APPLY_USER =
      RateLimitRule.of("membership-apply-user", 30, Duration.ofMinutes(10));

  public static final RateLimitRule INVITE_OFFICE =
      RateLimitRule.of("membership-invite-office", 30, Duration.ofHours(1));
  public static final RateLimitRule INVITE_ADDRESS =
      RateLimitRule.of("membership-invite-address", 5, Duration.ofHours(1));

  private OfficeRateLimits() {}
}
