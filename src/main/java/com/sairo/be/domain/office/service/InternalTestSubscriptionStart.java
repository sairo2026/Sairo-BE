package com.sairo.be.domain.office.service;

import java.time.Instant;

public interface InternalTestSubscriptionStart {
  void startPrePayment(long officeId, Instant now);
}
