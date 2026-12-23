package com.sairo.be.global.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/** 이 프로세스의 시작 워밍업 요청만 지연 집계에서 빼기 위한 프로세스 고유 표지다. 밖으로 나가는 값이 아니다. */
final class WarmupRequestToken {

  static final String HEADER = "X-Sairo-Warmup-Token";

  private static final String VALUE = newValue();

  private WarmupRequestToken() {}

  static String value() {
    return VALUE;
  }

  static boolean matches(String presented) {
    return presented != null
        && MessageDigest.isEqual(
            presented.getBytes(StandardCharsets.UTF_8), VALUE.getBytes(StandardCharsets.UTF_8));
  }

  private static String newValue() {
    byte[] bytes = new byte[24];
    new SecureRandom().nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }
}
