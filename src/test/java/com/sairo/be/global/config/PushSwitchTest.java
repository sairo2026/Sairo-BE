package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sairo.be.domain.home.service.PushDeliveryScheduler;
import com.sairo.be.domain.home.service.PushDeliveryService;
import com.sairo.be.domain.migration.service.ImportResultNoticeScheduler;
import com.sairo.be.domain.migration.service.ImportResultNotices;
import com.sairo.be.domain.visit.service.VisitEventNoticeScheduler;
import com.sairo.be.domain.visit.service.VisitEventNotices;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PushSwitchTest {

  private static final Map<String, Class<?>> SWITCHES =
      Map.of(
          "sairo.push.enabled", PushDeliveryScheduler.class,
          "sairo.notification.visit-events.enabled", VisitEventNoticeScheduler.class,
          "sairo.notification.import-result.enabled", ImportResultNoticeScheduler.class);

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withBean(PushDeliveryService.class, () -> mock(PushDeliveryService.class))
          .withBean(VisitEventNotices.class, () -> mock(VisitEventNotices.class))
          .withBean(ImportResultNotices.class, () -> mock(ImportResultNotices.class))
          .withUserConfiguration(
              PushDeliveryScheduler.class,
              VisitEventNoticeScheduler.class,
              ImportResultNoticeScheduler.class);

  @Test
  void 푸시와_알림_작업은_주기_작업과_자기_스위치를_모두_켜야만_돈다() {
    runner
        .withPropertyValues("sairo.batch.enabled=true")
        .run(
            context ->
                SWITCHES.values().forEach(type -> assertThat(context).doesNotHaveBean(type)));
    SWITCHES.forEach(
        (name, type) -> {
          runner
              .withPropertyValues(name + "=true")
              .run(context -> assertThat(context).doesNotHaveBean(type));
          runner
              .withPropertyValues("sairo.batch.enabled=true", name + "=true")
              .run(
                  context ->
                      SWITCHES.forEach(
                          (other, bean) -> {
                            if (other.equals(name)) {
                              assertThat(context).hasSingleBean(bean);
                            } else {
                              assertThat(context).doesNotHaveBean(bean);
                            }
                          }));
        });
  }
}
