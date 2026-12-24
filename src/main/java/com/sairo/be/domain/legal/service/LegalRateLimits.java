package com.sairo.be.domain.legal.service;

import com.sairo.be.global.support.RateLimitRule;
import java.time.Duration;

public final class LegalRateLimits {

  public static final RateLimitRule PUBLIC_COMPANY_INFO_IP =
      RateLimitRule.of("legal-public-company-info-ip", 60, Duration.ofSeconds(60));

  public static final RateLimitRule POLICY_DOCUMENTS_IP =
      RateLimitRule.of("legal-policy-documents-ip", 60, Duration.ofSeconds(60));

  public static final RateLimitRule LEGAL_NOTICE_CATALOG_IP =
      RateLimitRule.of("legal-notice-catalog-ip", 60, Duration.ofSeconds(60));

  public static final RateLimitRule LEGAL_NOTICE_CONFIRM_USER =
      RateLimitRule.of("legal-notice-confirm-user", 30, Duration.ofSeconds(60));

  private LegalRateLimits() {}
}
