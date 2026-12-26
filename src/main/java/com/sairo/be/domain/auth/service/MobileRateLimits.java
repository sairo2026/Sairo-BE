package com.sairo.be.domain.auth.service;

import com.sairo.be.global.support.RateLimitRule;
import java.time.Duration;

public final class MobileRateLimits {

  public static final RateLimitRule VERSION_POLICY_IP =
      RateLimitRule.of("mobile-version-policy-ip", 60, Duration.ofSeconds(60));
  public static final RateLimitRule DEVICE_WRITE_USER =
      RateLimitRule.of("mobile-device-write-user", 30, Duration.ofMinutes(10));
  public static final RateLimitRule APP_LOGIN_EXCHANGE_IP =
      RateLimitRule.of("mobile-app-login-exchange-ip", 20, Duration.ofSeconds(60));

  private MobileRateLimits() {}
}
