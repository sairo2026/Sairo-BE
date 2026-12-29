package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

class CompilationSettleRunnerTest {

  private static CompilationSettleRunner runner(Duration limit) {
    return new CompilationSettleRunner(mock(ApplicationContext.class), "LEGACY", limit);
  }

  @Test
  void 컴파일이_이어지면_정한_시간까지만_기다린다() throws InterruptedException {
    AtomicLong compiled = new AtomicLong();
    long started = System.nanoTime();

    boolean quiet = runner(Duration.ofSeconds(1)).await(() -> compiled.addAndGet(200));

    assertThat(quiet).isFalse();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
  }

  @Test
  void 컴파일이_잦아들면_바로_끝낸다() throws InterruptedException {
    AtomicLong calls = new AtomicLong();

    boolean quiet =
        runner(Duration.ofSeconds(30)).await(() -> Math.min(calls.incrementAndGet(), 3) * 200);

    assertThat(quiet).isTrue();
    assertThat(calls.get()).isEqualTo(6);
  }

  @Test
  void 웹_서버가_없으면_기다리지_않는다() {
    long started = System.nanoTime();
    assertThatCode(() -> runner(Duration.ofSeconds(30)).run(null)).doesNotThrowAnyException();
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
  }
}
