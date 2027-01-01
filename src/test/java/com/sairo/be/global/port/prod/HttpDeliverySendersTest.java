package com.sairo.be.global.port.prod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sairo.be.global.port.SmsSender.SmsMessage;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HttpDeliverySendersTest {
  private HttpServer server;
  private final AtomicReference<String> path = new AtomicReference<>();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final AtomicReference<String> body = new AtomicReference<>();
  private volatile int status = 200;
  private final HtmlMailRenderer renderer =
      new HtmlMailRenderer(
          "https://app.sairo.agency/email/sairo-logo.png", "https://app.sairo.agency");

  @BeforeEach
  void startServer() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          path.set(exchange.getRequestURI().getPath());
          authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
          body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          exchange.sendResponseHeaders(status, -1);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
  }

  @Test
  void resendPostsMailWithBearerKey() throws Exception {
    new ResendMailSender(baseUrl(), "test-key", "from@example.test", "사이로(SAIRO)", renderer)
        .send(
            new MailMessage("to@example.test", "제목", "본문\n\nhttps://app.sairo.agency/verify?t=1"));

    assertEquals("/emails", path.get());
    assertEquals("Bearer test-key", authorization.get());
    JsonNode json = JsonMapper.builder().build().readTree(body.get());
    assertEquals("\"사이로(SAIRO)\" <from@example.test>", json.get("from").asString());
    assertEquals("to@example.test", json.get("to").get(0).asString());
    assertEquals("제목", json.get("subject").asString());
    assertEquals("본문\n\nhttps://app.sairo.agency/verify?t=1", json.get("text").asString());
    String html = json.get("html").asString();
    assertTrue(html.startsWith("<!DOCTYPE html>"));
    assertTrue(html.contains("본문"));
    assertTrue(html.contains("링크 열기"));
    assertTrue(html.contains("https://app.sairo.agency/email/sairo-logo.png"));
  }

  @Test
  void resendRejectionFails() {
    status = 422;
    ResendMailSender sender =
        new ResendMailSender(baseUrl(), "test-key", "from@example.test", "", renderer);
    assertThrows(
        IllegalStateException.class,
        () -> sender.send(new MailMessage("to@example.test", "제목", "본문")));
  }

  @Test
  void solapiPostsSignedMessage() throws Exception {
    SolapiSmsSender sender = new SolapiSmsSender(baseUrl(), "key-1", "secret-1", "02-123-4567");
    sender.send(new SmsMessage("+82 10 1234 5678", "인증번호 안내"));

    assertEquals("/messages/v4/send", path.get());
    JsonNode message = JsonMapper.builder().build().readTree(body.get()).get("message");
    assertEquals("01012345678", message.get("to").asString());
    assertEquals("021234567", message.get("from").asString());
    assertEquals("인증번호 안내", message.get("text").asString());
    assertTrue(authorization.get().startsWith("HMAC-SHA256 apiKey=key-1, date="));
  }

  @Test
  void solapiSignatureIsHmacOfDateAndSalt() throws Exception {
    SolapiSmsSender sender = new SolapiSmsSender(baseUrl(), "key-1", "secret-1", "0212345678");
    Instant now = Instant.parse("2026-01-01T00:00:00Z");
    String header = sender.authorization(now, "salt-1");

    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec("secret-1".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    String expected =
        java.util.HexFormat.of()
            .formatHex(mac.doFinal((now + "salt-1").getBytes(StandardCharsets.UTF_8)));
    assertTrue(header.endsWith("signature=" + expected));
    assertTrue(header.contains("salt=salt-1"));
  }

  @Test
  void solapiRejectionFailsAndBadNumberIsRefused() {
    SolapiSmsSender sender = new SolapiSmsSender(baseUrl(), "key-1", "secret-1", "0212345678");
    status = 400;
    assertThrows(
        IllegalStateException.class, () -> sender.send(new SmsMessage("010-1234-5678", "본문")));
    assertThrows(IllegalArgumentException.class, () -> SolapiSmsSender.toDomestic("02-1234-5678"));
  }

  @Test
  void stalledResponseBodyDoesNotHoldTheSender() {
    CountDownLatch release = new CountDownLatch(1);
    server.createContext(
        "/stalled",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(status, 0);
          exchange.getResponseBody().write('{');
          exchange.getResponseBody().flush();
          awaitQuietly(release);
          exchange.close();
        });
    try {
      assertTimeoutPreemptively(
          Duration.ofSeconds(10),
          () ->
              new SolapiSmsSender(baseUrl() + "stalled", "key-1", "secret-1", "0212345678")
                  .send(new SmsMessage("010-1234-5678", "본문")));
    } finally {
      release.countDown();
    }
  }

  @Test
  void silentProviderEndsAsUnknownOutcomeWithinTwentySeconds() {
    CountDownLatch release = new CountDownLatch(1);
    server.createContext("/silent", exchange -> awaitQuietly(release));
    ResendMailSender sender =
        new ResendMailSender(baseUrl() + "silent", "test-key", "from@example.test", "", renderer);
    try {
      MailDeliveryException failure =
          assertTimeoutPreemptively(
              Duration.ofSeconds(20),
              () ->
                  assertThrows(
                      MailDeliveryException.class,
                      () -> sender.send(new MailMessage("to@example.test", "제목", "본문"))));
      assertTrue(failure.outcomeUnknown());
    } finally {
      release.countDown();
    }
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(30, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  void providerGuardRequiresCredentialsForSelectedProvider() {
    DeliveryProviderGuard.validate("ses", "", "from@example.test", "set", "aws", true);
    DeliveryProviderGuard.validate("resend", "key", "from@example.test", "", "solapi", false);
    DeliveryProviderGuard.validate("ses", "", "from@example.test", "set", "none", true);
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("resend", "", "from@example.test", "", "aws", true));
    assertThrows(
        IllegalStateException.class,
        () ->
            DeliveryProviderGuard.validate("ses", "", "from@example.test", "set", "solapi", true));
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("other", "", "from@example.test", "set", "aws", true));
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("ses", "", "from@example.test", "set", "other", true));
  }

  @Test
  void sesProviderRequiresFromAddressAndConfigurationSet() {
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("ses", "", "from@example.test", "", "none", false));
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("ses", "", "from@example.test", "  ", "none", false));
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("ses", "", "", "set", "none", false));
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("ses", "", "  ", "set", "none", false));
    assertThrows(
        IllegalStateException.class,
        () -> DeliveryProviderGuard.validate("resend", "key", "", "", "none", false));
  }

  @Test
  void resendRejectionClassifiesPermanentAndTransientWithoutProviderText() {
    status = 422;
    ResendMailSender sender =
        new ResendMailSender(baseUrl(), "test-key", "from@example.test", "", renderer);
    MailDeliveryException permanent =
        assertThrows(
            MailDeliveryException.class,
            () -> sender.send(new MailMessage("to@example.test", "제목", "본문")));
    assertTrue(permanent.isPermanent());
    assertEquals("RESEND_422", permanent.code());
    status = 429;
    assertFalse(
        assertThrows(
                MailDeliveryException.class,
                () -> sender.send(new MailMessage("to@example.test", "제목", "본문")))
            .isPermanent());
    status = 503;
    assertFalse(
        assertThrows(
                MailDeliveryException.class,
                () -> sender.send(new MailMessage("to@example.test", "제목", "본문")))
            .isPermanent());
  }

  @Test
  void resendKeyRevokedResponsesAreTransientSoRetryAndAlertStay() {
    for (int revoked : new int[] {401, 403}) {
      MailDeliveryException failure = ResendMailSender.classify(revoked);
      assertFalse(failure.isPermanent(), "status " + revoked);
      assertEquals("RESEND_" + revoked, failure.code());
    }
    assertTrue(ResendMailSender.classify(400).isPermanent());
    assertTrue(ResendMailSender.classify(422).isPermanent());
  }
}
