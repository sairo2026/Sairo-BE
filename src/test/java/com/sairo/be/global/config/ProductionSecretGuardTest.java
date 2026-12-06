package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ProductionSecretGuardTest {

  private static final String LOCAL_DEFAULT = "sairo-local-dev-ticket-secret-do-not-use-in-prod";

  private static ApplicationContextRunner runner(String... profiles) {
    return new ApplicationContextRunner()
        .withInitializer(context -> context.getEnvironment().setActiveProfiles(profiles))
        .withUserConfiguration(ProductionSecretGuard.class);
  }

  private static List<String> validValues() {
    List<String> values = new ArrayList<>();
    for (String name : ProductionSecretGuard.SENSITIVE_PROPERTIES) {
      values.add(name + "=" + "x".repeat(8) + "-" + name.hashCode());
    }
    return values;
  }

  private static String[] with(String override) {
    List<String> values = validValues();
    String name = override.substring(0, override.indexOf('='));
    values.removeIf(value -> value.startsWith(name + "="));
    values.add(override);
    return values.toArray(String[]::new);
  }

  @Test
  void 운영_프로필은_모든_비밀_설정이_실제_값이면_기동한다() {
    runner("prod")
        .withPropertyValues(validValues().toArray(String[]::new))
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void 운영_프로필은_로컬_기본값이면_기동을_거부하고_이름만_알린다() {
    for (String name : ProductionSecretGuard.SENSITIVE_PROPERTIES) {
      runner("prod")
          .withPropertyValues(with(name + "=" + LOCAL_DEFAULT))
          .run(
              context -> {
                assertThat(context).getFailure().isInstanceOf(IllegalStateException.class);
                assertThat(context.getStartupFailure().getMessage())
                    .contains(name)
                    .doesNotContain(LOCAL_DEFAULT);
              });
    }
  }

  @Test
  void 운영_프로필은_빈_값이거나_설정이_없으면_기동을_거부한다() {
    for (String name : ProductionSecretGuard.SENSITIVE_PROPERTIES) {
      for (String blank : new String[] {name + "=", name + "=   ", name + "=null"}) {
        runner("prod")
            .withPropertyValues(with(blank))
            .run(context -> assertThat(context).getFailure().hasMessageContaining(name));
      }
    }
    runner("prod")
        .run(context -> assertThat(context).getFailure().hasMessageContaining("sairo.security"));
  }

  @Test
  void 운영이_아닌_프로필과_migrate는_검사하지_않는다() {
    for (String[] profiles :
        new String[][] {{}, {"local"}, {"demo"}, {"migrate"}, {"prod", "migrate"}}) {
      runner(profiles)
          .withPropertyValues(with("sairo.security.ticket-secret=" + LOCAL_DEFAULT))
          .run(
              context -> {
                assertThat(context).hasNotFailed();
                assertThat(context).doesNotHaveBean(ProductionSecretGuard.class);
              });
    }
  }
}
