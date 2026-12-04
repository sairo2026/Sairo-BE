package com.sairo.be.domain.auth.service;

import com.sairo.be.domain.auth.repository.AccessContextQueryRepository;
import com.sairo.be.global.port.OfficeReturnPeriod;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class OfficeReturnPeriodLookup implements OfficeReturnPeriod {
  private final AccessContextQueryRepository queryRepository;

  public OfficeReturnPeriodLookup(AccessContextQueryRepository queryRepository) {
    this.queryRepository = queryRepository;
  }

  @Override
  public Optional<Instant> deadline(Long officeId) {
    return queryRepository
        .findSubscription(officeId)
        .filter(subscription -> "ENDED".equals(subscription.status()))
        .map(
            subscription ->
                subscription.endedAt() == null
                    ? Instant.MIN
                    : subscription.endedAt().plus(AccessContextService.RETURN_PERIOD));
  }
}
