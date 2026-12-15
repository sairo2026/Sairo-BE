package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class ExactCountGateTest {

  private final AtomicLong now = new AtomicLong();

  private ExactCountGate gate(int concurrency, long cacheMillis, int maxWaiters) {
    return new ExactCountGate(concurrency, 50, 5_000, cacheMillis, maxWaiters, now::get);
  }

  @Test
  void 같은_사무소_같은_조건의_동시_요청은_한_번만_계산한다() throws Exception {
    var gate = gate(2, 0, 16);
    var key = new ExactCountGate.Key("customer", 1, "검색");
    var calls = new AtomicInteger();
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<Long>> results = new ArrayList<>();
      results.add(pool.submit(() -> gate.count(key, blocking(calls, started, release, 42L))));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      for (int i = 0; i < 5; i++) {
        results.add(pool.submit(() -> gate.count(key, () -> (long) calls.incrementAndGet())));
      }
      awaitUntil(() -> gate.waiterCount() == 5);
      release.countDown();
      for (Future<Long> result : results) {
        assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(42L);
      }
      assertThat(calls).hasValue(1);
      assertThat(gate.inflightCount()).isZero();
      assertThat(gate.waiterCount()).isZero();
      assertThat(gate.busyLanes()).isZero();
      assertThat(gate.availablePermits()).isEqualTo(2);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 다시_쓴_결과는_처음_계산한_시각을_그대로_알린다() {
    var wall = new AtomicLong(1_000);
    var gate =
        new ExactCountGate(
            2, 50, 5_000, 30_000, 16, now::get, () -> java.time.Instant.ofEpochSecond(wall.get()));
    var key = new ExactCountGate.Key("customer", 1, "검색");
    var first = gate.countWithTime(key, () -> 3L);
    wall.addAndGet(20);
    now.addAndGet(TimeUnit.SECONDS.toNanos(20));
    var reused = gate.countWithTime(key, () -> 4L);
    assertThat(reused).isEqualTo(first);
    assertThat(reused.countedAt()).isEqualTo(java.time.Instant.ofEpochSecond(1_000));
    now.addAndGet(TimeUnit.SECONDS.toNanos(10));
    var fresh = gate.countWithTime(key, () -> 4L);
    assertThat(fresh.value()).isEqualTo(4L);
    assertThat(fresh.countedAt()).isEqualTo(java.time.Instant.ofEpochSecond(1_020));
  }

  @Test
  void 끝난_결과는_보관_시간_동안만_다시_쓰고_다른_사무소와_나누지_않는다() {
    var gate = gate(2, 30_000, 16);
    var calls = new AtomicInteger();
    var first = new ExactCountGate.Key("customer", 1, "검색");
    var other = new ExactCountGate.Key("customer", 2, "검색");
    assertThat(gate.count(first, () -> 3L + calls.incrementAndGet() * 0)).isEqualTo(3L);
    assertThat(gate.count(other, () -> 7L + calls.incrementAndGet() * 0)).isEqualTo(7L);
    assertThat(gate.count(first, () -> 4L + calls.incrementAndGet() * 0)).isEqualTo(3L);
    assertThat(calls).hasValue(2);
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    assertThat(gate.count(first, () -> 4L + calls.incrementAndGet() * 0)).isEqualTo(4L);
    assertThat(gate.count(new ExactCountGate.Key("property", 1, "검색"), () -> 9L)).isEqualTo(9L);
    assertThat(calls).hasValue(3);
  }

  @Test
  void 사무소의_같은_영역은_한_번에_한_조건만_계산하고_다른_영역과_사무소는_계속_계산한다() throws Exception {
    var gate = gate(3, 0, 16);
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Long> holder =
          pool.submit(
              () ->
                  gate.count(
                      new ExactCountGate.Key("customer", 1, "a"),
                      blocking(new AtomicInteger(), started, release, 1L)));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertRateLimited(() -> gate.count(new ExactCountGate.Key("customer", 1, "b"), () -> 2L));
      assertThat(gate.count(new ExactCountGate.Key("property", 1, "b"), () -> 3L)).isEqualTo(3L);
      assertThat(gate.count(new ExactCountGate.Key("customer", 2, "a"), () -> 5L)).isEqualTo(5L);
      assertThat(gate.busyLanes()).isEqualTo(1);
      release.countDown();
      assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
      assertThat(gate.count(new ExactCountGate.Key("customer", 1, "b"), () -> 2L)).isEqualTo(2L);
      assertThat(gate.availablePermits()).isEqualTo(3);
      assertThat(gate.busyLanes()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 실행_시간_상한으로_취소된_조건은_60초_동안_다시_계산하지_않고_429로_응답한다() {
    var gate = gate(2, 30_000, 16);
    var key = new ExactCountGate.Key("customer", 1, "검색");
    assertThatThrownBy(
            () ->
                gate.count(
                    key,
                    () -> {
                      throw new org.springframework.dao.QueryTimeoutException(
                          "취소", new java.sql.SQLException("canceling statement", "57014"));
                    }))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> {
              assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
              assertThat(e.getDetails()).containsEntry("retryAfterSeconds", 60L);
            });
    var calls = new AtomicInteger();
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    assertThatThrownBy(() -> gate.count(key, () -> 6L + calls.incrementAndGet() * 0))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getDetails()).containsEntry("retryAfterSeconds", 30L));
    assertThat(gate.count(new ExactCountGate.Key("customer", 2, "검색"), () -> 7L)).isEqualTo(7L);
    assertThat(calls).hasValue(0);
    now.addAndGet(TimeUnit.SECONDS.toNanos(30));
    assertThat(gate.count(key, () -> 6L + calls.incrementAndGet() * 0)).isEqualTo(6L);
    assertThat(calls).hasValue(1);
    assertThat(gate.availablePermits()).isEqualTo(2);
    assertThat(gate.busyLanes()).isZero();
  }

  @Test
  void 조건_없는_정확_건수의_실행_시간_초과도_429로_바꾼다() {
    assertThatThrownBy(
            () ->
                ExactCountGate.translateCanceled(
                    () -> {
                      throw new org.springframework.dao.QueryTimeoutException(
                          "취소", new java.sql.SQLException("canceling statement", "57014"));
                    }))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
    assertThat(ExactCountGate.translateCanceled(() -> 3L)).isEqualTo(3L);
  }

  @Test
  void 전체_동시_계산_한도가_차면_짧게_기다린_뒤_429로_응답하고_허가를_잃지_않는다() throws Exception {
    var gate = gate(1, 0, 16);
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Long> holder =
          pool.submit(
              () ->
                  gate.count(
                      new ExactCountGate.Key("property", 1, "a"),
                      blocking(new AtomicInteger(), started, release, 1L)));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertRateLimited(() -> gate.count(new ExactCountGate.Key("property", 2, "b"), () -> 2L));
      assertThat(gate.busyLanes()).isEqualTo(1);
      release.countDown();
      assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
      assertThat(gate.count(new ExactCountGate.Key("property", 2, "b"), () -> 2L)).isEqualTo(2L);
      assertThat(gate.availablePermits()).isEqualTo(1);
      assertThat(gate.inflightCount()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 기다리는_요청이_한도를_넘으면_바로_429로_응답한다() throws Exception {
    var gate = gate(2, 0, 1);
    var key = new ExactCountGate.Key("customer", 1, "검색");
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Long> leader =
          pool.submit(() -> gate.count(key, blocking(new AtomicInteger(), started, release, 8L)));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      Future<Long> follower = pool.submit(() -> gate.count(key, () -> 0L));
      awaitUntil(() -> gate.waiterCount() == 1);
      assertRateLimited(() -> gate.count(key, () -> 0L));
      release.countDown();
      assertThat(leader.get(5, TimeUnit.SECONDS)).isEqualTo(8L);
      assertThat(follower.get(5, TimeUnit.SECONDS)).isEqualTo(8L);
      assertThat(gate.waiterCount()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 계산이_실패하면_기다리던_요청도_같은_오류를_받고_다음_요청은_새로_계산한다() throws Exception {
    var gate = gate(2, 30_000, 16);
    var key = new ExactCountGate.Key("customer", 1, "검색");
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      Future<Long> leader =
          pool.submit(
              () ->
                  gate.count(
                      key,
                      () -> {
                        started.countDown();
                        await(release);
                        throw new IllegalStateException("계산 실패");
                      }));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      Future<Long> follower = pool.submit(() -> gate.count(key, () -> 0L));
      awaitUntil(() -> gate.waiterCount() == 1);
      release.countDown();
      assertThatThrownBy(() -> leader.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> follower.get(5, TimeUnit.SECONDS))
          .hasCauseInstanceOf(IllegalStateException.class);
      assertThat(gate.count(key, () -> 5L)).isEqualTo(5L);
      assertThat(gate.availablePermits()).isEqualTo(2);
      assertThat(gate.busyLanes()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  private static java.util.function.LongSupplier blocking(
      AtomicInteger calls, CountDownLatch started, CountDownLatch release, long value) {
    return () -> {
      calls.incrementAndGet();
      started.countDown();
      await(release);
      return value;
    };
  }

  private static void assertRateLimited(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
  }

  private static void awaitUntil(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError("조건이 5초 안에 충족되지 않았다");
      }
      Thread.sleep(5);
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
