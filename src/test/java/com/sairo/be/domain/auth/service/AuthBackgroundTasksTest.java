package com.sairo.be.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.sairo.be.domain.home.service.ApplicationMailFeedbackStore;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.transaction.annotation.Transactional;

@ExtendWith(OutputCaptureExtension.class)
class AuthBackgroundTasksTest {

  private static final Duration LONG = Duration.ofMinutes(5);

  @Test
  void 한_건의_최악_시간은_종료에_주어진_시간과_다시_받기_간격보다_짧다() throws Exception {
    Duration database =
        Duration.ofSeconds(
            Math.max(
                transactionLimit(PasswordResetTokenIssuer.class, "issueToken"),
                transactionLimit(EmailVerificationTokenIssuer.class, "issueRecovery")));
    Duration feedback =
        Duration.ofSeconds(
            transactionLimit(ApplicationMailFeedbackStore.class, "reserve")
                + transactionLimit(ApplicationMailFeedbackStore.class, "complete"));
    Duration worst = AuthBackgroundTasks.TASK_LIMIT.plus(database).plus(feedback);
    Duration webServerStop =
        setting("src/main/resources/application-prod.yml", "timeout-per-shutdown-phase");
    Duration containerStop = setting("deploy/docker-compose.prod.yml", "stop_grace_period");

    assertThat(worst).isLessThanOrEqualTo(AuthBackgroundTasks.STOP_WAIT);
    assertThat(new AuthBackgroundTasks("async").getPhase())
        .isEqualTo(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
    assertThat(AuthBackgroundTasks.STOP_WAIT).isLessThan(webServerStop);
    assertThat(webServerStop.plusSeconds(30)).isLessThan(containerStop);
    assertThat(worst.plusSeconds(10)).isLessThan(AuthRateLimits.RESEND_INTERVAL);
  }

  @Test
  void 발송이_모두_DB를_잡아도_회원_서버의_연결_절반은_남는다() throws Exception {
    Matcher matcher =
        Pattern.compile("(?m)^\\s*write_runtime_env .* MEMBER .* (\\d+) \\d+$")
            .matcher(Files.readString(Path.of("deploy/deploy.sh")));
    assertThat(matcher.find()).isTrue();

    assertThat(AuthBackgroundTasks.CAPACITY * 2)
        .isLessThanOrEqualTo(Integer.parseInt(matcher.group(1)));
  }

  @Test
  void 종료는_웹_서버와_나란히_기다리고_접수한_일이_끝난_뒤에만_끝났다고_알린다() throws Exception {
    var tasks = new AuthBackgroundTasks("async");
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch stopped = new CountDownLatch(1);
    try {
      run(tasks, () -> awaitQuietly(release));
      tasks.stop(stopped::countDown);

      assertThat(tasks.isRunning()).isFalse();
      assertRateLimited(tasks::reserve);
      assertThat(stopped.await(300, TimeUnit.MILLISECONDS)).isFalse();
    } finally {
      release.countDown();
    }
    assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
  }

  private static int transactionLimit(Class<?> type, String method) {
    return Arrays.stream(type.getMethods())
        .filter(found -> found.getName().equals(method) && !found.isBridge())
        .mapToInt(found -> found.getAnnotation(Transactional.class).timeout())
        .filter(seconds -> seconds > 0)
        .findFirst()
        .orElseThrow();
  }

  private static Duration setting(String file, String name) throws Exception {
    Matcher matcher =
        Pattern.compile("(?m)^\\s*" + name + ": (\\d+)s\\s*$")
            .matcher(Files.readString(Path.of(file)));
    assertThat(matcher.find()).as(name).isTrue();
    return Duration.ofSeconds(Long.parseLong(matcher.group(1)));
  }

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
  void 자리_수만큼_바로_시작하고_넘치면_다시_요청하게_하며_접수한_일은_종료_때도_모두_마친다(CapturedOutput output) throws Exception {
    var tasks = new AuthBackgroundTasks("async");
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch started = new CountDownLatch(AuthBackgroundTasks.CAPACITY);
    AtomicInteger done = new AtomicInteger();
    try {
      for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
        run(
            tasks,
            () -> {
              started.countDown();
              awaitQuietly(release);
              done.incrementAndGet();
            });
      }
      assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(tasks::reserve)
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
                assertThat(e.getDetails()).containsEntry("retryAfterSeconds", 30L);
              });
    } finally {
      release.countDown();
      tasks.stop();
    }

    assertThat(done).hasValue(AuthBackgroundTasks.CAPACITY);
    assertThat(tasks.isRunning()).isFalse();
    assertThat(output).contains("AUTH_BACKGROUND_FULL").doesNotContain("AUTH_BACKGROUND_DROPPED");
  }

  @Test
  void 쓰지_않은_자리와_실패한_일의_자리는_한_번만_돌려준다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async");
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY * 2; i++) {
      var slot = tasks.reserve();
      slot.close();
      slot.close();
    }
    for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
      boolean fatal = i % 2 == 0;
      run(
          tasks,
          () -> {
            if (fatal) {
              throw new NoClassDefFoundError("없는 클래스");
            }
            throw new IllegalStateException("발송 실패");
          });
    }

    awaitEverySlot(tasks);
    assertThat(output)
        .contains("reason=NoClassDefFoundError", "reason=IllegalStateException")
        .doesNotContain("AUTH_BACKGROUND_TIMEOUT");
  }

  @Test
  void 종료를_시작하면_자리만_잡아_둔_요청도_시작하지_않고_거절하며_다시_시작하면_받는다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async", LONG, LONG, LONG);
    AtomicInteger done = new AtomicInteger();
    try (AuthBackgroundTasks.Slot reserved = tasks.reserve()) {
      tasks.stop();

      assertRateLimited(tasks::reserve);
      assertThatThrownBy(() -> reserved.run("late", done::incrementAndGet))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> {
                assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
                assertThat(e.getDetails())
                    .containsEntry("retryAfterSeconds", AuthRateLimits.RESEND_INTERVAL.toSeconds());
              });
    }
    assertThat(output).doesNotContain("AUTH_BACKGROUND_DROPPED");

    tasks.start();
    assertThat(tasks.isRunning()).isTrue();
    awaitEverySlot(tasks);
    assertThat(done).hasValue(0);
  }

  @Test
  void 종료_대기가_끝난_뒤에는_잡아_둔_자리로도_새_발송을_시작하지_않는다() {
    var tasks = new AuthBackgroundTasks("async", LONG, Duration.ofMillis(300), LONG);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger late = new AtomicInteger();
    try (AuthBackgroundTasks.Slot reserved = tasks.reserve()) {
      run(tasks, () -> awaitQuietly(release));
      tasks.stop();

      assertRateLimited(() -> reserved.run("late", late::incrementAndGet));
    } finally {
      release.countDown();
    }
    tasks.start();
    awaitEverySlot(tasks);
    assertThat(late).hasValue(0);
  }

  @Test
  void 종료와_등록이_겹쳐도_받은_일은_종료가_끝나기_전에_모두_마친다() throws Exception {
    for (int round = 0; round < 200; round++) {
      var tasks = new AuthBackgroundTasks("async");
      AtomicInteger accepted = new AtomicInteger();
      AtomicInteger done = new AtomicInteger();
      CountDownLatch ready = new CountDownLatch(1);
      Thread request =
          new Thread(
              () -> {
                ready.countDown();
                while (tasks.isRunning()) {
                  try {
                    run(tasks, done::incrementAndGet);
                    accepted.incrementAndGet();
                  } catch (BusinessException refused) {
                    Thread.yield();
                  }
                }
              });
      request.start();
      ready.await();
      AtomicInteger doneWhenStopped = new AtomicInteger(-1);
      CountDownLatch stopped = new CountDownLatch(1);
      tasks.stop(
          () -> {
            doneWhenStopped.set(done.get());
            stopped.countDown();
          });
      assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
      request.join(10_000);

      assertThat(request.isAlive()).isFalse();
      assertThat(accepted).hasValue(doneWhenStopped.get());
    }
  }

  @Test
  void 제한시간을_넘긴_발송은_끊어서_자리를_돌려받고_오류를_남긴다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async", Duration.ofMillis(300), LONG, LONG);
    CountDownLatch never = new CountDownLatch(1);
    try {
      for (int i = 0; i < AuthBackgroundTasks.CAPACITY; i++) {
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

      awaitEverySlot(tasks);
      assertThat(output)
          .contains("AUTH_BACKGROUND_TIMEOUT task=test", "AUTH_BACKGROUND_FAILED task=test");
    } finally {
      never.countDown();
    }
  }

  @Test
  void 종료_제한시간이_지나면_잃은_건수를_남기고_끝나지_않은_일은_다시_시작해도_자리를_차지한다(CapturedOutput output) {
    var tasks = new AuthBackgroundTasks("async", LONG, Duration.ofMillis(300), LONG);
    AtomicBoolean release = new AtomicBoolean();
    List<AuthBackgroundTasks.Slot> slots = new ArrayList<>();
    try {
      run(
          tasks,
          () -> {
            while (!release.get()) {
              LockSupport.parkNanos(1_000_000);
            }
          });
      tasks.stop();
      assertThat(output).contains("AUTH_BACKGROUND_DROPPED running=1");

      tasks.start();
      slots.addAll(takeEverySlot(tasks));
      assertThat(slots).hasSize(AuthBackgroundTasks.CAPACITY - 1);
    } finally {
      release.set(true);
      slots.forEach(AuthBackgroundTasks.Slot::close);
    }
    awaitEverySlot(tasks);
  }

  @Test
  void 자리가_계속_비지_않으면_오류를_남기고_넉넉히_비면_처음부터_다시_센다(CapturedOutput output) throws Exception {
    var tasks = new AuthBackgroundTasks("async", LONG, LONG, Duration.ofSeconds(1));
    List<AuthBackgroundTasks.Slot> slots = takeEverySlot(tasks);
    try {
      TimeUnit.MILLISECONDS.sleep(1_100);
      slots.removeLast().close();
      slots.add(tasks.reserve());
      assertThat(output).doesNotContain("AUTH_BACKGROUND_EXHAUSTED");
      assertRateLimited(tasks::reserve);
      assertThat(output).contains("AUTH_BACKGROUND_EXHAUSTED");

      slots.forEach(AuthBackgroundTasks.Slot::close);
      slots = takeEverySlot(tasks);
      assertThat(slots).hasSize(AuthBackgroundTasks.CAPACITY);
      assertRateLimited(tasks::reserve);
      assertThat(output.getOut().split("AUTH_BACKGROUND_EXHAUSTED", -1)).hasSize(2);
    } finally {
      slots.forEach(AuthBackgroundTasks.Slot::close);
    }
  }

  private static void awaitEverySlot(AuthBackgroundTasks tasks) {
    await()
        .atMost(Duration.ofSeconds(10))
        .until(
            () -> {
              var slots = takeEverySlot(tasks);
              slots.forEach(AuthBackgroundTasks.Slot::close);
              return slots.size() == AuthBackgroundTasks.CAPACITY;
            });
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

  private static void run(AuthBackgroundTasks tasks, Runnable task) {
    try (AuthBackgroundTasks.Slot slot = tasks.reserve()) {
      slot.run("test", task);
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
