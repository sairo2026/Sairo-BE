package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DelegatingDataSource;

public final class RuntimeRoleDataSource extends DelegatingDataSource {

  @TestConfiguration(proxyBeanMethods = false)
  public static class Config {

    @Bean
    static BeanPostProcessor runtimeRoleDataSource() {
      return new BeanPostProcessor() {
        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
          return bean instanceof HikariDataSource shared ? new RuntimeRoleDataSource(shared) : bean;
        }
      };
    }
  }

  @FunctionalInterface
  public interface Work {
    void run() throws Exception;
  }

  private final HikariDataSource shared;
  private volatile HikariDataSource restricted;

  private RuntimeRoleDataSource(HikariDataSource shared) {
    super(shared);
    this.shared = shared;
  }

  public static void as(DataSource dataSource, String role, Work work) throws Exception {
    dataSource.unwrap(RuntimeRoleDataSource.class).as(role, work);
  }

  @Override
  public Connection getConnection() throws SQLException {
    HikariDataSource pool = restricted;
    return pool == null ? shared.getConnection() : pool.getConnection();
  }

  private void as(String role, Work work) throws Exception {
    assertThat(restricted).isNull();
    try (HikariDataSource pool = open(role)) {
      restricted = pool;
      try {
        assertThat(currentUser()).isEqualTo(role);
        work.run();
      } finally {
        restricted = null;
      }
      await()
          .atMost(Duration.ofSeconds(20))
          .until(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0);
    }
  }

  private String currentUser() throws SQLException {
    try (Connection connection = getConnection();
        var statement = connection.createStatement();
        var result = statement.executeQuery("SELECT current_user")) {
      result.next();
      return result.getString(1);
    }
  }

  private HikariDataSource open(String role) {
    HikariConfig config = new HikariConfig();
    config.setPoolName(role);
    config.setJdbcUrl(shared.getJdbcUrl());
    config.setUsername(shared.getUsername());
    config.setPassword(shared.getPassword());
    config.setMaximumPoolSize(shared.getMaximumPoolSize());
    config.setConnectionTimeout(shared.getConnectionTimeout());
    config.addDataSourceProperty("options", "-c role=" + role);
    return new HikariDataSource(config);
  }
}
