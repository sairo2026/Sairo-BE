package com.sairo.be.demo.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.demo.repository.DemoIdentityRepository;
import com.sairo.be.domain.ops.service.TotpService;
import com.sairo.be.global.support.TextCipher;
import java.time.Clock;
import org.junit.jupiter.api.Test;

class DemoIdentitySeederDatabaseGuardTest {

  private final DemoIdentityRepository repository = mock(DemoIdentityRepository.class);

  private DemoIdentitySeeder seeder(String marker) {
    return new DemoIdentitySeeder(
        repository,
        mock(TotpService.class),
        mock(TextCipher.class),
        mock(TextCipher.class),
        marker);
  }

  @Test
  void 시연_표지가_없는_데이터베이스에는_아무것도_쓰지_않는다() {
    when(repository.currentDatabase()).thenReturn("sairo");

    assertThatThrownBy(() -> seeder("demo").ensure(DemoTimeline.of(Clock.systemUTC())))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("not a demo database");

    verify(repository, never())
        .insertOperator(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
  }
}
