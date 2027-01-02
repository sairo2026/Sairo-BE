package com.sairo.be.domain.customer.service;

import com.sairo.be.global.support.AdvisoryLock;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class GuestEmailSendLock {

  private final AdvisoryLock advisoryLock;

  public GuestEmailSendLock(AdvisoryLock advisoryLock) {
    this.advisoryLock = advisoryLock;
  }

  public <T> T withShortWait(Supplier<T> work, Supplier<? extends RuntimeException> waitedTooLong) {
    return advisoryLock.withShortWait(work, waitedTooLong);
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
