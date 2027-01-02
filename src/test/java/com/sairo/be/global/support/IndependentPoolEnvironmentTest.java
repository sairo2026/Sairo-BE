package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class IndependentPoolEnvironmentTest {

  private static final String PLACEHOLDER = "${sairo.independent-pool.maximum-size:4}";

  @Test
  void 배포가_쓰는_환경변수_이름으로_독립_연결_풀_크기를_바꾼다() {
    assertThat(resolve(Map.of("SAIRO_INDEPENDENT_POOL_MAXIMUM_SIZE", "3"))).isEqualTo("3");
  }

  @Test
  void 환경변수가_없으면_기본_크기를_쓴다() {
    assertThat(resolve(Map.of())).isEqualTo("4");
  }

  private static String resolve(Map<String, Object> variables) {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
    ConfigurationPropertySources.attach(environment);
    return environment.resolveRequiredPlaceholders(PLACEHOLDER);
  }
}
