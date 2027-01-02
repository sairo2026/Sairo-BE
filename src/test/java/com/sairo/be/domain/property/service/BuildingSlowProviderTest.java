package com.sairo.be.domain.property.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class BuildingSlowProviderTest {

  private static final Duration LIMIT = Duration.ofSeconds(5);
  private static final BuildingParcel PARCEL =
      BuildingParcel.fromBuildingKey("4183031021" + "1" + "0066" + "0000" + "007779").orElseThrow();

  private final CountDownLatch finished = new CountDownLatch(1);
  private final ExecutorService workers = Executors.newCachedThreadPool();
  private HttpServer server;
  private BuildingLookupSettings settings;

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setExecutor(workers);
    server.createContext("/silent", exchange -> await());
    server.createContext(
        "/partial",
        exchange -> {
          exchange.sendResponseHeaders(200, 0);
          exchange.getResponseBody().write("{\"results\":".getBytes(StandardCharsets.UTF_8));
          exchange.getResponseBody().flush();
          await();
        });
    server.start();
  }

  private void await() {
    try {
      finished.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
    }
  }

  @AfterEach
  void stop() {
    finished.countDown();
    server.stop(0);
    workers.shutdownNow();
  }

  private void settings(String path) {
    String base = "http://127.0.0.1:" + server.getAddress().getPort() + path;
    settings = new BuildingLookupSettings(true, "hub", "juso", base, base, 300, 300, 1_000, 100);
  }

  @Test
  @Timeout(30)
  void 답이_없거나_본문이_중간에_멈춰도_제한_시간_안에_조회불가로_끝난다() {
    for (String path : new String[] {"/silent", "/partial"}) {
      settings(path);
      long began = System.nanoTime();
      assertThat(new BuildingAddressSearchClient(settings).search("가상로", () -> true).outcome())
          .as(path)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
      assertThat(new BuildingRegisterClient(settings).titles(PARCEL, () -> true).outcome())
          .as(path)
          .isEqualTo(BuildingUpstream.Outcome.UNAVAILABLE);
      assertThat(Duration.ofNanos(System.nanoTime() - began)).as(path).isLessThan(LIMIT);
    }
  }
}
