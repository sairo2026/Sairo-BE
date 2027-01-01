package com.sairo.be.global.web;

import com.sairo.be.global.config.SessionCookieConfig;
import com.sairo.be.global.security.AbsoluteSessionTimeoutFilter;
import com.sairo.be.global.security.SessionKind;
import com.sairo.be.global.security.StaffAuthentication;
import com.sairo.be.global.security.StaffPrincipal;
import com.sairo.be.global.security.StaffRole;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.stereotype.Component;

/**
 * 새 인스턴스가 준비 완료를 알리기 전에 자기 포트로 대표 업무 경로를 미리 불러 첫 사용자 요청이 서블릿 초기화와 첫 실행 비용을 떠안지 않게 한다. 있지 않은 사무소의 임시
 * 세션으로 조회만 보내므로 실제 사무소 자료를 읽거나 쓰지 않고, 세션은 끝나면 바로 지운다.
 */
@Profile("!migrate")
@Component
@Order(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnProperty(name = "sairo.warmup.enabled", havingValue = "true", matchIfMissing = true)
@SuppressWarnings({"rawtypes", "unchecked"})
public class StartupWarmupRunner implements ApplicationRunner {

  private static final Logger log = LoggerFactory.getLogger(StartupWarmupRunner.class);
  static final long ABSENT_ID = -1L;
  private static final String TODAY_PLACEHOLDER = "{today}";
  private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
  private static final String CSRF_HEADER = "X-XSRF-TOKEN";
  private static final String CSRF_COOKIE = "XSRF-TOKEN";
  private static final int WORKERS = 2;
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);
  private static final Duration CLEANUP_RESERVE = Duration.ofSeconds(1);

  record Call(String method, String path, String body) {}

  record Result(
      int rounds,
      int ok,
      int clientError,
      int serverError,
      int failed,
      List<Integer> lastStatuses,
      int healthWhileWarming,
      int readinessWhileWarming) {}

  static final List<Call> CALLS =
      List.of(
          // 웹의 첫 화면은 오늘 방문 목록과 전체 건수를 분리해서 조회한다.
          new Call("GET", "/api/home?todayVisitLimit=20", null),
          new Call("GET", "/api/home", null),
          new Call("GET", "/api/contracts", null),
          new Call("GET", "/api/properties", null),
          new Call("GET", "/api/customers", null),
          new Call("GET", "/api/customers?keyword=warmup%2012", null),
          new Call("GET", "/api/visit-coordinations", null),
          new Call("GET", "/api/home/calendar?date=" + TODAY_PLACEHOLDER + "&visitLimit=25", null),
          new Call("POST", "/api/customers/slice", "{\"criteria\":{},\"page\":0,\"size\":25}"),
          new Call(
              "POST",
              "/api/customers/slice",
              "{\"criteria\":{\"keyword\":\"예열\"},\"page\":0,\"size\":25}"),
          new Call(
              "POST",
              "/api/customers/slice",
              "{\"criteria\":{\"keyword\":\"예열\",\"role\":\"OTHER\"},\"page\":0,\"size\":25}"),
          new Call(
              "POST", "/api/customers/count", "{\"criteria\":{\"keyword\":\"예열\"},\"limit\":1000}"),
          new Call(
              "POST",
              "/api/customers/count",
              "{\"criteria\":{\"keyword\":\"예열\",\"role\":\"OTHER\"},\"limit\":1000}"),
          new Call("GET", "/api/notifications?unreadOnly=true&page=0&size=25", null),
          new Call("POST", "/api/properties/slice", "{\"criteria\":{},\"page\":0,\"size\":25}"),
          new Call(
              "POST",
              "/api/properties/slice",
              "{\"criteria\":{\"keyword\":\"예열\"},\"page\":0,\"size\":25}"),
          new Call(
              "POST",
              "/api/properties/count",
              "{\"criteria\":{\"keyword\":\"예열\"},\"limit\":1000}"),
          new Call("GET", "/api/property-categories", null),
          new Call("GET", "/api/terms", null),
          new Call("POST", "/api/customers", "{}"),
          new Call("PATCH", "/api/customers/0", "{}"));

  private final ApplicationContext context;
  private final SessionRepository sessions;
  private final Clock clock;
  private final ResultReadWarmup resultReads;
  private final String runtimeMode;
  private final int rounds;
  private final Duration budget;
  private volatile Result lastResult;

  public StartupWarmupRunner(
      ApplicationContext context,
      SessionRepository sessions,
      Clock clock,
      ResultReadWarmup resultReads,
      @Value("${sairo.db.runtime-mode:LEGACY}") String runtimeMode,
      @Value("${sairo.warmup.rounds:200}") int rounds,
      @Value("${sairo.warmup.budget:PT44S}") Duration budget) {
    this.context = context;
    this.sessions = sessions;
    this.clock = clock;
    this.resultReads = resultReads;
    this.runtimeMode = runtimeMode;
    this.rounds = rounds;
    this.budget = budget;
  }

  @Override
  public void run(ApplicationArguments args) {
    if ("OPERATOR".equalsIgnoreCase(runtimeMode.strip())
        || !(context instanceof WebServerApplicationContext web)
        || web.getWebServer() == null
        || web.getWebServer().getPort() <= 0) {
      return;
    }
    try {
      warm(web.getWebServer().getPort());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("기동 예열이 중단됐습니다.");
    } catch (RuntimeException e) {
      log.warn("기동 예열을 마치지 못했습니다. 원인={}", e.getClass().getSimpleName());
    }
  }

  Result lastResult() {
    return lastResult;
  }

  private void warm(int port) throws InterruptedException {
    long started = System.nanoTime();
    long end = started + budget.toNanos();
    long deadline = end - Math.min(CLEANUP_RESERVE.toNanos(), budget.toNanos() / 4);
    if (started >= deadline) {
      return;
    }
    var sessionId = new AtomicReference<String>();
    ExecutorService storage =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("startup-warmup-session").factory());
    try {
      if (!finished(storage.submit(() -> openSession(sessionId, deadline)), deadline)) {
        log.warn("기동 예열 세션을 정한 시간 안에 만들지 못해 예열을 건너뜁니다.");
        return;
      }
      String csrf = UUID.randomUUID().toString();
      String cookie =
          SessionCookieConfig.MEMBER_COOKIE_NAME
              + "="
              + Base64.getEncoder().encodeToString(sessionId.get().getBytes(StandardCharsets.UTF_8))
              + "; "
              + CSRF_COOKIE
              + "="
              + csrf;
      send(port, cookie, csrf, started, deadline);
    } finally {
      Future<?> deleted =
          storage.submit(
              () -> {
                if (sessionId.get() != null) {
                  sessions.deleteById(sessionId.get());
                }
              });
      storage.shutdown();
      if (!finished(deleted, end)) {
        log.warn("기동 예열 세션 삭제가 늦어 뒤에서 마칩니다.");
      }
    }
  }

  private void openSession(AtomicReference<String> sessionId, long deadline) {
    Session session = sessions.createSession();
    sessionId.set(session.getId());
    SecurityContext security = SecurityContextHolder.createEmptyContext();
    security.setAuthentication(
        new StaffAuthentication(
            new StaffPrincipal(ABSENT_ID, ABSENT_ID, ABSENT_ID, "기동 예열", StaffRole.OWNER)));
    List<Runnable> steps =
        List.of(
            () -> session.setMaxInactiveInterval(budget.plusMinutes(1)),
            () ->
                session.setAttribute(
                    AbsoluteSessionTimeoutFilter.KIND_ATTRIBUTE, SessionKind.MEMBER),
            () ->
                session.setAttribute(
                    AbsoluteSessionTimeoutFilter.ISSUED_AT_ATTRIBUTE, clock.instant()),
            () ->
                session.setAttribute(
                    HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, security),
            () -> sessions.save(session));
    for (Runnable step : steps) {
      if (System.nanoTime() - deadline >= 0) {
        return;
      }
      step.run();
    }
  }

  private static boolean finished(Future<?> work, long deadline) throws InterruptedException {
    try {
      work.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      return true;
    } catch (TimeoutException e) {
      return false;
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException cause) {
        throw cause;
      }
      throw new IllegalStateException(e.getCause());
    }
  }

  private void send(int port, String cookie, String csrf, long started, long deadline)
      throws InterruptedException {
    AtomicIntegerArray outcomes = new AtomicIntegerArray(4);
    AtomicIntegerArray statuses = new AtomicIntegerArray(CALLS.size());
    HttpClient client =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .proxy(HttpClient.Builder.NO_PROXY)
            .build();
    ExecutorService workers = Executors.newFixedThreadPool(WORKERS);
    int round = 0;
    int health = 0;
    int readiness = 0;
    try {
      for (; round < rounds && System.nanoTime() < deadline; round++) {
        List<Future<?>> pending = new ArrayList<>();
        int current = round;
        pending.add(workers.submit(() -> resultReads.round(current, secondsBefore(deadline))));
        for (int index = 0; index < CALLS.size(); index++) {
          int slot = index;
          pending.add(
              workers.submit(
                  () -> {
                    int status =
                        call(client, port, cookie, csrf, CALLS.get(slot), timeoutBefore(deadline));
                    statuses.set(slot, status);
                    outcomes.incrementAndGet(
                        status >= 500 ? 2 : status >= 400 ? 1 : status > 0 ? 0 : 3);
                  }));
        }
        for (Future<?> future : pending) {
          try {
            future.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
          } catch (ExecutionException | TimeoutException e) {
            future.cancel(true);
            outcomes.incrementAndGet(3);
          }
        }
        if (round == 0) {
          health = probe(client, port, "/actuator/health", deadline);
          readiness = probe(client, port, "/actuator/health/readiness", deadline);
        }
      }
    } finally {
      workers.shutdownNow();
      client.shutdownNow();
    }
    List<Integer> last = new ArrayList<>();
    for (int index = 0; index < CALLS.size(); index++) {
      last.add(statuses.get(index));
    }
    lastResult =
        new Result(
            round,
            outcomes.get(0),
            outcomes.get(1),
            outcomes.get(2),
            outcomes.get(3),
            List.copyOf(last),
            health,
            readiness);
    int total = outcomes.get(0) + outcomes.get(1) + outcomes.get(2) + outcomes.get(3);
    if (outcomes.get(0) * 2 < total) {
      log.warn("기동 예열 요청의 절반 넘게 2xx가 아닙니다. 예열 효과가 작을 수 있습니다.");
    }
    log.info(
        "기동 예열 완료: {}바퀴, 2xx {}건, 4xx {}건, 5xx {}건, 연결 실패 {}건, 예열 중 health {} readiness {}, {}ms",
        round,
        outcomes.get(0),
        outcomes.get(1),
        outcomes.get(2),
        outcomes.get(3),
        health,
        readiness,
        Duration.ofNanos(System.nanoTime() - started).toMillis());
  }

  private static int probe(HttpClient client, int port, String path, long deadline) {
    Duration left = Duration.ofNanos(deadline - System.nanoTime());
    if (!left.isPositive()) {
      return 0;
    }
    return status(
        client,
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET(),
        left.compareTo(PROBE_TIMEOUT) < 0 ? left : PROBE_TIMEOUT);
  }

  private static int status(HttpClient client, HttpRequest.Builder request, Duration timeout) {
    Future<HttpResponse<Void>> response =
        client.sendAsync(request.timeout(timeout).build(), HttpResponse.BodyHandlers.discarding());
    try {
      return response.get(timeout.toNanos(), TimeUnit.NANOSECONDS).statusCode();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return 0;
    } catch (ExecutionException | TimeoutException e) {
      return 0;
    } finally {
      response.cancel(true);
    }
  }

  private static Duration timeoutBefore(long deadline) {
    long left = Math.max(TimeUnit.MILLISECONDS.toNanos(1), deadline - System.nanoTime());
    return left < REQUEST_TIMEOUT.toNanos() ? Duration.ofNanos(left) : REQUEST_TIMEOUT;
  }

  private static int secondsBefore(long deadline) {
    return (int) timeoutBefore(deadline).plusSeconds(1).toSeconds();
  }

  private int call(
      HttpClient client, int port, String cookie, String csrf, Call call, Duration timeout) {
    HttpRequest.Builder request =
        HttpRequest.newBuilder(
                URI.create(
                    "http://127.0.0.1:"
                        + port
                        + call.path()
                            .replace(
                                TODAY_PLACEHOLDER,
                                LocalDate.now(clock.withZone(SEOUL)).toString())))
            .header("Cookie", cookie)
            .header(ClientBuildMetricsFilter.HEADER, ClientBuildMetricsFilter.WARMUP_LABEL)
            .header(WarmupRequestToken.HEADER, WarmupRequestToken.value())
            .header(CSRF_HEADER, csrf);
    if (call.body() == null) {
      request.GET();
    } else {
      request
          .header("Content-Type", "application/json")
          .header("If-Match", "1")
          .method(call.method(), HttpRequest.BodyPublishers.ofString(call.body()));
    }
    return status(client, request, timeout);
  }
}
