package com.sairo.be.domain.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "server.address=127.0.0.1",
      "server.tomcat.threads.max=2",
      "server.tomcat.threads.min-spare=2",
      "sairo.warmup.enabled=false"
    })
class LoginFailureRequestThreadIntegrationTest extends AuthIntegrationTestBase {

  @LocalServerPort private int port;
  @Autowired private MeterRegistry meterRegistry;

  @DynamicPropertySource
  static void settings(DynamicPropertyRegistry registry) {
    registry.add("sairo.auth.login-failure-floor", () -> "5s");
  }

  @Test
  void 로그인_실패가_몰려도_기다리는_동안_요청_스레드를_붙잡지_않는다() throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      long started = System.nanoTime();
      var failures =
          IntStream.range(0, 12)
              .mapToObj(i -> client.sendAsync(login(i), HttpResponse.BodyHandlers.ofString()))
              .toList();
      CompletableFuture.allOf(failures.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
      Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

      for (var failure : failures) {
        HttpResponse<String> response = failure.join();
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(response.body())
            .contains("\"code\":\"INVALID_CREDENTIALS\"", "\"failedAttempts\":1")
            .contains("\"traceId\":\"" + response.headers().firstValue("X-Trace-Id").orElseThrow());
        assertThat(response.headers().allValues("Set-Cookie"))
            .noneMatch(cookie -> cookie.startsWith(AuthFlowSupport.SESSION_COOKIE_NAME));
      }
      assertThat(elapsed).isBetween(Duration.ofSeconds(5), Duration.ofSeconds(20));
    }
    assertRecordedUntilAnswered(12);
  }

  private void assertRecordedUntilAnswered(int requests) throws Exception {
    Timer latency = latency();
    for (int i = 0; i < 100 && (latency == null || latency.count() < requests); i++) {
      TimeUnit.MILLISECONDS.sleep(50);
      latency = latency();
    }
    assertThat(latency).isNotNull();
    assertThat(latency.count()).isEqualTo(requests);
    assertThat(latency.mean(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(4_900);
  }

  private Timer latency() {
    return meterRegistry
        .find("sairo_request_latency")
        .tag("group", "auth")
        .tag("kind", "write")
        .timer();
  }

  private HttpRequest login(int index) {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/auth/login"))
        .header("Content-Type", "application/json")
        .header("Cookie", "XSRF-TOKEN=" + AuthFlowSupport.CSRF_VALUE)
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)
        .POST(
            HttpRequest.BodyPublishers.ofString(
                "{\"email\":\"nobody" + index + "@example.com\",\"password\":\"Wrong-pass#12\"}"))
        .build();
  }
}
