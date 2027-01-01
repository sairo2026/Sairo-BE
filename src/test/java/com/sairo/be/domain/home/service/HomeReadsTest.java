package com.sairo.be.domain.home.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class HomeReadsTest {

  private final HomeReads reads = new HomeReads(mock(PlatformTransactionManager.class));

  @Test
  void 곁에서_읽는_조회는_본_조회와_겹쳐_실행된다() {
    var beside = new CountDownLatch(1);
    var main = new CountDownLatch(1);

    String result =
        reads.run(
            scope -> {
              Supplier<String> other =
                  scope.beside(
                      () -> {
                        beside.countDown();
                        return await(main) ? "곁" : "시간 초과";
                      });
              assertThat(await(beside)).isTrue();
              main.countDown();
              return "본" + other.get();
            });

    assertThat(result).isEqualTo("본곁");
  }

  @Test
  void 추가_조회_자리가_없으면_요청한_스레드에서_차례로_읽는다() {
    var release = new CountDownLatch(1);

    List<Thread> threads =
        reads.run(
            scope -> {
              List<Supplier<Thread>> results = new ArrayList<>();
              for (int i = 0; i < HomeReads.EXTRA_READERS; i++) {
                results.add(
                    scope.beside(
                        () -> {
                          await(release);
                          return Thread.currentThread();
                        }));
              }
              results.add(scope.beside(Thread::currentThread));
              release.countDown();
              return results.stream().map(Supplier::get).toList();
            });

    assertThat(threads.getLast()).isSameAs(Thread.currentThread());
    assertThat(threads.subList(0, HomeReads.EXTRA_READERS)).doesNotContain(Thread.currentThread());
  }

  @Test
  void 이미_열린_거래_안에서는_같은_연결로_차례로_읽는다() {
    TransactionSynchronizationManager.setActualTransactionActive(true);
    try {
      Thread reader = reads.run(scope -> scope.beside(Thread::currentThread).get());
      assertThat(reader).isSameAs(Thread.currentThread());
    } finally {
      TransactionSynchronizationManager.setActualTransactionActive(false);
    }
  }

  @Test
  void 실패한_조회의_예외를_그대로_전하고_자리를_돌려준다() {
    for (int i = 0; i <= HomeReads.EXTRA_READERS; i++) {
      assertThatThrownBy(
              () ->
                  reads.run(
                      scope ->
                          scope
                              .beside(
                                  () -> {
                                    throw new IllegalStateException("조회 실패");
                                  })
                              .get()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("조회 실패");
    }
    Thread reader = reads.run(scope -> scope.beside(Thread::currentThread).get());
    assertThat(reader).isNotSameAs(Thread.currentThread());
  }

  private static boolean await(CountDownLatch latch) {
    try {
      return latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
