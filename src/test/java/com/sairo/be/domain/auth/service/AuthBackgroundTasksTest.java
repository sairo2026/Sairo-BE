package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AuthBackgroundTasksTest {

  @Test
  void 작업이_실패해도_요청한_쪽에는_알리지_않는다() {
    var tasks = new AuthBackgroundTasks("sync");

    assertThatCode(
            () ->
                tasks.run(
                    "failing",
                    () -> {
                      throw new IllegalStateException("발송 실패");
                    }))
        .doesNotThrowAnyException();
  }

  @Test
  void 대기열이_가득_차도_요청한_쪽은_기다리지_않고_같은_결과를_받는다() throws Exception {
    var tasks = new AuthBackgroundTasks("async");
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger done = new AtomicInteger();

    assertThatCode(
            () -> {
              for (int i = 0; i < 300; i++) {
                tasks.run(
                    "blocked",
                    () -> {
                      awaitQuietly(release);
                      done.incrementAndGet();
                    });
              }
            })
        .doesNotThrowAnyException();
    assertThat(done).hasValue(0);

    release.countDown();
    tasks.stop();
    assertThat(done).hasValue(202);
    assertThat(tasks.isRunning()).isFalse();
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
