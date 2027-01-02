package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sairo.be.domain.home.service.PushDeliveryJob;
import com.sairo.be.domain.home.service.PushDeliveryService;
import com.sairo.be.domain.migration.service.ImportResultNoticeJob;
import com.sairo.be.domain.migration.service.ImportResultNotices;
import com.sairo.be.domain.visit.service.VisitEventNoticeJob;
import com.sairo.be.domain.visit.service.VisitEventNotices;
import com.sairo.be.global.support.MemberNoticeWorker;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

class MemberNoticeWiringTest {

  private static final String PUSH = "SAIRO_PUSH_ENABLED";
  private static final String VISIT = "SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED";
  private static final String IMPORT = "SAIRO_NOTIFICATION_IMPORT_RESULT_ENABLED";

  private static List<String> jobsWith(String mode, String batch, String... switches) {
    Map<String, Object> environment = new HashMap<>();
    environment.put("SAIRO_DB_RUNTIME_MODE", mode);
    environment.put("SAIRO_BATCH_ENABLED", batch);
    for (String name : switches) {
      environment.put(name, "true");
    }
    List<String> running = new java.util.ArrayList<>();
    new ApplicationContextRunner()
        .withInitializer(
            context ->
                context
                    .getEnvironment()
                    .getPropertySources()
                    .addFirst(new SystemEnvironmentPropertySource("server", environment)))
        .withBean(Clock.class, Clock::systemUTC)
        .withBean(JdbcTemplate.class, () -> new JdbcTemplate(mock(DataSource.class)))
        .withBean(PushDeliveryService.class, () -> mock(PushDeliveryService.class))
        .withBean(VisitEventNotices.class, () -> mock(VisitEventNotices.class))
        .withBean(ImportResultNotices.class, () -> mock(ImportResultNotices.class))
        .withUserConfiguration(
            PushDeliveryJob.class,
            VisitEventNoticeJob.class,
            ImportResultNoticeJob.class,
            MemberNoticeWorker.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              MemberNoticeWorker worker = context.getBean(MemberNoticeWorker.class);
              worker.start();
              running.addAll(worker.running());
            });
    return running;
  }

  @Test
  void 운영과_같은_회원_서버_값이면_켠_작업이_모두_돈다() {
    assertThat(jobsWith("MEMBER", "false", PUSH, VISIT, IMPORT))
        .containsExactlyInAnyOrder("push", "visit-events", "import-result");
    assertThat(jobsWith("MEMBER", "false", PUSH)).containsExactly("push");
    assertThat(jobsWith("MEMBER", "false", VISIT)).containsExactly("visit-events");
    assertThat(jobsWith("MEMBER", "false", IMPORT)).containsExactly("import-result");
  }

  @Test
  void 운영_서버에서는_스위치를_켜도_돌지_않는다() {
    assertThat(jobsWith("OPERATOR", "true", PUSH, VISIT, IMPORT)).isEmpty();
  }

  @Test
  void 스위치를_켜지_않으면_어느_서버에서도_돌지_않는다() {
    assertThat(jobsWith("MEMBER", "false")).isEmpty();
    assertThat(jobsWith("OPERATOR", "true")).isEmpty();
    assertThat(jobsWith("LEGACY", "true")).isEmpty();
  }

  @Test
  void 서버를_나누지_않은_곳은_주기_작업을_켠_때만_돈다() {
    assertThat(jobsWith("LEGACY", "true", PUSH)).containsExactly("push");
    assertThat(jobsWith("LEGACY", "false", PUSH)).isEmpty();
  }
}
