package com.sairo.be.domain.migration.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

@IntegrationTest
@TestPropertySource(properties = "sairo.import.activation-undo-enabled=false")
class RoleLeakProbeIntegrationTest extends ImportIntegrationTestBase {

  private static final int ROUNDS = 50;

  @Autowired private PostgreSQLContainer postgres;
  @Autowired private DataSource dataSource;

  private void admin(String sql) throws SQLException {
    try (Connection connection =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        var statement = connection.createStatement()) {
      statement.execute("SET ROLE NONE");
      statement.execute(sql);
    }
  }

  @Test
  void 계정_역할을_바꾸고_공용_연결을_비우는_방식이_역할을_남기는지_센다() throws Exception {
    HikariDataSource pool = dataSource.unwrap(HikariDataSource.class);
    admin("CREATE ROLE leak_probe LOGIN NOINHERIT");
    int rounds = 0;
    int leaked = 0;
    try {
      for (int round = 0; round < ROUNDS; round++) {
        admin("ALTER ROLE " + postgres.getUsername() + " SET role = 'leak_probe'");
        pool.getHikariPoolMXBean().softEvictConnections();
        jdbcTemplate.queryForObject("SELECT current_user", String.class);
        admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
        pool.getHikariPoolMXBean().softEvictConnections();
        List<Connection> held = new ArrayList<>();
        int found = 0;
        for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
          Connection connection = pool.getConnection();
          held.add(connection);
          try (var statement = connection.createStatement();
              var result = statement.executeQuery("SELECT current_user")) {
            result.next();
            if ("leak_probe".equals(result.getString(1))) {
              found++;
            }
          }
        }
        for (Connection connection : held) {
          connection.close();
        }
        leaked += found;
        rounds += found > 0 ? 1 : 0;
      }
    } finally {
      admin("ALTER ROLE " + postgres.getUsername() + " RESET role");
      pool.getHikariPoolMXBean().softEvictConnections();
      admin("DROP ROLE leak_probe");
    }
    Files.createDirectories(Path.of("build"));
    Files.writeString(
        Path.of("build", "leak.txt"),
        "이전 방식: " + ROUNDS + "번 중 " + rounds + "번에서 역할이 남은 공용 연결 " + leaked + "개\n");
    assertThat(rounds).isBetween(0, ROUNDS);
  }
}
