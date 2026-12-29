package com.sairo.be.domain.visit.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public final class CobrokeragePolicy {

  private final boolean acceptanceRequired;

  public CobrokeragePolicy(
      @Value("${sairo.visit.cobrokerage-acceptance-enabled:false}") boolean acceptanceRequired) {
    this.acceptanceRequired = acceptanceRequired;
  }

  public boolean acceptanceRequired() {
    return acceptanceRequired;
  }
}
