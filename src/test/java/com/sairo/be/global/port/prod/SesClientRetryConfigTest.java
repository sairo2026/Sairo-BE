package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.port.MailSender.MailMessage;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sesv2.SesV2Client;

class SesClientRetryConfigTest {

  @Test
  void 메일_클라이언트는_SDK_재시도를_끄고_한_번만_시도한다() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(503, -1);
          exchange.close();
        });
    server.start();
    try {
      SesV2Client client =
          SesV2Client.builder()
              .overrideConfiguration(ProductionPortConfig.sesOverrides())
              .region(Region.AP_NORTHEAST_2)
              .credentialsProvider(
                  StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
              .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
              .build();
      SesMailSender sender =
          new SesMailSender(
              client,
              "noreply@example.test",
              "SAIRO",
              "",
              new HtmlMailRenderer(
                  "https://cdn.example.test/logo.png", "https://app.example.test"));

      try {
        sender.send(new MailMessage("user@example.test", "제목", "본문"));
        throw new AssertionError("예외가 나야 한다");
      } catch (MailDeliveryException e) {
        assertThat(e.isPermanent()).isFalse();
        assertThat(e.providerResponded()).isTrue();
        assertThat(e.outcomeUnknown()).isFalse();
      }
      assertThat(requests.get()).isEqualTo(1);
    } finally {
      server.stop(0);
    }
  }
}
