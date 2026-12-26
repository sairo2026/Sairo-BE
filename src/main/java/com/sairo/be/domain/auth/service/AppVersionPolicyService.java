package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.dto.response.AppVersionPolicyResponse;
import com.sairo.be.domain.auth.entity.MobilePlatform;
import com.sairo.be.domain.auth.service.MobileProperties.PlatformPolicy;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.support.RequestRateLimiter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class AppVersionPolicyService {

  public static final String SUPPORTED = "SUPPORTED";
  public static final String UPDATE_RECOMMENDED = "UPDATE_RECOMMENDED";
  public static final String UPDATE_REQUIRED = "UPDATE_REQUIRED";

  private static final Pattern BUILD = Pattern.compile("^[0-9]{1,9}$");

  private final MobileProperties properties;
  private final RequestRateLimiter rateLimiter;

  public AppVersionPolicyService(MobileProperties properties, RequestRateLimiter rateLimiter) {
    this.properties = properties;
    this.rateLimiter = rateLimiter;
  }

  public AppVersionPolicyResponse lookup(String platform, String build, String clientIp) {
    rateLimiter.hit(MobileRateLimits.VERSION_POLICY_IP, clientIp);
    List<FieldErrorItem> errors = new ArrayList<>();
    MobilePlatform parsedPlatform = MobilePlatform.parse(platform).orElse(null);
    if (parsedPlatform == null) {
      errors.add(
          new FieldErrorItem(
              "platform",
              platform == null ? FieldErrorCode.REQUIRED : FieldErrorCode.NOT_ALLOWED,
              "platform은 IOS 또는 ANDROID여야 합니다."));
    }
    Integer parsedBuild = parseBuild(build);
    if (parsedBuild == null) {
      errors.add(
          new FieldErrorItem(
              "build",
              build == null ? FieldErrorCode.REQUIRED : FieldErrorCode.INVALID_FORMAT,
              "build는 0 이상의 정수여야 합니다."));
    }
    if (!errors.isEmpty()) {
      throw BusinessException.withFieldErrors(ErrorCode.INVALID_REQUEST, errors);
    }
    return evaluate(properties.policyOf(parsedPlatform), parsedBuild);
  }

  static Integer parseBuild(String build) {
    if (build == null || !BUILD.matcher(build).matches()) {
      return null;
    }
    return Integer.parseInt(build);
  }

  static AppVersionPolicyResponse evaluate(PlatformPolicy policy, int build) {
    String status;
    if (build < policy.minSupportedBuild()) {
      status = UPDATE_REQUIRED;
    } else if (build < policy.recommendedBuild()) {
      status = UPDATE_RECOMMENDED;
    } else {
      status = SUPPORTED;
    }
    return new AppVersionPolicyResponse(
        status,
        policy.minSupportedBuild(),
        policy.recommendedBuild(),
        SUPPORTED.equals(status) ? null : policy.message(),
        policy.storeUrl());
  }
}
