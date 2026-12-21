package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.TestcontainersConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
      "management.server.port=0",
      "server.address=127.0.0.1",
      "sairo.warmup.enabled=false",
      "sairo.integrations.kakao-oauth=stub",
      "kakao.admin-key=test-admin-key",
      "kakao.app-id=1234567",
      "sairo.migration.import-executor=sync",
      "sairo.support.scan-dispatch=manual"
    })
class ManagementPortIntegrationTest {

  private static final Pattern LABEL_KEY = Pattern.compile("[{,]([A-Za-z_][A-Za-z0-9_]*)=\"");

  @LocalServerPort int mainPort;
  @LocalManagementPort int managementPort;
  @Autowired ConfigurableEnvironment environment;
  @Autowired MeterRegistry registry;

  private final HttpClient client = HttpClient.newHttpClient();

  private HttpResponse<String> get(int port, String path) throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void 지표는_관리_포트에서만_나오고_메인_포트의_인증_사슬은_지표_경로를_열지_않는다() throws Exception {
    assertThat(managementPort).isNotEqualTo(mainPort);
    assertThat(environment.getPropertySources().contains("sairoManagementMetrics")).isTrue();
    assertThat(registry.getClass().getName()).contains("Prometheus");
    get(mainPort, "/api/me");

    for (String path :
        new String[] {
          "/actuator/prometheus", "/actuator/metrics", "/actuator/metrics/jvm.memory.used"
        }) {
      HttpResponse<String> main = get(mainPort, path);
      assertThat(main.statusCode()).as(path).isIn(401, 404);
      assertThat(main.body()).as(path).doesNotContain("jvm_memory", "hikaricp_");
    }
    HttpResponse<String> mainHealth = get(mainPort, "/actuator/health");
    assertThat(mainHealth.statusCode()).isNotEqualTo(200);
    assertThat(mainHealth.body()).doesNotContain("\"status\":\"UP\"");
    assertThat(get(mainPort, "/livez").statusCode()).isEqualTo(200);
    assertThat(get(mainPort, "/readyz").statusCode()).isEqualTo(200);

    HttpResponse<String> scrape = get(managementPort, "/actuator/prometheus");
    assertThat(scrape.statusCode()).isEqualTo(200);
    assertThat(scrape.body())
        .contains(
            "jvm_memory_used_bytes",
            "jvm_threads_live_threads",
            "hikaricp_connections_active{pool=",
            "hikaricp_connections_pending{pool=",
            "hikaricp_connections_timeout_total{pool=",
            "process_cpu_usage",
            "system_cpu_usage",
            "disk_free_bytes",
            "tomcat_threads_busy_threads",
            "http_server_requests_seconds_count");
    assertThat(get(managementPort, "/actuator/health").statusCode()).isEqualTo(200);
    assertThat(get(managementPort, "/actuator/health/readiness").statusCode()).isEqualTo(200);
    for (String path : new String[] {"/actuator/env", "/actuator/metrics", "/actuator/beans"}) {
      assertThat(get(managementPort, path).statusCode()).as(path).isEqualTo(404);
    }

    Matcher matcher = LABEL_KEY.matcher(scrape.body());
    while (matcher.find()) {
      assertThat(matcher.group(1))
          .as("지표 태그 키")
          .doesNotContainPattern("(?i)office|user|member|customer|email|session|account|phone");
    }
  }
}
