package com.sairo.be.domain.migration.service;

import com.sairo.be.global.port.MemberNoticeJob;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class ImportResultNoticeJob implements MemberNoticeJob {

  private final ImportResultNotices notices;
  private final boolean enabled;

  public ImportResultNoticeJob(
      ImportResultNotices notices,
      @Value("${sairo.notification.import-result.enabled:false}") boolean enabled) {
    this.notices = notices;
    this.enabled = enabled;
  }

  @Override
  public String name() {
    return "import-result";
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
    notices.tellSessions();
  }
}
