package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 데이터베이스와 Docker 없이 실제 서버를 띄워 관리 포트가 꺼졌을 때와 켜졌을 때의 노출 경로를 확인한다. */
class ManagementPortMetricsEndpointTest {

  private static final Pattern LABEL_KEY = Pattern.compile("[{,]([A-Za-z_][A-Za-z0-9_]*)=\"");

  @TestConfiguration(proxyBeanMethods = false)
  @ImportAutoConfiguration({
    org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration
        .class,
    org.springframework.boot.tomcat.autoconfigure.actuate.web.server
        .TomcatServletManagementContextAutoConfiguration.class,
    org.springframework.boot.tomcat.autoconfigure.metrics.TomcatMetricsAutoConfiguration.class,
    org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration.class,
    org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration.class,
    org.springframework.boot.webmvc.autoconfigure.WebMvcObservationAutoConfiguration.class,
    org.springframework.boot.webmvc.autoconfigure.actuate.endpoint.web
        .WebMvcHealthEndpointExtensionAutoConfiguration.class,
    org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration
        .class,
    org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration.class,
    org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration
        .class,
    org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration.class,
    org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration.class,
    org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration
        .class,
    org.springframework.boot.health.autoconfigure.contributor.HealthContributorAutoConfiguration
        .class,
    org.springframework.boot.health.autoconfigure.registry
        .HealthContributorRegistryAutoConfiguration.class,
    org.springframework.boot.health.autoconfigure.actuate.endpoint.HealthEndpointAutoConfiguration
        .class,
    org.springframework.boot.health.autoconfigure.actuate.endpoint
        .AvailabilityProbesAutoConfiguration.class,
    org.springframework.boot.health.autoconfigure.application
        .AvailabilityHealthContributorAutoConfiguration.class,
    org.springframework.boot.micrometer.observation.autoconfigure.ObservationAutoConfiguration
        .class,
    org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration.class,
    org.springframework.boot.micrometer.metrics.autoconfigure
        .CompositeMeterRegistryAutoConfiguration.class,
    org.springframework.boot.micrometer.metrics.autoconfigure.MetricsEndpointAutoConfiguration
        .class,
    org.springframework.boot.micrometer.metrics.autoconfigure.export.simple
        .SimpleMetricsExportAutoConfiguration.class,
    org.springframework.boot.micrometer.metrics.autoconfigure.export.prometheus
        .PrometheusMetricsExportAutoConfiguration.class,
    org.springframework.boot.micrometer.metrics.autoconfigure.jvm.JvmMetricsAutoConfiguration.class,
    org.springframework.boot.micrometer.metrics.autoconfigure.system.SystemMetricsAutoConfiguration
        .class,
    org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration.class,
    org.springframework.boot.jdbc.autoconfigure.metrics.DataSourcePoolMetricsAutoConfiguration.class
  })
  static class MinimalApplication {

    @TestComponent
    @RestController
    static class Hello {
      @GetMapping("/api/hello")
      String hello() {
        return "hello";
      }
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  @ImportAutoConfiguration({
    org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration.class,
    org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration
        .class,
    org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration
        .class,
    org.springframework.boot.security.autoconfigure.actuate.web.servlet
        .ManagementWebSecurityAutoConfiguration.class
  })
  static class SecurityLayer {

    @Bean
    SecurityFilterChain authenticatedByDefault(HttpSecurity http) throws Exception {
      return http.authorizeHttpRequests(
              authorize ->
                  authorize
                      .requestMatchers("/actuator/health", "/actuator/health/**")
                      .permitAll()
                      .requestMatchers(SecurityConfig.probeRequests(true))
                      .permitAll()
                      .requestMatchers("/api/**")
                      .permitAll()
                      .anyRequest()
                      .authenticated())
          .csrf(csrf -> csrf.disable())
          .build();
    }
  }

  private record Reply(int status, String body) {}

  private final HttpClient client = HttpClient.newHttpClient();

  private ConfigurableApplicationContext start(String... properties) {
    return start(new Class<?>[] {MinimalApplication.class}, properties);
  }

  private ConfigurableApplicationContext start(Class<?>[] sources, String... properties) {
    return new SpringApplicationBuilder(sources)
        .web(WebApplicationType.SERVLET)
        .properties(properties)
        .properties(
            "server.port=0",
            "server.address=127.0.0.1",
            "spring.main.banner-mode=off",
            "spring.datasource.url=jdbc:sqlite::memory:",
            "spring.datasource.hikari.maximum-pool-size=1")
        .run();
  }

  private Reply get(int port, String path) throws IOException, InterruptedException {
    HttpResponse<String> response =
        client.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    return new Reply(response.statusCode(), response.body());
  }

  private static int mainPort(ConfigurableApplicationContext context) {
    return ((WebServerApplicationContext) context).getWebServer().getPort();
  }

  private static int managementPort(ConfigurableApplicationContext context) {
    return Integer.parseInt(context.getEnvironment().getRequiredProperty("local.management.port"));
  }

  private static void useDataSource(ConfigurableApplicationContext context) throws Exception {
    try (Connection connection = context.getBean(DataSource.class).getConnection()) {
      assertThat(connection.isValid(1)).isTrue();
    }
  }

  @Test
  void 관리_포트_값이_없으면_메인_포트에서_health만_열리고_prometheus와_metrics는_없다() throws Exception {
    try (ConfigurableApplicationContext context = start()) {
      int main = mainPort(context);

      assertThat(get(main, "/actuator/health").status()).isEqualTo(200);
      assertThat(get(main, "/actuator/health/readiness").status()).isEqualTo(200);
      assertThat(get(main, "/actuator/prometheus").status()).isEqualTo(404);
      assertThat(get(main, "/actuator/metrics").status()).isEqualTo(404);
      assertThat(get(main, "/actuator/metrics/jvm.memory.used").status()).isEqualTo(404);
      assertThat(get(main, "/livez").status()).isEqualTo(404);
      assertThat(get(main, "/readyz").status()).isEqualTo(404);
      assertThat(managementPort(context)).isEqualTo(main);
      assertThat(
              context.getBeansOfType(io.micrometer.prometheusmetrics.PrometheusMeterRegistry.class))
          .isEmpty();
    }
  }

  @Test
  void 관리_포트를_주면_관리_포트에서만_지표를_내보내고_메인_포트에는_지표_경로가_없다() throws Exception {
    try (ConfigurableApplicationContext context = start("sairo.management.port=0")) {
      int main = mainPort(context);
      int management = managementPort(context);
      assertThat(management).isNotEqualTo(main);
      useDataSource(context);
      assertThat(get(main, "/api/hello").status()).isEqualTo(200);
      assertThat(get(main, "/api/no-such-route/1234").status()).isEqualTo(404);

      assertThat(get(main, "/actuator/prometheus").status()).isEqualTo(404);
      assertThat(get(main, "/actuator/metrics").status()).isEqualTo(404);
      assertThat(get(main, "/actuator/metrics/jvm.memory.used").status()).isEqualTo(404);
      assertThat(get(main, "/actuator/health").status()).isEqualTo(404);
      assertThat(get(main, "/livez").status()).isEqualTo(200);
      assertThat(get(main, "/readyz").status()).isEqualTo(200);

      Reply scrape = get(management, "/actuator/prometheus");
      assertThat(scrape.status()).isEqualTo(200);
      assertThat(scrape.body())
          .contains(
              "jvm_memory_used_bytes",
              "jvm_memory_max_bytes",
              "jvm_gc_memory_allocated_bytes_total",
              "jvm_gc_overhead",
              "jvm_gc_live_data_size_bytes",
              "jvm_threads_live_threads",
              "jvm_threads_peak_threads",
              "jvm_threads_states_threads",
              "hikaricp_connections_active",
              "hikaricp_connections_pending",
              "hikaricp_connections_timeout_total",
              "process_cpu_usage",
              "system_cpu_usage",
              "disk_free_bytes",
              "tomcat_threads_busy_threads",
              "tomcat_threads_config_max_threads",
              "http_server_requests_seconds_count");
      assertThat(get(management, "/actuator/health").status()).isEqualTo(200);
      assertThat(get(management, "/actuator/metrics").status()).isEqualTo(404);
      assertThat(get(management, "/actuator/env").status()).isEqualTo(404);
      assertThat(get(management, "/actuator/heapdump").status()).isEqualTo(404);

      Set<String> labelKeys = new TreeSet<>();
      Matcher matcher = LABEL_KEY.matcher(scrape.body());
      while (matcher.find()) {
        labelKeys.add(matcher.group(1));
      }
      assertThat(labelKeys).isNotEmpty();
      assertThat(labelKeys)
          .noneMatch(
              key ->
                  key.matches("(?i).*(office|user|member|customer|email|session|account|phone).*"));
    }
  }

  @Test
  void 관리_주소_환경값이_없으면_관리_서버는_루프백에만_바인딩한다() throws Exception {
    try (ConfigurableApplicationContext context = start("sairo.management.port=0")) {
      assertThat(context.getEnvironment().getProperty("management.server.address"))
          .isEqualTo("127.0.0.1");
    }
  }

  @Test
  void 메인_포트의_인증_사슬은_관리_서버에_적용되지_않고_메인_포트의_지표_경로는_인증_없이_열리지_않는다() throws Exception {
    try (ConfigurableApplicationContext context =
        start(
            new Class<?>[] {MinimalApplication.class, SecurityLayer.class},
            "sairo.management.port=0")) {
      int main = mainPort(context);
      int management = managementPort(context);

      assertThat(get(main, "/api/hello").status()).isEqualTo(200);
      assertThat(get(main, "/actuator/prometheus").status()).isIn(401, 403);
      assertThat(get(main, "/actuator/metrics").status()).isIn(401, 403);
      assertThat(get(main, "/livez").status()).isEqualTo(200);
      assertThat(get(main, "/readyz").status()).isEqualTo(200);

      Reply scrape = get(management, "/actuator/prometheus");
      assertThat(scrape.status()).isEqualTo(200);
      assertThat(scrape.body()).contains("jvm_memory_used_bytes");
      assertThat(get(management, "/actuator/health").status()).isEqualTo(200);
    }
  }
}
