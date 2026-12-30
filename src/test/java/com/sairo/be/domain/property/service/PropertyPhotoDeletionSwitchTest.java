package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository;
import com.sairo.be.global.port.ObjectStorage;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PropertyPhotoDeletionSwitchTest {

  private static final String RETRY = "sairo.property-photo-deletion-retry-enabled=true";

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withBean(
              PropertyPhotoDeletionRepository.class,
              () -> mock(PropertyPhotoDeletionRepository.class))
          .withBean(ObjectStorage.class, () -> mock(ObjectStorage.class))
          .withUserConfiguration(PropertyPhotoDeletionScheduler.class);

  @Test
  void 사진_삭제_재시도는_주기_작업과_전용_설정을_모두_켜야_돈다() {
    runner
        .withPropertyValues("sairo.batch.enabled=true")
        .run(context -> assertThat(context).doesNotHaveBean(PropertyPhotoDeletionScheduler.class));
    runner
        .withPropertyValues("sairo.batch.enabled=false", RETRY)
        .run(context -> assertThat(context).doesNotHaveBean(PropertyPhotoDeletionScheduler.class));
    runner
        .withPropertyValues("sairo.batch.enabled=true", RETRY)
        .run(context -> assertThat(context).hasSingleBean(PropertyPhotoDeletionScheduler.class));
  }
}
