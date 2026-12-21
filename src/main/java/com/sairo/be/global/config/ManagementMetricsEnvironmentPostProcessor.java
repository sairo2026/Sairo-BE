package com.sairo.be.global.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * SAIRO_MANAGEMENT_PORT로 관리 포트가 메인 포트와 따로 정해졌을 때만 운영 지표 노출 설정을 한꺼번에 켠다. 값이 비어 있으면 환경에 아무 속성도 더하지 않아
 * 기존 동작과 같다.
 */
public class ManagementMetricsEnvironmentPostProcessor
    implements EnvironmentPostProcessor, Ordered {

  static final String SOURCE_NAME = "sairoManagementMetrics";
  static final String DEFAULT_ADDRESS = "127.0.0.1";

  @Override
  public void postProcessEnvironment(
      ConfigurableEnvironment environment, SpringApplication application) {
    Map<String, Object> properties = new LinkedHashMap<>();
    String port = environment.getProperty("sairo.management.port");
    if (port != null
        && !port.isBlank()
        && !environment.containsProperty("management.server.port")) {
      properties.put("management.server.port", port.trim());
    }
    environment.getPropertySources().addFirst(new MapPropertySource(SOURCE_NAME, properties));
    if (ManagementPortType.get(environment) != ManagementPortType.DIFFERENT) {
      environment.getPropertySources().remove(SOURCE_NAME);
      return;
    }
    properties.put("management.endpoints.web.exposure.include", "health,prometheus");
    properties.put("management.prometheus.metrics.export.enabled", "true");
    properties.put("management.endpoint.health.probes.add-additional-paths", "true");
    properties.put("server.tomcat.mbeanregistry.enabled", "true");
    if (!environment.containsProperty("management.server.address")) {
      properties.put("management.server.address", address(environment));
    }
  }

  private static String address(ConfigurableEnvironment environment) {
    String configured = environment.getProperty("sairo.management.address");
    return configured == null || configured.isBlank() ? DEFAULT_ADDRESS : configured.trim();
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }
}
