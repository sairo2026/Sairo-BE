package com.sairo.be.global.port.fcm;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.PushSender.Outcome;
import com.sairo.be.global.port.PushSender.PushMessage;
import com.sairo.be.global.port.PushSender.Result;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class FcmPushSenderTest {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final Instant NOW = Instant.parse("2027-01-04T03:00:00Z");
  private static final String PROJECT = "sairo-push-test";
  private static KeyPair keys;

  private final List<String> sent = Collections.synchronizedList(new ArrayList<>());
  private final List<String> bearers = Collections.synchronizedList(new ArrayList<>());
  private final List<String> tokenForms = Collections.synchronizedList(new ArrayList<>());
  private HttpServer server;
  private volatile int tokenStatus = 200;
  private volatile int status = 200;
  private volatile String answer = "{\"name\":\"projects/p/messages/1\"}";
  private volatile String retryAfter;
  private volatile boolean refuseFirstToken;
  private volatile long delayMillis;

  @BeforeAll
  static void createKey() throws Exception {
    KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    keys = generator.generateKeyPair();
  }

  @BeforeEach
  void startServer() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/token", this::token);
    server.createContext("/v1/projects/" + PROJECT + "/messages:send", this::message);
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private void token(HttpExchange exchange) throws IOException {
    tokenForms.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    reply(
        exchange,
        tokenStatus,
        tokenStatus == 200
            ? "{\"access_token\":\"access-" + tokenForms.size() + "\",\"expires_in\":3599}"
            : "{\"error\":\"invalid_grant\"}");
  }

  private void message(HttpExchange exchange) throws IOException {
    String bearer = exchange.getRequestHeaders().getFirst("Authorization");
    bearers.add(bearer);
    sent.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    if (delayMillis > 0) {
      try {
        Thread.sleep(delayMillis);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    if (retryAfter != null) {
      exchange.getResponseHeaders().add("Retry-After", retryAfter);
    }
    if (refuseFirstToken && "Bearer access-1".equals(bearer)) {
      reply(exchange, 401, "{\"error\":{\"status\":\"UNAUTHENTICATED\"}}");
      return;
    }
    reply(exchange, status, answer);
  }

  private static void reply(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    try (exchange) {
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
    } catch (IOException e) {
      if (status == 200) {
        return;
      }
      throw e;
    }
  }

  private String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private static String account() {
    String pem =
        "-----BEGIN "
            + "PRIVATE KEY-----\n"
            + Base64.getMimeEncoder().encodeToString(keys.getPrivate().getEncoded())
            + "\n-----END PRIVATE KEY-----\n";
    return Base64.getEncoder()
        .encodeToString(
            MAPPER.writeValueAsBytes(
                Map.of(
                    "client_email",
                    "push@sairo-push-test.example",
                    "private_key_id",
                    "key-1",
                    "private_key",
                    pem)));
  }

  private FcmPushSender sender(String projectId, String account) {
    return new FcmPushSender(
        true,
        projectId,
        account,
        base(),
        base() + "/token",
        Duration.ofMillis(700),
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private FcmPushSender sender() {
    return sender(PROJECT, account());
  }

  private static PushMessage message(boolean installation) {
    return new PushMessage(
        installation,
        "device-address",
        77,
        "방문 안내",
        "방문 일정에 새 소식이 있습니다.",
        false,
        NOW.plusSeconds(600));
  }

  private void error(int status, String code, String detail) {
    this.status = status;
    this.answer =
        "{\"error\":{\"status\":\""
            + code
            + "\",\"details\":["
            + (detail == null ? "" : "{\"errorCode\":\"" + detail + "\"}")
            + "]}}";
  }

  @Test
  void 고정_문구와_알림_번호만_보내고_접근_토큰은_다시_쓴다() throws Exception {
    FcmPushSender sender = sender();
    assertThat(sender.send(message(true)).outcome()).isEqualTo(Outcome.ACCEPTED);
    assertThat(sender.send(message(false)).outcome()).isEqualTo(Outcome.ACCEPTED);

    assertThat(tokenForms).hasSize(1);
    assertThat(bearers).containsExactly("Bearer access-1", "Bearer access-1");
    JsonNode first = MAPPER.readTree(sent.getFirst()).path("message");
    assertThat(first.path("fid").asString()).isEqualTo("device-address");
    assertThat(first.has("token")).isFalse();
    assertThat(first.path("data"))
        .isEqualTo(MAPPER.readTree("{\"notificationId\":\"77\",\"v\":\"1\"}"));
    assertThat(first.path("notification").path("title").asString()).isEqualTo("방문 안내");
    assertThat(first.path("android").path("ttl").asString()).isEqualTo("600s");
    assertThat(first.path("android").path("notification"))
        .isEqualTo(
            MAPPER.readTree(
                "{\"channel_id\":\"sairo_optional\",\"tag\":\"n-77\",\"visibility\":\"PRIVATE\"}"));
    assertThat(first.path("apns").path("headers").path("apns-collapse-id").asString())
        .isEqualTo("n-77");
    JsonNode second = MAPPER.readTree(sent.get(1)).path("message");
    assertThat(second.path("token").asString()).isEqualTo("device-address");
    assertThat(second.has("fid")).isFalse();
  }

  @Test
  void 서비스_계정으로_서명한_요청으로_접근_토큰을_받는다() throws Exception {
    sender().send(message(true));

    String form = tokenForms.getFirst();
    String assertion =
        URLDecoder.decode(form.substring(form.indexOf("assertion=") + 10), StandardCharsets.UTF_8);
    String[] parts = assertion.split("\\.");
    JsonNode claims = MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));
    assertThat(claims.path("iss").asString()).isEqualTo("push@sairo-push-test.example");
    assertThat(claims.path("aud").asString()).isEqualTo(base() + "/token");
    assertThat(claims.path("scope").asString())
        .isEqualTo("https://www.googleapis.com/auth/firebase.messaging");
    assertThat(claims.path("exp").asLong() - claims.path("iat").asLong()).isEqualTo(3600);
    Signature verifier = Signature.getInstance("SHA256withRSA");
    verifier.initVerify(keys.getPublic());
    verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
    assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
  }

  @Test
  void 등록이_사라진_기기와_프로젝트_오류를_구분한다() {
    error(404, "NOT_FOUND", "UNREGISTERED");
    assertThat(sender().send(message(true)))
        .isEqualTo(Result.of(Outcome.UNREGISTERED, "UNREGISTERED"));

    error(404, "NOT_FOUND", null);
    assertThat(sender().send(message(true)))
        .isEqualTo(Result.of(Outcome.UNAUTHORIZED, "NOT_FOUND"));
  }

  @Test
  void 한_기기의_거절과_전체_자격_거절을_구분한다() {
    error(400, "INVALID_ARGUMENT", "INVALID_ARGUMENT");
    assertThat(sender().send(message(true)).outcome()).isEqualTo(Outcome.REJECTED);
    error(403, "PERMISSION_DENIED", "SENDER_ID_MISMATCH");
    assertThat(sender().send(message(true)).outcome()).isEqualTo(Outcome.REJECTED);
    error(403, "PERMISSION_DENIED", null);
    assertThat(sender().send(message(true)).outcome()).isEqualTo(Outcome.UNAUTHORIZED);
    error(401, "UNAUTHENTICATED", "THIRD_PARTY_AUTH_ERROR");
    assertThat(sender().send(message(true)))
        .isEqualTo(Result.of(Outcome.RETRY, "THIRD_PARTY_AUTH_ERROR"));
  }

  @Test
  void 속도_제한과_서버_오류는_기다릴_시간을_함께_돌려준다() {
    error(429, "RESOURCE_EXHAUSTED", "QUOTA_EXCEEDED");
    retryAfter = "120";
    assertThat(sender().send(message(true)))
        .isEqualTo(new Result(Outcome.THROTTLED, "QUOTA_EXCEEDED", Duration.ofSeconds(120)));
    error(503, "UNAVAILABLE", "UNAVAILABLE");
    retryAfter = "Mon, 4 Jan 2027 03:05:00 GMT";
    assertThat(sender().send(message(true)))
        .isEqualTo(new Result(Outcome.RETRY, "UNAVAILABLE", Duration.ofMinutes(5)));
  }

  @Test
  void 응답이_늦거나_연결할_수_없으면_다시_보낼_대상이다() {
    delayMillis = 2000;
    assertThat(sender().send(message(true))).isEqualTo(Result.of(Outcome.RETRY, "TIMEOUT"));
    FcmPushSender sender = sender();
    server.stop(0);
    assertThat(sender.send(message(true))).isEqualTo(Result.of(Outcome.RETRY, "CONNECTION_FAILED"));
  }

  @Test
  void 자격이_틀리면_보내지_않고_만료된_접근_토큰은_한_번만_새로_받는다() {
    tokenStatus = 400;
    assertThat(sender().send(message(true)))
        .isEqualTo(Result.of(Outcome.UNAUTHORIZED, "TOKEN_REJECTED"));
    assertThat(sent).isEmpty();

    tokenStatus = 200;
    tokenForms.clear();
    refuseFirstToken = true;
    assertThat(sender().send(message(true)).outcome()).isEqualTo(Outcome.ACCEPTED);
    assertThat(bearers).containsExactly("Bearer access-1", "Bearer access-2");

    refuseFirstToken = false;
    error(401, "UNAUTHENTICATED", null);
    bearers.clear();
    assertThat(sender().send(message(true)).outcome()).isEqualTo(Outcome.UNAUTHORIZED);
    assertThat(bearers).hasSize(2);
  }

  @Test
  void 설정이_없거나_깨졌으면_오류_없이_꺼진_채로_만들어진다() {
    String broken = Base64.getEncoder().encodeToString("{\"client_email\":1}".getBytes());
    for (FcmPushSender sender :
        List.of(
            sender("", ""),
            sender(PROJECT, ""),
            sender(PROJECT, "%%%"),
            sender(PROJECT, broken),
            sender("프로젝트/../x", account()),
            new FcmPushSender(
                false,
                PROJECT,
                account(),
                base(),
                base(),
                Duration.ofSeconds(1),
                Clock.systemUTC()))) {
      assertThat(sender.ready()).isFalse();
      assertThat(sender.send(message(true)).outcome()).isEqualTo(Outcome.UNAUTHORIZED);
    }
    assertThat(tokenForms).isEmpty();
    assertThat(sent).isEmpty();
  }

  @Test
  void 계약에_적은_환경_변수_이름이_그대로_읽힌다() {
    Map<String, Object> values =
        Map.of(
            "SAIRO_PUSH_ENABLED", "a",
            "SAIRO_PUSH_FCM_PROJECT_ID", "b",
            "SAIRO_PUSH_FCM_SERVICE_ACCOUNT", "c",
            "SAIRO_NOTIFICATION_VISIT_EVENTS_ENABLED", "d",
            "SAIRO_NOTIFICATION_IMPORT_RESULT_ENABLED", "e");
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new SystemEnvironmentPropertySource("contract", values));
    assertThat(
            List.of(
                environment.getRequiredProperty("sairo.push.enabled"),
                environment.getRequiredProperty("sairo.push.fcm.project-id"),
                environment.getRequiredProperty("sairo.push.fcm.service-account"),
                environment.getRequiredProperty("sairo.notification.visit-events.enabled"),
                environment.getRequiredProperty("sairo.notification.import-result.enabled")))
        .containsExactly("a", "b", "c", "d", "e");
  }
}
