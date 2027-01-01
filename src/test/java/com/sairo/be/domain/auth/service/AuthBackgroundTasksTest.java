package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.sairo.be.domain.auth.entity.EmailVerificationToken;
import com.sairo.be.domain.auth.entity.PasswordResetToken;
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
  void 앞서_멈춘_작업이_끝나지_않았으면_작업자를_새로_만들지_않고_끝난_뒤에_다시_시작한다() {
    var tasks = new AuthBackgroundTasks("async", Duration.ofMillis(300), LONG);
    AtomicBoolean release = new AtomicBoolean();
    run(
        tasks,
        () -> {
          while (!release.get()) {
            LockSupport.parkNanos(1_000_000);
          }
        });
    tasks.stop();

    assertThatThrownBy(tasks::start).isInstanceOf(IllegalStateException.class);
    assertThat(tasks.isRunning()).isFalse();
    assertRateLimited(tasks::reserve);

    release.set(true);
    await().atMost(Duration.ofSeconds(10)).ignoreExceptions().until(() -> restarted(tasks));
    assertThat(takeEverySlot(tasks)).hasSize(AuthBackgroundTasks.CAPACITY);
    tasks.stop();
  }

  private static boolean restarted(AuthBackgroundTasks tasks) {
    tasks.start();
    return tasks.isRunning();
  }

  @Test
  void 모든_자리가_제한시간을_다_써도_문자_보관과_메일_유효시간_안에_끝난다() {
    Duration database = Duration.ofSeconds(20);
    Duration delivery = Duration.ofSeconds(15);
    int rounds = Math.ceilDiv(AuthBackgroundTasks.CAPACITY, AuthBackgroundTasks.THREADS);

    assertThat(database.plus(delivery).multipliedBy(rounds))
        .isLessThan(PasswordResetToken.VALIDITY)
        .isLessThan(EmailVerificationToken.VALIDITY)
        .isLessThan(PhoneVerificationService.RETENTION_WHILE_WAITING);
  }

  @Test
  void 자리가_계속_비지_않으면_오류를_남기고_넉넉히_비면_처음부터_다시_센다(CapturedOutput output) throws Exception {
    var tasks = new AuthBackgroundTasks("async", Duration.ofSeconds(5), Duration.ofSeconds(1));
    List<AuthBackgroundTasks.Slot> slots = takeEverySlot(tasks);
    try {
      TimeUnit.MILLISECONDS.sleep(1_100);
      slots.removeLast().close();
      slots.add(tasks.reserve());
      assertThat(output).doesNotContain("AUTH_BACKGROUND_EXHAUSTED");
      assertRateLimited(tasks::reserve);
      assertThat(output).contains("AUTH_BACKGROUND_EXHAUSTED");

      slots.forEach(AuthBackgroundTasks.Slot::close);
      slots.forEach(AuthBackgroundTasks.Slot::close);
      slots = takeEverySlot(tasks);
      assertThat(slots).hasSize(AuthBackgroundTasks.CAPACITY);
      assertRateLimited(tasks::reserve);
      assertThat(output.getOut().split("AUTH_BACKGROUND_EXHAUSTED", -1)).hasSize(2);
    } finally {
      slots.forEach(AuthBackgroundTasks.Slot::close);
      tasks.stop();
    }
  }

  private static List<AuthBackgroundTasks.Slot> takeEverySlot(AuthBackgroundTasks tasks) {
    List<AuthBackgroundTasks.Slot> slots = new ArrayList<>();
    while (true) {
      try {
        slots.add(tasks.reserve());
      } catch (BusinessException full) {
        return slots;
      }
    }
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
    var tasks = new AuthBackgroundTasks("async", Duration.ofSeconds(1), LONG);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stopped = new CountDownLatch(5);
    AtomicInteger done = new AtomicInteger();
    AuthBackgroundTasks.Slot reserved = tasks.reserve();
    for (int i = 0; i < 8; i++) {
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
    assertThat(output).contains("AUTH_BACKGROUND_DROPPED waiting=3 running=5");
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
