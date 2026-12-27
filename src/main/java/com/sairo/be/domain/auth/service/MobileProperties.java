package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.entity.MobilePlatform;
import java.net.URI;
import java.net.URISyntaxException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "sairo.mobile")
public record MobileProperties(
    @DefaultValue PlatformPolicy ios,
    @DefaultValue PlatformPolicy android,
    @DefaultValue("10") int maxDevicesPerUser,
    @DefaultValue("false") boolean deviceRegistrationEnabled) {

  static final int MAX_DEVICES_CEILING = 50;

  public MobileProperties {
    if (maxDevicesPerUser < 1 || maxDevicesPerUser > MAX_DEVICES_CEILING) {
      throw new IllegalArgumentException(
          "sairo.mobile.max-devices-per-user는 1 이상 " + MAX_DEVICES_CEILING + " 이하여야 합니다.");
    }
  }

  public static MobileProperties defaults() {
    return new MobileProperties(
        new PlatformPolicy(0, 0, null, null), new PlatformPolicy(0, 0, null, null), 10, false);
  }

  public PlatformPolicy policyOf(MobilePlatform platform) {
    return platform == MobilePlatform.IOS ? ios : android;
  }

  public record PlatformPolicy(
      @DefaultValue("0") int minSupportedBuild,
      @DefaultValue("0") int recommendedBuild,
      String message,
      String storeUrl) {

    static final int BUILD_CEILING = 999_999_999;
    static final int MESSAGE_MAX = 200;
    static final int STORE_URL_MAX = 300;

    public PlatformPolicy {
      if (minSupportedBuild < 0 || minSupportedBuild > BUILD_CEILING) {
        throw new IllegalArgumentException("sairo.mobile의 min-supported-build가 범위를 벗어났습니다.");
      }
      if (recommendedBuild < 0 || recommendedBuild > BUILD_CEILING) {
        throw new IllegalArgumentException("sairo.mobile의 recommended-build가 범위를 벗어났습니다.");
      }
      recommendedBuild = Math.max(recommendedBuild, minSupportedBuild);
      message = message == null || message.isBlank() ? null : message.strip();
      if (message != null && (message.length() > MESSAGE_MAX || hasControlCharacter(message))) {
        throw new IllegalArgumentException("sairo.mobile의 message가 올바르지 않습니다.");
      }
      storeUrl = storeUrl == null || storeUrl.isBlank() ? null : storeUrl.strip();
      if (storeUrl != null && !isHttpsUrl(storeUrl)) {
        throw new IllegalArgumentException("sairo.mobile의 store-url은 https 주소여야 합니다.");
      }
    }

    private static boolean hasControlCharacter(String value) {
      return value.chars().anyMatch(Character::isISOControl);
    }

    private static boolean isHttpsUrl(String value) {
      if (value.length() > STORE_URL_MAX || value.chars().anyMatch(Character::isWhitespace)) {
        return false;
      }
      try {
        URI uri = new URI(value);
        return "https".equals(uri.getScheme())
            && uri.getHost() != null
            && uri.getUserInfo() == null
            && uri.getFragment() == null;
      } catch (URISyntaxException e) {
        return false;
      }
    }
  }
}
