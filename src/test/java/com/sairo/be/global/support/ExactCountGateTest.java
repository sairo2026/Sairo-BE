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
import org.junit.jupiter.api.Test;

class ExactCountGateTest {

  @Test
  void 같은_사무소_같은_조건의_동시_요청은_한_번만_계산한다() throws Exception {
    var gate = new ExactCountGate(2, 5_000);
    var key = new ExactCountGate.Key("customer", 1, "검색");
    var calls = new AtomicInteger();
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<Long>> results = new ArrayList<>();
      results.add(
          pool.submit(
              () ->
                  gate.count(
                      key,
                      () -> {
                        calls.incrementAndGet();
                        started.countDown();
                        await(release);
                        return 42L;
                      })));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      for (int i = 0; i < 5; i++) {
        results.add(pool.submit(() -> gate.count(key, () -> (long) calls.incrementAndGet())));
      }
      Thread.sleep(100);
      release.countDown();
      for (Future<Long> result : results) {
        assertThat(result.get(5, TimeUnit.SECONDS)).isEqualTo(42L);
      }
      assertThat(calls).hasValue(1);
      assertThat(gate.inflightCount()).isZero();
      assertThat(gate.availablePermits()).isEqualTo(2);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 다른_사무소의_같은_조건은_결과를_나누지_않는다() {
    var gate = new ExactCountGate(2, 5_000);
    long first = gate.count(new ExactCountGate.Key("customer", 1, "검색"), () -> 3L);
    long second = gate.count(new ExactCountGate.Key("customer", 2, "검색"), () -> 7L);
    long again = gate.count(new ExactCountGate.Key("customer", 1, "검색"), () -> 4L);
    assertThat(first).isEqualTo(3L);
    assertThat(second).isEqualTo(7L);
    assertThat(again).isEqualTo(4L);
  }

  @Test
  void 동시_계산_한도가_차면_기다리다_429로_응답하고_허가를_잃지_않는다() throws Exception {
    var gate = new ExactCountGate(1, 50);
    var release = new CountDownLatch(1);
    var started = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try {
      Future<Long> holder =
          pool.submit(
              () ->
                  gate.count(
                      new ExactCountGate.Key("property", 1, "a"),
                      () -> {
                        started.countDown();
                        await(release);
                        return 1L;
                      }));
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      assertThatThrownBy(() -> gate.count(new ExactCountGate.Key("property", 1, "b"), () -> 2L))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.RATE_LIMITED));
      release.countDown();
      assertThat(holder.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
      assertThat(gate.count(new ExactCountGate.Key("property", 1, "b"), () -> 2L)).isEqualTo(2L);
      assertThat(gate.availablePermits()).isEqualTo(1);
      assertThat(gate.inflightCount()).isZero();
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void 계산이_실패하면_기다리던_요청도_같은_오류를_받고_다음_요청은_새로_계산한다() {
    var gate = new ExactCountGate(2, 5_000);
    var key = new ExactCountGate.Key("customer", 1, "검색");
    assertThatThrownBy(
            () ->
                gate.count(
                    key,
                    () -> {
                      throw new IllegalStateException("계산 실패");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(gate.count(key, () -> 5L)).isEqualTo(5L);
    assertThat(gate.availablePermits()).isEqualTo(2);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(5, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
