package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.global.port.OfficeOverdueInvoice;
import java.time.Clock;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeOverdueInvoiceLookup implements OfficeOverdueInvoice {

  private final BillingQueryRepository queryRepository;
  private final Clock clock;

  public OfficeOverdueInvoiceLookup(BillingQueryRepository queryRepository, Clock clock) {
    this.queryRepository = queryRepository;
    this.clock = clock;
  }

  @Override
  public State state(Long officeId) {
    if (queryRepository.hasInProgressPayment(officeId)) {
      return State.UNDETERMINED;
    }
    return queryRepository.hasOverdueInvoice(officeId, clock.instant()) ? State.UNPAID : State.NONE;
  }
}
