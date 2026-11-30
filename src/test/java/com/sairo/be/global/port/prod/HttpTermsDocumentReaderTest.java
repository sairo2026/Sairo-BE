package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.port.TermsDocumentReader;
import com.sairo.be.support.fixture.LegalSourceFixtures;
import com.sun.net.httpserver.HttpServer;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class HttpTermsDocumentReaderTest {

  private HttpServer server;
  private final AtomicReference<String> path = new AtomicReference<>();
  private volatile int status = 200;
  private volatile byte[] body = LegalSourceFixtures.MARKETING_1_0.getBytes(StandardCharsets.UTF_8);

  @BeforeEach
  void startServer() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          path.set(exchange.getRequestURI().getRawPath());
          if (status == 302) {
            exchange.getResponseHeaders().add("Location", "/coming-soon");
          }
          exchange.getResponseHeaders().add("Content-Type", "text/plain; charset=utf-8");
          byte[] payload = status == 200 ? body : new byte[0];
          exchange.sendResponseHeaders(status, payload.length == 0 ? -1 : payload.length);
          if (payload.length > 0) {
            exchange.getResponseBody().write(payload);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stopServer() {
    server.stop(0);
  }

  private HttpTermsDocumentReader reader() {
    return new HttpTermsDocumentReader("http://127.0.0.1:" + server.getAddress().getPort() + "/");
  }

  @Test
  void 약관_코드와_버전별_원문_주소에서_본문을_바이트_그대로_읽는다() {
    Optional<String> read = reader().read("MARKETING", "1.0", "/legal/marketing");

    assertThat(path.get()).isEqualTo("/legal/source/MARKETING/1.0");
    assertThat(read).contains(LegalSourceFixtures.MARKETING_1_0);
  }

  @Test
  void 게시된_원문이_없는_404는_비어_있다() {
    status = 404;

    assertThat(reader().read("CARD_REGISTRATION", "1.0", "/billing/card")).isEmpty();
  }

  @Test
  void 오류_응답과_전환_응답은_따라가지_않고_예외로_알린다() {
    status = 500;
    assertThatThrownBy(() -> reader().read("TOS", "1.1", "/legal/terms"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("500");
    status = 302;
    assertThatThrownBy(() -> reader().read("TOS", "1.1", "/legal/terms"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("302");
  }

  @Test
  void UTF_8이_아닌_본문은_예외로_알린다() {
    body = new byte[] {(byte) 0xff, (byte) 0xfe, 0x41};

    assertThatThrownBy(() -> reader().read("TOS", "1.1", "/legal/terms"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void 원문_주소에_연결하지_못하면_예외로_알린다() {
    HttpTermsDocumentReader reader = reader();
    server.stop(0);

    assertThatThrownBy(() -> reader.read("TOS", "1.1", "/legal/terms"))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void 절대_http_주소가_아니면_시작하지_않는다() {
    assertThatThrownBy(() -> new HttpTermsDocumentReader("app.sairo.agency"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new HttpTermsDocumentReader("ftp://app.sairo.agency"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new HttpTermsDocumentReader("https://app.sairo.agency?x=1"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner().withUserConfiguration(HttpTermsDocumentReader.class);

  @Test
  void 운영_프로필에서_원문_주소가_있을_때만_읽기_수단을_만든다() {
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"))
        .withPropertyValues("sairo.legal.terms-source.base-url=https://app.sairo.agency")
        .run(context -> assertThat(context).hasSingleBean(TermsDocumentReader.class));
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"))
        .withPropertyValues("sairo.legal.terms-source.base-url=")
        .run(context -> assertThat(context).doesNotHaveBean(TermsDocumentReader.class));
    runner
        .withInitializer(context -> context.getEnvironment().setActiveProfiles("prod"))
        .run(context -> assertThat(context).doesNotHaveBean(TermsDocumentReader.class));
    runner
        .withPropertyValues("sairo.legal.terms-source.base-url=https://app.sairo.agency")
        .run(context -> assertThat(context).doesNotHaveBean(TermsDocumentReader.class));
  }
}
