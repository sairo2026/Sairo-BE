package com.sairo.be.global.support;

import java.util.Collection;
import java.util.TreeSet;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeMembershipLock {

  static final String LOCK_PREFIX = "office-members:";

  private final AdvisoryLock advisoryLock;

  public OfficeMembershipLock(AdvisoryLock advisoryLock) {
    this.advisoryLock = advisoryLock;
  }

  public void lockExclusive(Long officeId) {
    advisoryLock.lockForTransaction(key(officeId));
  }

  public void lockExclusiveAll(Collection<Long> officeIds) {
    for (Long officeId : new TreeSet<>(officeIds)) {
      advisoryLock.lockForTransaction(key(officeId));
    }
  }

  public void lockShared(Long officeId) {
    advisoryLock.lockSharedForTransaction(key(officeId));
  }

  public void lockSharedAll(Collection<Long> officeIds) {
    new TreeSet<>(officeIds).forEach(this::lockShared);
  }

  public boolean tryLockShared(Long officeId) {
    return advisoryLock.tryLockSharedForTransaction(key(officeId));
  }

  static String key(Long officeId) {
    return LOCK_PREFIX + officeId;
  }
}
