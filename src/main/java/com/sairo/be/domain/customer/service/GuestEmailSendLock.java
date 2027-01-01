package com.sairo.be.domain.customer.service;

import com.sairo.be.global.support.AdvisoryLock;
import java.time.Duration;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class GuestEmailSendLock {

  private static final Duration MAX_WAIT = Duration.ofSeconds(1);

  private final AdvisoryLock advisoryLock;

  public GuestEmailSendLock(AdvisoryLock advisoryLock) {
    this.advisoryLock = advisoryLock;
  }

  public void limitWait() {
    advisoryLock.limitWaitForTransaction(MAX_WAIT);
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
