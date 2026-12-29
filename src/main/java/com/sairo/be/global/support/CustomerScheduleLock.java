package com.sairo.be.global.support;

public final class CustomerScheduleLock {

  private CustomerScheduleLock() {}

  public static String key(Long officeId, Long finalCustomerId) {
    return "visit:" + officeId + ":customer:" + finalCustomerId;
  }
}
