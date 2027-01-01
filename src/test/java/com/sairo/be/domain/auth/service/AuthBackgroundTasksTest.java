package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class AuthBackgroundTasksTest {

  private static final Duration LONG = Duration.ofMinutes(5);

  @Test
  void 작업이_실패해도_요청한_쪽에는_알리지_않는다() {
    var tasks = new AuthBackgroundTasks("sync");

    assertThatCode(
            () ->
                run(
                    tasks,
                    () -> {
                      throw new IllegalStateException("발송 실패");
                    }))
        .doesNotThrowAnyException();
  }

  @Test
  void 자리가_없으면_접수하지_않고_다시_요청하게_하며_접수한_일은_하나도_버리지_않는다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async");
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger done = new AtomicInteger();
    int accepted = 0;
    int refused = 0;
    for (int i = 0; i < 300; i++) {
      try {
        run(
            tasks,
            () -> {
              awaitQuietly(release);
              done.incrementAndGet();
            });
        accepted++;
      } catch (BusinessException e) {
        assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
        assertThat(e.getDetails()).containsEntry("retryAfterSeconds", 30L);
        refused++;
      }
    }
    assertThat(accepted).isEqualTo(AuthBackgroundTasks.CAPACITY);
    assertThat(refused).isEqualTo(300 - AuthBackgroundTasks.CAPACITY);

    release.countDown();
    tasks.stop();
    assertThat(done).hasValue(accepted);
    assertThat(tasks.isRunning()).isFalse();
    assertThat(output).contains("AUTH_BACKGROUND_FULL").doesNotContain("AUTH_BACKGROUND_DROPPED");
  }

  @Test
  void 쓰지_않은_자리와_실패한_일의_자리는_돌려준다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async");
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY * 2; i++) {
      tasks.reserve().close();
    }
    CountDownLatch failed = new CountDownLatch(AuthBackgroundTasks.CAPACITY);
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
      run(
          tasks,
          () -> {
            failed.countDown();
            throw new IllegalStateException("발송 실패");
          });
    }
    awaitQuietly(failed);
    tasks.stop();

    assertThat(tasks.isRunning()).isFalse();
    assertThat(failed.getCount()).isZero();
    assertThat(output).doesNotContain("AUTH_BACKGROUND_DROPPED");
  }

  @Test
  void 종료를_시작하면_잡아_둔_자리의_일까지_마치고_새_일은_받지_않는다() throws Exception {
    var tasks = new AuthBackgroundTasks("async");
    AtomicInteger done = new AtomicInteger();
    AuthBackgroundTasks.Slot reserved = tasks.reserve();
    Thread stopping = new Thread(tasks::stop);
    stopping.start();
    for (int i = 0; i < 100 && accepts(tasks); i++) {
      TimeUnit.MILLISECONDS.sleep(50);
    }

    assertRateLimited(tasks::reserve);
    reserved.run("late", done::incrementAndGet);
    reserved.close();
    stopping.join(10_000);

    assertThat(stopping.isAlive()).isFalse();
    assertThat(done).hasValue(1);
  }

  @Test
  void 멈췄다가_다시_시작하면_자리를_모두_되찾아_다시_접수한다() {
    for (String mode : List.of("sync", "async")) {
      var tasks = new AuthBackgroundTasks(mode);
      AtomicInteger done = new AtomicInteger();
      tasks.start();
      tasks.stop();
      assertRateLimited(tasks::reserve);

      tasks.start();
      assertThat(tasks.isRunning()).isTrue();
      for (int i = 0; i < 10; i++) {
        run(tasks, done::incrementAndGet);
      }
      tasks.stop();

      assertThat(done).as(mode).hasValue(10);
    }
  }

  @Test
  void 오래_멈춘_발송은_끊어서_자리를_돌려받고_오류를_남긴다(CapturedOutput output) throws Exception {
    var tasks =
        new AuthBackgroundTasks(
            "async", Duration.ofSeconds(5), Duration.ofMillis(300), Duration.ofMillis(100));
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 4; i++) {
      run(
          tasks,
          () -> {
            try {
              never.await();
            } catch (InterruptedException e) {
              throw new IllegalStateException(e);
            }
          });
    }
    CountDownLatch later = new CountDownLatch(1);
    run(tasks, later::countDown);

    assertThat(later.await(10, TimeUnit.SECONDS)).isTrue();
    tasks.stop();
    assertThat(output)
        .contains("AUTH_BACKGROUND_STUCK task=test", "AUTH_BACKGROUND_FAILED task=test")
        .doesNotContain("AUTH_BACKGROUND_DROPPED");
  }

  @Test
  void 끊을_수_없이_멈춘_발송이_있어도_다른_발송은_계속된다() throws Exception {
    var tasks =
        new AuthBackgroundTasks(
            "async", Duration.ofSeconds(5), Duration.ofMillis(300), Duration.ofMillis(100));
    AtomicBoolean release = new AtomicBoolean();
    for (int i = 0; i < 4; i++) {
      run(
          tasks,
          () -> {
            while (!release.get()) {
              LockSupport.parkNanos(1_000_000);
            }
          });
    }
    CountDownLatch later = new CountDownLatch(20);
    for (int i = 0; i < 20; i++) {
      run(tasks, later::countDown);
    }

    assertThat(later.await(10, TimeUnit.SECONDS)).isTrue();
    release.set(true);
    tasks.stop();
    assertThat(tasks.isRunning()).isFalse();
  }

  @Test
  void 발송이_밀리면_작업자를_늘려_뒤의_요청을_처리한다() throws Exception {
    var tasks =
        new AuthBackgroundTasks("async", Duration.ofSeconds(5), LONG, Duration.ofMillis(100));
    CountDownLatch release = new CountDownLatch(1);
    for (int i = 0; i < 2; i++) {
      run(tasks, () -> awaitQuietly(release));
    }
    CountDownLatch later = new CountDownLatch(1);
    run(tasks, later::countDown);

    assertThat(later.await(10, TimeUnit.SECONDS)).isTrue();
    release.countDown();
    tasks.stop();
  }

  @Test
  void 자리가_계속_비지_않으면_오류를_남긴다(CapturedOutput output) throws Exception {
    var tasks =
        new AuthBackgroundTasks("async", Duration.ofSeconds(5), LONG, Duration.ofMillis(100));
    List<AuthBackgroundTasks.Slot> slots = new ArrayList<>();
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
      slots.add(tasks.reserve());
    }
    for (int i = 0; i < 100 && !output.getOut().contains("AUTH_BACKGROUND_EXHAUSTED"); i++) {
      TimeUnit.MILLISECONDS.sleep(50);
    }
    slots.forEach(AuthBackgroundTasks.Slot::close);
    slots.forEach(AuthBackgroundTasks.Slot::close);

    assertThat(output).contains("AUTH_BACKGROUND_EXHAUSTED");
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
      tasks.reserve();
    }
    assertRateLimited(tasks::reserve);
  }

  @Test
  void 작업이_심각한_오류로_끝나도_자리는_돌아온다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async");
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
      run(
          tasks,
          () -> {
            throw new NoClassDefFoundError("없는 클래스");
          });
    }
    tasks.stop();

    assertThat(output)
        .contains("AUTH_BACKGROUND_FAILED task=test reason=NoClassDefFoundError")
        .doesNotContain("AUTH_BACKGROUND_DROPPED");
  }

  @Test
  void 종료_제한시간이_지나면_하던_작업을_멈추고_버린_건수를_남기며_그_뒤_일은_접수하지_않는다(CapturedOutput output) throws Exception {
    var tasks = new AuthBackgroundTasks("async", Duration.ofSeconds(1), LONG, LONG);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stopped = new CountDownLatch(8);
    AtomicInteger done = new AtomicInteger();
    AuthBackgroundTasks.Slot reserved = tasks.reserve();
    for (int i = 0; i < 11; i++) {
      run(
          tasks,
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
    assertThat(output).contains("AUTH_BACKGROUND_DROPPED waiting=3 running=8");
    assertRateLimited(() -> reserved.run("late", done::incrementAndGet));
  }

  private static void run(AuthBackgroundTasks tasks, Runnable task) {
    try (AuthBackgroundTasks.Slot slot = tasks.reserve()) {
      slot.run("test", task);
    }
  }

  private static boolean accepts(AuthBackgroundTasks tasks) {
    try {
      tasks.reserve().close();
      return true;
    } catch (BusinessException e) {
      return false;
    }
  }

  private static void assertRateLimited(ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
