package com.sairo.be.domain.visit.service;

import com.sairo.be.global.port.MemberNoticeJob;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class VisitEventNoticeJob implements MemberNoticeJob {

  private final VisitEventNotices notices;
  private final boolean enabled;

  public VisitEventNoticeJob(
      VisitEventNotices notices,
      @Value("${sairo.notification.visit-events.enabled:false}") boolean enabled) {
    this.notices = notices;
    this.enabled = enabled;
  }

  @Override
  public String name() {
    return "visit-events";
  }

  @Override
  public boolean enabled() {
    return enabled;
  }

  @Override
  public Duration interval() {
    return Duration.ofMinutes(1);
  }

  @Override
  public void run() {
    notices.run();
  }
}
