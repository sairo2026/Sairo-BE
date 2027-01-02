package com.sairo.be.domain.home.service;

import com.sairo.be.global.port.MemberNoticeJob;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class PushDeliveryJob implements MemberNoticeJob {

  private final PushDeliveryService service;
  private final boolean enabled;

  public PushDeliveryJob(
      PushDeliveryService service, @Value("${sairo.push.enabled:false}") boolean enabled) {
    this.service = service;
    this.enabled = enabled;
  }

  @Override
  public String name() {
    return "push";
  }

  @Override
  public boolean enabled() {
    return enabled;
  }

  @Override
  public Duration interval() {
    return Duration.ofSeconds(15);
  }

  @Override
  public void run() {
    service.run();
  }

  @Override
  public void stop() {
    service.stop();
  }
}
