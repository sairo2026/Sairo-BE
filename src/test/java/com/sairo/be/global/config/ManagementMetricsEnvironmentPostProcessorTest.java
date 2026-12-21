package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementPortType;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementServerProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;

class ManagementMetricsEnvironmentPostProcessorTest {

  private final ManagementMetricsEnvironmentPostProcessor processor =
      new ManagementMetricsEnvironmentPostProcessor();

  private StandardEnvironment environment(Map<String, Object> osEnvironment) throws IOException {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
    environment
        .getPropertySources()
        .addLast(
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, osEnvironment));
    List<PropertySource<?>> yaml =
        new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
    yaml.forEach(source -> environment.getPropertySources().addLast(source));
    return environment;
  }

  private List<String> sourceNames(StandardEnvironment environment) {
    List<String> names = new ArrayList<>();
    environment.getPropertySources().forEach(source -> names.add(source.getName()));
    return names;
  }

  @Test
  void 관리_포트_환경값이_없으면_환경에_아무_속성도_더하지_않는다() throws IOException {
    StandardEnvironment environment = environment(Map.of());
    List<String> before = sourceNames(environment);

    processor.postProcessEnvironment(environment, null);

    assertThat(sourceNames(environment)).isEqualTo(before);
    assertThat(ManagementPortType.get(environment)).isEqualTo(ManagementPortType.SAME);
    assertThat(environment.getProperty("management.server.port")).isNull();
    assertThat(environment.getProperty("management.server.address")).isNull();
    assertThat(environment.getProperty("management.endpoints.web.exposure.include"))
        .isEqualTo("health");
    assertThat(environment.getProperty("management.prometheus.metrics.export.enabled"))
        .isEqualTo("false");
    assertThat(environment.getProperty("server.tomcat.mbeanregistry.enabled")).isNull();
    assertThat(environment.getProperty("management.endpoint.health.probes.add-additional-paths"))
        .isNull();
    assertThat(environment.getProperty("management.endpoint.health.probes.enabled"))
        .isEqualTo("true");
  }

  @Test
  void 관리_포트_환경값이_비어_있거나_공백이면_꺼진_상태와_같다() throws IOException {
    for (String blank : List.of("", "   ")) {
      StandardEnvironment environment = environment(Map.of("SAIRO_MANAGEMENT_PORT", blank));
      List<String> before = sourceNames(environment);

      processor.postProcessEnvironment(environment, null);

      assertThat(sourceNames(environment)).as("값 [%s]", blank).isEqualTo(before);
      assertThat(ManagementPortType.get(environment)).isEqualTo(ManagementPortType.SAME);
      assertThat(environment.getProperty("management.endpoints.web.exposure.include"))
          .isEqualTo("health");
    }
  }

  @Test
  void 관리_포트가_꺼진_상태에서_프로퍼티_바인딩은_포트와_주소가_없다() throws IOException {
    StandardEnvironment environment = environment(Map.of());

    processor.postProcessEnvironment(environment, null);

    ManagementServerProperties properties =
        Binder.get(environment).bindOrCreate("management.server", ManagementServerProperties.class);
    assertThat(properties.getPort()).isNull();
    assertThat(properties.getAddress()).isNull();
  }

  @Test
  void 관리_포트를_주면_prometheus_노출과_루프백_주소와_Tomcat_지표를_함께_켠다() throws IOException {
    StandardEnvironment environment = environment(Map.of("SAIRO_MANAGEMENT_PORT", "9090"));

    processor.postProcessEnvironment(environment, null);

    assertThat(ManagementPortType.get(environment)).isEqualTo(ManagementPortType.DIFFERENT);
    assertThat(environment.getProperty("management.server.port")).isEqualTo("9090");
    assertThat(environment.getProperty("management.server.address")).isEqualTo("127.0.0.1");
    assertThat(environment.getProperty("management.endpoints.web.exposure.include"))
        .isEqualTo("health,prometheus");
    assertThat(environment.getProperty("management.prometheus.metrics.export.enabled"))
        .isEqualTo("true");
    assertThat(environment.getProperty("server.tomcat.mbeanregistry.enabled")).isEqualTo("true");
    assertThat(environment.getProperty("management.endpoint.health.probes.add-additional-paths"))
        .isEqualTo("true");
    ManagementServerProperties properties =
        Binder.get(environment).bindOrCreate("management.server", ManagementServerProperties.class);
    assertThat(properties.getPort()).isEqualTo(9090);
    assertThat(properties.getAddress()).isEqualTo(InetAddress.getByName("127.0.0.1"));
  }

  @Test
  void 관리_주소_환경값이_있으면_그_주소로_바인딩한다() throws IOException {
    StandardEnvironment environment =
        environment(Map.of("SAIRO_MANAGEMENT_PORT", "9090", "SAIRO_MANAGEMENT_ADDRESS", "0.0.0.0"));

    processor.postProcessEnvironment(environment, null);

    assertThat(environment.getProperty("management.server.address")).isEqualTo("0.0.0.0");
  }

  @Test
  void 관리_주소를_직접_지정한_값은_후처리기가_덮지_않는다() throws IOException {
    StandardEnvironment environment =
        environment(
            Map.of("SAIRO_MANAGEMENT_PORT", "9090", "MANAGEMENT_SERVER_ADDRESS", "10.1.2.3"));

    processor.postProcessEnvironment(environment, null);

    assertThat(environment.getProperty("management.server.address")).isEqualTo("10.1.2.3");
  }

  @Test
  void 관리_포트가_메인_포트와_같으면_켜지지_않는다() throws IOException {
    StandardEnvironment environment = environment(Map.of("SAIRO_MANAGEMENT_PORT", "8080"));
    List<String> before = sourceNames(environment);

    processor.postProcessEnvironment(environment, null);

    assertThat(sourceNames(environment))
        .doesNotContain(ManagementMetricsEnvironmentPostProcessor.SOURCE_NAME);
    assertThat(environment.getProperty("management.endpoints.web.exposure.include"))
        .isEqualTo("health");
    assertThat(environment.getProperty("management.prometheus.metrics.export.enabled"))
        .isEqualTo("false");
    assertThat(environment.getProperty("management.server.address")).isNull();
    assertThat(sourceNames(environment)).containsExactlyElementsOf(before);
  }

  @Test
  void 관리_포트_환경값이_음수면_무시해_꺼진_상태와_같고_헬스_경로를_닫지_않는다() throws IOException {
    StandardEnvironment environment = environment(Map.of("SAIRO_MANAGEMENT_PORT", "-1"));
    List<String> before = sourceNames(environment);

    processor.postProcessEnvironment(environment, null);

    assertThat(sourceNames(environment)).isEqualTo(before);
    assertThat(ManagementPortType.get(environment)).isEqualTo(ManagementPortType.SAME);
    assertThat(environment.getProperty("management.prometheus.metrics.export.enabled"))
        .isEqualTo("false");
  }

  @Test
  void 직접_지정한_management_server_port도_같은_규칙으로_켠다() throws IOException {
    StandardEnvironment environment = environment(Map.of("MANAGEMENT_SERVER_PORT", "9191"));

    processor.postProcessEnvironment(environment, null);

    assertThat(environment.getProperty("management.server.port")).isEqualTo("9191");
    assertThat(environment.getProperty("management.endpoints.web.exposure.include"))
        .isEqualTo("health,prometheus");
  }

  @Test
  void 환경값이_있어도_사용자_URI_태그_상한_설정은_그대로다() throws IOException {
    for (Map<String, Object> os :
        List.of(
            Map.<String, Object>of(), Map.<String, Object>of("SAIRO_MANAGEMENT_PORT", "9090"))) {
      StandardEnvironment environment = environment(os);

      processor.postProcessEnvironment(environment, null);

      assertThat(environment.getProperty("management.metrics.web.server.max-uri-tags"))
          .isEqualTo("1000");
      assertThat(environment.getProperty("management.metrics.distribution.percentiles-histogram"))
          .isNull();
      assertThat(environment.getProperty("management.metrics.distribution.slo")).isNull();
    }
  }

  @Test
  void 후처리기_속성_출처는_가장_먼저_조회된다() throws IOException {
    StandardEnvironment environment = environment(Map.of("SAIRO_MANAGEMENT_PORT", "9090"));

    processor.postProcessEnvironment(environment, null);

    assertThat(environment.getPropertySources().iterator().next().getName())
        .isEqualTo(ManagementMetricsEnvironmentPostProcessor.SOURCE_NAME);
  }
}
