package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class ExportJobSchedulerTest {

  @Test
  @Timeout(60)
  void 오래_걸리는_내보내기가_다른_배치의_실행을_막지_않는다() throws Exception {
    ExportGenerationService generation = mock();
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              started.countDown();
              release.await(30, TimeUnit.SECONDS);
              return 1;
            })
        .when(generation)
        .generatePending();
    ExportJobScheduler scheduler = new ExportJobScheduler(generation, mock());
    try {
      scheduler.generatePending();
      assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
      scheduler.generatePending();
      verify(generation, times(1)).generatePending();
    } finally {
      release.countDown();
      scheduler.destroy();
    }
    verify(generation, timeout(10_000).times(1)).generatePending();
  }
}
