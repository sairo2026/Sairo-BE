package com.sairo.be.domain.auth.entity;

import java.util.Optional;

public enum MobilePlatform {
  IOS,
  ANDROID;

  public static Optional<MobilePlatform> parse(String value) {
    if (value == null) {
      return Optional.empty();
    }
    for (MobilePlatform platform : values()) {
      if (platform.name().equals(value)) {
        return Optional.of(platform);
      }
    }
    return Optional.empty();
  }
}
