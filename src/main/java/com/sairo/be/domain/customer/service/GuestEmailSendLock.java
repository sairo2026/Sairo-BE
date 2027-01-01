package com.sairo.be.domain.customer.service;

import com.sairo.be.global.support.AdvisoryLock;
import org.springframework.stereotype.Component;

@Component
public class GuestEmailSendLock {

  private final AdvisoryLock advisoryLock;

  public GuestEmailSendLock(AdvisoryLock advisoryLock) {
    this.advisoryLock = advisoryLock;
  }

  public boolean tryHoldToStartSending(Long officeId) {
    return advisoryLock.tryLockSharedForTransaction(key(officeId));
  }

  public void holdToChangeRefusal(Long officeId) {
    advisoryLock.lockForTransaction(key(officeId));
  }

  private static String key(Long officeId) {
    return "privacy:guest-email-send:" + officeId;
  }
}
