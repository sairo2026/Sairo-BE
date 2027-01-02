package com.sairo.be.domain.visit.service;

import com.sairo.be.global.support.CustomerScheduleLock;

public final class ScheduleLockKeys {

  private ScheduleLockKeys() {}

  public static String manager(Long officeId, Long membershipId) {
    return "visit:" + officeId + ":manager:" + membershipId;
  }

  public static String customer(Long officeId, Long finalCustomerId) {
    return CustomerScheduleLock.key(officeId, finalCustomerId);
  }

  public static String property(Long propertyOfficeId, Long propertyId) {
    return "visit:" + propertyOfficeId + ":property:" + propertyId;
  }
}
