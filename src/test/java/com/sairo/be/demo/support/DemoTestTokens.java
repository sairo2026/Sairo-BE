package com.sairo.be.demo.support;

import java.security.SecureRandom;
import java.util.Base64;

public final class DemoTestTokens {

  private static final SecureRandom RANDOM = new SecureRandom();

  private DemoTestTokens() {}

  public static String random() {
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
