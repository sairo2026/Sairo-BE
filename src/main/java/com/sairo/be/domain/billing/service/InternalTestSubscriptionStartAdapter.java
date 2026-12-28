package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.entity.Subscription;
import com.sairo.be.domain.billing.entity.SubscriptionPlan;
import com.sairo.be.domain.billing.repository.SubscriptionRepository;
import com.sairo.be.domain.office.service.InternalTestSubscriptionStart;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class InternalTestSubscriptionStartAdapter implements InternalTestSubscriptionStart {

  private final SubscriptionRepository subscriptions;

  public InternalTestSubscriptionStartAdapter(SubscriptionRepository subscriptions) {
    this.subscriptions = subscriptions;
  }

  @Override
  public void startPrePayment(long officeId, Instant now) {
    subscriptions.saveAndFlush(Subscription.startPrePayment(officeId, SubscriptionPlan.TEAM, now));
  }
}
