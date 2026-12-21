package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import java.io.IOException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

class ProdDatasourceTlsTest {

  private static final Map<String, Object> DB =
      Map.of("DB_HOST", "db.example.internal", "DB_NAME", "sairo");

  private static StandardEnvironment environment(String resource, Map<String, Object> overrides)
      throws IOException {
    StandardEnvironment environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    environment.getPropertySources().addFirst(new MapPropertySource("overrides", overrides));
    for (PropertySource<?> source :
        new YamlPropertySourceLoader().load(resource, new ClassPathResource(resource))) {
      environment.getPropertySources().addLast(source);
    }
    return environment;
  }

  @Test
  void 운영_DB_연결은_기본으로_TLS를_요구한다() throws IOException {
    StandardEnvironment prod = environment("application-prod.yml", DB);
    assertThat(prod.getProperty("spring.datasource.url"))
        .isEqualTo(
            "jdbc:postgresql://db.example.internal:5432/sairo?sslmode=require&logServerErrorDetail=false");
    assertThat(prod.getProperty("spring.jpa.properties.hibernate.jdbc.log.errors", Boolean.class))
        .isFalse();
    assertThat(prod.getProperty("spring.jpa.properties.hibernate.jdbc.log.warnings", Boolean.class))
        .isFalse();
  }

  @Test
  void 마이그레이션_DB_연결도_기본으로_TLS를_요구한다() throws IOException {
    assertThat(environment("application-migrate.yml", DB).getProperty("spring.flyway.url"))
        .isEqualTo(
            "jdbc:postgresql://db.example.internal:5432/sairo?sslmode=require&logServerErrorDetail=false");
  }

  @Test
  void 격리_시험_환경은_연결_보안_수준을_바꿀_수_있다() throws IOException {
    Map<String, Object> overrides = new java.util.HashMap<>(DB);
    overrides.put("DB_SSL_MODE", "disable");
    assertThat(environment("application-migrate.yml", overrides).getProperty("spring.flyway.url"))
        .endsWith("?sslmode=disable&logServerErrorDetail=false");
  }

  @Test
  void 운영_연결_풀은_유휴_연결을_2분마다_확인하고_환경값으로_바꿀_수_있다() throws IOException {
    HikariConfig defaults = new HikariConfig();
    Binder.get(environment("application-prod.yml", DB))
        .bind(
            "spring.datasource.hikari",
            org.springframework.boot.context.properties.bind.Bindable.ofInstance(defaults));
    assertThat(defaults.getKeepaliveTime()).isEqualTo(120_000L);
    assertThat(defaults.getKeepaliveTime()).isLessThan(defaults.getMaxLifetime());

    Map<String, Object> overrides = new java.util.HashMap<>(DB);
    overrides.put("SAIRO_DB_KEEPALIVE_TIME", "60000");
    HikariConfig tuned = new HikariConfig();
    Binder.get(environment("application-prod.yml", overrides))
        .bind(
            "spring.datasource.hikari",
            org.springframework.boot.context.properties.bind.Bindable.ofInstance(tuned));
    assertThat(tuned.getKeepaliveTime()).isEqualTo(60_000L);
  }
}
