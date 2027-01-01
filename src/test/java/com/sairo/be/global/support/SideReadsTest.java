package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class SideReadsTest {

  private final SideReads reads = new SideReads(mock(PlatformTransactionManager.class), () -> 10);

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
    var started = new CountDownLatch(SideReads.EXTRA_READERS);
    var release = new CountDownLatch(1);

    List<Thread> threads =
        reads.run(
            scope -> {
              List<Supplier<Thread>> results = new ArrayList<>();
              for (int i = 0; i < SideReads.EXTRA_READERS; i++) {
                results.add(
                    scope.beside(
                        () -> {
                          started.countDown();
                          await(release);
                          return Thread.currentThread();
                        }));
              }
              assertThat(await(started)).isTrue();
              results.add(scope.beside(Thread::currentThread));
              release.countDown();
              return results.stream().map(Supplier::get).toList();
            });

    assertThat(threads.getLast()).isSameAs(Thread.currentThread());
    assertThat(threads.subList(0, SideReads.EXTRA_READERS)).doesNotContain(Thread.currentThread());
  }

  @Test
  void 쉬는_연결이_없으면_추가_연결을_청하지_않고_차례로_읽는다() {
    var transactions = mock(PlatformTransactionManager.class);
    var busy = new SideReads(transactions, () -> 0);

    List<Thread> threads =
        busy.run(
            scope ->
                List.of(
                    scope.beside(Thread::currentThread).get(),
                    scope.beside(Thread::currentThread).get()));

    assertThat(threads).containsOnly(Thread.currentThread());
    verify(transactions, times(1)).getTransaction(any());
  }

  @Test
  void 추가_연결을_기다리는_동안_본_요청이_그_조회를_대신_읽고_끝낸다() {
    var request = Thread.currentThread();
    var waiting = new CountDownLatch(1);
    var connection = new CountDownLatch(1);
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any()))
        .thenAnswer(
            call -> {
              if (Thread.currentThread() != request) {
                waiting.countDown();
                await(connection);
              }
              return null;
            });
    var count = new AtomicInteger();
    var slow = new SideReads(transactions, () -> 10);

    Thread reader =
        slow.run(
            scope -> {
              Supplier<Thread> side =
                  scope.beside(
                      () -> {
                        count.incrementAndGet();
                        return Thread.currentThread();
                      });
              assertThat(await(waiting)).isTrue();
              return side.get();
            });

    assertThat(reader).isSameAs(request);
    assertThat(connection.getCount()).isOne();
    connection.countDown();
    slow.destroy();
    assertThat(count).hasValue(1);
  }

  @Test
  void 추가_연결을_얻지_못해도_본_요청은_실패하지_않는다() {
    var request = Thread.currentThread();
    var transactions = mock(PlatformTransactionManager.class);
    when(transactions.getTransaction(any()))
        .thenAnswer(
            call -> {
              if (Thread.currentThread() != request) {
                throw new CannotCreateTransactionException("연결 없음");
              }
              return null;
            });
    var refused = new SideReads(transactions, () -> 10);

    for (int i = 0; i <= SideReads.EXTRA_READERS; i++) {
      Thread reader = refused.run(scope -> scope.beside(Thread::currentThread).get());
      assertThat(reader).isSameAs(request);
    }
    refused.destroy();
  }

  @Test
  void 번호를_반으로_나눠_읽어도_빠지거나_겹치지_않는다() {
    for (int size : List.of(0, 1, SideReads.SPLIT_FROM - 1, SideReads.SPLIT_FROM, 25)) {
      List<Integer> ids = IntStream.range(0, size).boxed().toList();
      List<Integer> read = Collections.synchronizedList(new ArrayList<>());
      var prepared = new AtomicInteger();

      Map<Integer, Integer> squares =
          reads.run(
              scope ->
                  SideReads.inHalves(
                      scope,
                      ids,
                      prepared::incrementAndGet,
                      part -> {
                        read.addAll(part);
                        return part.stream().collect(Collectors.toMap(id -> id, id -> id * id));
                      }));

      assertThat(squares)
          .hasSize(size)
          .allSatisfy((id, square) -> assertThat(square).isEqualTo(id * id));
      assertThat(read).containsExactlyInAnyOrderElementsOf(ids);
      assertThat(prepared).hasValue(size < SideReads.SPLIT_FROM ? 0 : 1);
    }
  }

  @Test
  void 차례로_읽을_때는_번호를_나누지_않는다() {
    var calls = new AtomicInteger();
    List<Integer> ids = IntStream.range(0, 25).boxed().toList();

    SideReads.inHalves(
        SideReads.INLINE,
        ids,
        () -> {},
        part -> {
          calls.incrementAndGet();
          return Map.of();
        });

    assertThat(calls).hasValue(1);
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
    for (int i = 0; i <= SideReads.EXTRA_READERS; i++) {
      var started = new CountDownLatch(1);
      assertThatThrownBy(
              () ->
                  reads.run(
                      scope -> {
                        Supplier<Object> side =
                            scope.beside(
                                () -> {
                                  started.countDown();
                                  throw new IllegalStateException("조회 실패");
                                });
                        assertThat(await(started)).isTrue();
                        return side.get();
                      }))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("조회 실패");
    }
    reads.destroy();
    assertThat(reads.freeReaders()).isEqualTo(SideReads.EXTRA_READERS);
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
