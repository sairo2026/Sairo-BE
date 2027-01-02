package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class StaffWorkQueueTest {

  private final StaffWorkQueue queue = new StaffWorkQueue("test-queue", Runnable::run);
  private final List<Long> ran = new CopyOnWriteArrayList<>();
  private final CountDownLatch started = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);

  @AfterEach
  void stop() {
    release.countDown();
    queue.shutdown();
  }

  private boolean block() {
    started.countDown();
    try {
      return !release.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException exception) {
      throw new IllegalStateException(exception);
    }
  }

  private void finish(long id) throws InterruptedException {
    CountDownLatch done = new CountDownLatch(1);
    queue.submit(
        id,
        () -> {
          done.countDown();
          return false;
        });
    assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void 기다리는_작업은_다시_넣어도_한_번만_실행한다() throws InterruptedException {
    queue.submit(1, this::block);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    for (int round = 0; round < 5; round++) {
      for (long id : new long[] {2, 3}) {
        queue.submit(
            id,
            () -> {
              ran.add(id);
              return false;
            });
      }
    }
    release.countDown();
    finish(9);

    assertThat(ran).containsExactly(2L, 3L);
  }

  @Test
  void 남은_일이_있으면_다른_작업_뒤에서_이어_하고_오류가_나면_다시_받을_수_있다() throws InterruptedException {
    queue.submit(1, this::block);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
    int[] left = {2};
    queue.submit(
        2,
        () -> {
          ran.add(2L);
          return --left[0] > 0;
        });
    queue.submit(
        3,
        () -> {
          ran.add(3L);
          throw new IllegalStateException("합성 오류");
        });
    release.countDown();
    finish(8);
    finish(9);
    assertThat(ran).containsExactly(2L, 3L, 2L);

    queue.submit(3, () -> !ran.add(3L));
    finish(9);
    assertThat(ran).containsExactly(2L, 3L, 2L, 3L);
  }
}
