package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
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
            webContext(), sessions, Clock.systemUTC(), "LEGACY", 2, Duration.ofSeconds(5));
    assertThatCode(() -> runner.run(null)).doesNotThrowAnyException();
    assertThat(runner.lastResult()).isNull();
  }

  @Test
  void 운영자_런타임에서는_임시_세션을_만들지_않는다() {
    SessionRepository sessions = mock(SessionRepository.class);
    var runner =
        new StartupWarmupRunner(
            webContext(), sessions, Clock.systemUTC(), "OPERATOR", 2, Duration.ofSeconds(5));
    runner.run(null);
    verify(sessions, never()).createSession();
    assertThat(runner.lastResult()).isNull();
  }

  @Test
  void 예산이_이미_지났으면_요청을_보내지_않고_임시_세션을_지운다() {
    SessionRepository sessions = mock(SessionRepository.class);
    Session session = mock(Session.class);
    when(session.getId()).thenReturn("임시");
    when(sessions.createSession()).thenReturn(session);
    var runner =
        new StartupWarmupRunner(
            webContext(), sessions, Clock.systemUTC(), "LEGACY", 40, Duration.ZERO);
    runner.run(null);
    assertThat(runner.lastResult().rounds()).isZero();
    assertThat(runner.lastResult().ok()).isZero();
    verify(sessions).deleteById(anyString());
  }

  @Test
  void 예열_호출은_읽기와_검증_실패_쓰기만_담고_대표_업무_경로를_빠짐없이_덮는다() {
    var paths = StartupWarmupRunner.CALLS.stream().map(StartupWarmupRunner.Call::path).toList();
    assertThat(paths)
        .contains(
            "/api/home?todayVisitLimit=20",
            "/api/notifications?unreadOnly=true&page=0&size=25",
            "/api/visit-coordinations",
            "/api/customers/count",
            "/api/properties/count",
            "/api/properties/slice");
    for (var call : StartupWarmupRunner.CALLS) {
      boolean read = call.method().equals("GET") || call.path().matches(".*/(slice|count)$");
      boolean rejectedWrite =
          (call.method().equals("POST") && call.path().equals("/api/customers"))
              || (call.method().equals("PATCH") && call.path().equals("/api/customers/0"));
      assertThat(read || rejectedWrite).as("%s %s", call.method(), call.path()).isTrue();
      if (call.body() != null) {
        assertThatCode(
                () ->
                    tools.jackson.databind.json.JsonMapper.builder().build().readTree(call.body()))
            .doesNotThrowAnyException();
      }
    }
    assertThat(StartupWarmupRunner.CALLS.getLast().method()).isEqualTo("PATCH");
  }
}
