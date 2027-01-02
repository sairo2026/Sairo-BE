package com.sairo.be.global.support;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class TaskKinds {

  private static final String SITE_VISIT = "SITE_VISIT";

  private final boolean siteVisitEnabled;

  public TaskKinds(@Value("${sairo.task.site-visit-kind-enabled:false}") boolean siteVisitEnabled) {
    this.siteVisitEnabled = siteVisitEnabled;
  }

  public boolean siteVisitEnabled() {
    return siteVisitEnabled;
  }

  public String shown(String kind) {
    return SITE_VISIT.equals(kind) && !siteVisitEnabled ? null : kind;
  }
}
