package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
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

  @Test
  void 종료_제한시간이_지나면_하던_작업을_멈추고_버린_건수를_남긴다(CapturedOutput output) throws Exception {
    var tasks = new AuthBackgroundTasks("async");
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stopped = new CountDownLatch(2);
    AtomicInteger done = new AtomicInteger();
    for (int i = 0; i < 5; i++) {
      tasks.run(
          "blocked",
          () -> {
            try {
              release.await();
              done.incrementAndGet();
            } catch (InterruptedException e) {
              stopped.countDown();
            }
          });
    }

    tasks.stop();
    assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
    release.countDown();
    TimeUnit.MILLISECONDS.sleep(500);

    assertThat(done).hasValue(0);
    assertThat(output).contains("AUTH_BACKGROUND_DROPPED waiting=3 running=2");
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
