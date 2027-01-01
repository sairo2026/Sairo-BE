package com.sairo.be.domain.billing.service;

import com.sairo.be.domain.billing.repository.BillingQueryRepository;
import com.sairo.be.global.port.OfficeOverdueInvoice;
import java.time.Clock;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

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
  @Transactional(readOnly = true)
  public State state(Long officeId) {
    return State.valueOf(queryRepository.overdueState(officeId, clock.instant()));
  }
}
