package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.ConfigurableEnvironment;

@Import(TestcontainersConfiguration.class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "server.address=127.0.0.1",
      "sairo.warmup.enabled=false",
      "sairo.integrations.kakao-oauth=stub",
      "kakao.admin-key=test-admin-key",
      "kakao.app-id=1234567",
      "sairo.migration.import-executor=sync",
      "sairo.support.scan-dispatch=manual"
    })
class ManagementPortDisabledIntegrationTest {

  @LocalServerPort int mainPort;
  @LocalManagementPort int managementPort;
  @Autowired ConfigurableEnvironment environment;
  @Autowired MeterRegistry registry;

  private final HttpClient client = HttpClient.newHttpClient();

  private HttpResponse<String> get(String path) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + mainPort + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void 관리_포트_값이_없으면_기존_동작과_같게_메인_포트의_health만_열린다() throws Exception {
    assertThat(managementPort).isEqualTo(mainPort);
    assertThat(environment.getPropertySources().contains("sairoManagementMetrics")).isFalse();
    assertThat(environment.getProperty("management.server.port")).isNull();
    assertThat(registry.getClass().getName()).doesNotContain("Prometheus");

    assertThat(get("/actuator/health").statusCode()).isEqualTo(200);
    assertThat(get("/actuator/health/readiness").statusCode()).isEqualTo(200);
    for (String path :
        new String[] {
          "/actuator/prometheus", "/actuator/metrics", "/actuator/metrics/jvm.memory.used", "/livez"
        }) {
      HttpResponse<String> response = get(path);
      assertThat(response.statusCode()).as(path).isIn(401, 404);
      assertThat(response.body()).as(path).doesNotContain("jvm_memory");
    }
  }
}
