package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

@IntegrationTest
class RoleConnectionLimitIntegrationTest {

  private static final String ROLE = "side_reads_limited";
  private static final int ROLE_LIMIT = 25;
  private static final int BUSINESS_POOL = 10;
  private static final int INDEPENDENT_POOL = 4;
  private static final int SERVER_MAXIMUM = BUSINESS_POOL + INDEPENDENT_POOL + 1;
  private static final int USERS = 30;
  private static final int REQUESTS = 15;

  @Autowired private JdbcTemplate jdbcTemplate;
  @Autowired private JdbcConnectionDetails connectionDetails;
  @Autowired private ObjectProvider<MeterRegistry> meterRegistry;

  private final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
  private final AtomicInteger completed = new AtomicInteger();

  @BeforeEach
  void createRole() {
    jdbcTemplate.execute(
        "CREATE ROLE " + ROLE + " LOGIN PASSWORD 'limited' CONNECTION LIMIT " + ROLE_LIMIT);
  }

  @AfterEach
  void dropRole() {
    jdbcTemplate.execute("DROP ROLE " + ROLE);
  }

  @Test
  void 두_서버가_겹쳐_계정_접속_한도가_차도_요청이_실패하지_않는다() throws Exception {
    int highest = 0;
    try (ExecutorService users = Executors.newVirtualThreadPerTaskExecutor();
        Server before = new Server()) {
      List<Future<?>> running = start(users, before);
      while (sessions() < SERVER_MAXIMUM && running.stream().anyMatch(user -> !user.isDone())) {
        TimeUnit.MILLISECONDS.sleep(10);
      }
      try (Server after = new Server()) {
        running.addAll(start(users, after));
        while (running.stream().anyMatch(user -> !user.isDone())) {
          highest = Math.max(highest, sessions());
          TimeUnit.MILLISECONDS.sleep(10);
        }
      }
    }

    assertThat(failures).isEmpty();
    assertThat(completed).hasValue(2 * USERS * REQUESTS);
    assertThat(highest).isEqualTo(ROLE_LIMIT);
  }

  private List<Future<?>> start(ExecutorService users, Server server) {
    List<Future<?>> running = new ArrayList<>();
    for (int user = 0; user < USERS; user++) {
      running.add(
          users.submit(
              () -> {
                for (int request = 0; request < REQUESTS; request++) {
                  try {
                    assertThat(server.request()).isEqualTo(4);
                    completed.incrementAndGet();
                  } catch (Throwable e) {
                    failures.add(e);
                  }
                }
              }));
    }
    return running;
  }

  private int sessions() {
    Integer count =
        jdbcTemplate.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE usename = ?", Integer.class, ROLE);
    return count == null ? 0 : count;
  }

  private final class Server implements AutoCloseable {

    private final HikariDataSource business;
    private final IndependentTransactions independent;
    private final Connection dedicated;
    private final SideReads reads;
    private final JdbcClient jdbc;

    private Server() throws SQLException {
      var config = new HikariConfig();
      config.setJdbcUrl(connectionDetails.getJdbcUrl());
      config.setUsername(ROLE);
      config.setPassword("limited");
      config.setMaximumPoolSize(BUSINESS_POOL);
      config.setMinimumIdle(5);
      business = new HikariDataSource(config);
      jdbc = JdbcClient.create(business);
      reads = new SideReads(new DataSourceTransactionManager(business), business);
      independent =
          new IndependentTransactions(
              limited(),
              meterRegistry,
              INDEPENDENT_POOL,
              Duration.ofSeconds(5),
              Duration.ofSeconds(5));
      independent.call(client -> client.sql("SELECT 1").query(Integer.class).single());
      dedicated = DriverManager.getConnection(connectionDetails.getJdbcUrl(), ROLE, "limited");
    }

    private int request() {
      independent.call(client -> one(client, 2));
      return reads.run(
          scope -> {
            List<Supplier<Integer>> besides = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
              besides.add(scope.beside(() -> one(jdbc, 10)));
            }
            return one(jdbc, 10) + besides.stream().mapToInt(Supplier::get).sum();
          });
    }

    private int one(JdbcClient client, int millis) {
      return client
          .sql("SELECT 1 FROM pg_sleep(:seconds)")
          .param("seconds", millis / 1000.0)
          .query(Integer.class)
          .single();
    }

    @Override
    public void close() throws SQLException {
      dedicated.close();
      reads.destroy();
      independent.destroy();
      business.close();
    }
  }

  private JdbcConnectionDetails limited() {
    return new JdbcConnectionDetails() {
      @Override
      public String getUsername() {
        return ROLE;
      }

      @Override
      public String getPassword() {
        return "limited";
      }

      @Override
      public String getJdbcUrl() {
        return connectionDetails.getJdbcUrl();
      }
    };
  }
}
