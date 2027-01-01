package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.intThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.web.server.WebServer;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;

@SuppressWarnings({"unchecked", "rawtypes"})
class StartupWarmupRunnerTest {

  private static WebServerApplicationContext webContext() {
    WebServerApplicationContext context = mock(WebServerApplicationContext.class);
    WebServer server = mock(WebServer.class);
    when(server.getPort()).thenReturn(1);
    when(context.getWebServer()).thenReturn(server);
    return context;
  }

  @Test
  void 세션_저장소가_끊겨도_예열은_기동을_막지_않고_결과를_남기지_않는다() {
    SessionRepository sessions = mock(SessionRepository.class);
    when(sessions.createSession()).thenThrow(new RedisConnectionFailureException("끊김"));
    var runner =
        new StartupWarmupRunner(
            webContext(), sessions, Clock.systemUTC(), null, "LEGACY", 2, Duration.ofSeconds(5));
    assertThatCode(() -> runner.run(null)).doesNotThrowAnyException();
    assertThat(runner.lastResult()).isNull();
  }

  @Test
  void 운영자_런타임에서는_임시_세션을_만들지_않는다() {
    SessionRepository sessions = mock(SessionRepository.class);
    var runner =
        new StartupWarmupRunner(
            webContext(), sessions, Clock.systemUTC(), null, "OPERATOR", 2, Duration.ofSeconds(5));
    runner.run(null);
    verify(sessions, never()).createSession();
    assertThat(runner.lastResult()).isNull();
  }

  @Test
  void 결과_읽기가_멈춰도_예산이_지나면_기동을_이어_간다() {
    SessionRepository sessions = mock(SessionRepository.class);
    Session session = mock(Session.class);
    when(session.getId()).thenReturn("임시");
    when(sessions.createSession()).thenReturn(session);
    ResultReadWarmup stuck = mock(ResultReadWarmup.class);
    doAnswer(
            call -> {
              Thread.sleep(Duration.ofMinutes(1));
              return null;
            })
        .when(stuck)
        .round(anyInt(), anyInt());
    var runner =
        new StartupWarmupRunner(
            webContext(), sessions, Clock.systemUTC(), stuck, "MEMBER", 40, Duration.ofSeconds(2));
    long started = System.nanoTime();
    runner.run(null);
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    assertThat(runner.lastResult().failed()).isPositive();
    verify(stuck).round(eq(0), intThat(seconds -> seconds > 0 && seconds <= 3));
    verify(sessions).deleteById(anyString());
  }

  @Test
  void 저장_경로_예열은_검증에서_끝나는_빈_본문만_보낸다() {
    assertThat(StartupWarmupRunner.CALLS)
        .filteredOn(
            call ->
                call.body() != null
                    && !call.path().endsWith("/slice")
                    && !call.path().endsWith("/count"))
        .hasSize(2)
        .allSatisfy(call -> assertThat(call.body()).isEqualTo("{}"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"생성", "만료 시간", "속성", "저장", "삭제"})
  void 세션_저장소가_어느_단계에서_멈춰도_예산이_지나면_기동을_이어_가고_세션은_지운다(String stuck) {
    SessionRepository sessions = mock(SessionRepository.class);
    Session session = mock(Session.class);
    when(session.getId()).thenReturn("임시");
    var released = new CountDownLatch(1);
    when(sessions.createSession())
        .thenAnswer(call -> stuck.equals("생성") ? waiting(released, session) : session);
    switch (stuck) {
      case "만료 시간" ->
          doAnswer(call -> waiting(released, null)).when(session).setMaxInactiveInterval(any());
      case "속성" ->
          doAnswer(call -> waiting(released, null)).when(session).setAttribute(anyString(), any());
      case "저장" -> doAnswer(call -> waiting(released, null)).when(sessions).save(any());
      case "삭제" -> doAnswer(call -> waiting(released, null)).when(sessions).deleteById(anyString());
      default -> {}
    }
    var runner =
        new StartupWarmupRunner(
            webContext(),
            sessions,
            Clock.systemUTC(),
            mock(ResultReadWarmup.class),
            "MEMBER",
            1,
            Duration.ofSeconds(2));
    try {
      long started = System.nanoTime();
      runner.run(null);
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
      assertThat(runner.lastResult() == null).isEqualTo(!stuck.equals("삭제"));
    } finally {
      released.countDown();
    }
    verify(sessions, timeout(5_000)).deleteById("임시");
  }

  private static Object waiting(CountDownLatch released, Object result)
      throws InterruptedException {
    released.await(30, TimeUnit.SECONDS);
    return result;
  }

  @Test
  void 예산이_이미_지났으면_임시_세션도_만들지_않고_요청도_보내지_않는다() {
    SessionRepository sessions = mock(SessionRepository.class);
    var runner =
        new StartupWarmupRunner(
            webContext(), sessions, Clock.systemUTC(), null, "LEGACY", 40, Duration.ZERO);
    runner.run(null);
    assertThat(runner.lastResult()).isNull();
    verify(sessions, never()).createSession();
  }
}
