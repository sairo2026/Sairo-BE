package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

class ConnectionPoolGrowthReproTest {

  private static final int SIZE = 5;
  private static final int ROUNDS = 1500;

  enum Mode {
    SUBMITTED,
    TOGETHER,
    TOGETHER_ON_BUSY_CPU
  }

  @Test
  void 연결이_하나뿐인_풀에서_다섯이_동시에_요청해도_모두_얻는다() throws Exception {
    Map<Mode, Integer> stranded = new EnumMap<>(Mode.class);
    List<String> details = new ArrayList<>();
    try (PostgreSQLContainer postgres =
        new PostgreSQLContainer(DockerImageName.parse("postgres:17-alpine"))) {
      postgres.start();
      for (Mode mode : Mode.values()) {
        AtomicBoolean busy = new AtomicBoolean(mode == Mode.TOGETHER_ON_BUSY_CPU);
        for (int i = 0; busy.get() && i < Runtime.getRuntime().availableProcessors(); i++) {
          Thread.ofPlatform()
              .daemon()
              .start(
                  () -> {
                    while (busy.get()) {
                      Thread.onSpinWait();
                    }
                  });
        }
        int count = 0;
        for (int round = 0; round < ROUNDS; round++) {
          String state = growOnce(postgres, mode);
          if (state != null) {
            count++;
            if (details.size() < 12) {
              details.add(mode + " round=" + round + " " + state);
            }
          }
        }
        busy.set(false);
        stranded.put(mode, count);
      }
    }
    System.out.println("POOL_GROWTH rounds=" + ROUNDS + " stranded=" + stranded + " " + details);
    assertThat(details).as("rounds=%s stranded=%s", ROUNDS, stranded).isEmpty();
  }

  private static String growOnce(PostgreSQLContainer postgres, Mode mode) throws Exception {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(postgres.getJdbcUrl());
    config.setUsername(postgres.getUsername());
    config.setPassword(postgres.getPassword());
    config.setMaximumPoolSize(SIZE);
    config.setMinimumIdle(1);
    ExecutorService executor = Executors.newFixedThreadPool(SIZE);
    try (HikariDataSource dataSource = new HikariDataSource(config)) {
      HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();
      while (pool.getIdleConnections() < 1) {
        Thread.sleep(1);
      }
      CountDownLatch held = new CountDownLatch(SIZE);
      CountDownLatch release = new CountDownLatch(1);
      AtomicInteger ready = new AtomicInteger();
      List<Future<?>> workers = new ArrayList<>();
      for (int i = 0; i < SIZE; i++) {
        workers.add(
            executor.submit(
                () -> {
                  ready.incrementAndGet();
                  while (mode != Mode.SUBMITTED && ready.get() < SIZE) {
                    Thread.onSpinWait();
                  }
                  try (Connection connection = dataSource.getConnection()) {
                    held.countDown();
                    release.await();
                    return connection.isValid(1);
                  }
                }));
      }
      String state = null;
      if (!held.await(3, TimeUnit.SECONDS)) {
        ThreadPoolExecutor adder = adder(dataSource);
        state =
            "total="
                + pool.getTotalConnections()
                + " active="
                + pool.getActiveConnections()
                + " idle="
                + pool.getIdleConnections()
                + " waiting="
                + pool.getThreadsAwaitingConnection()
                + " adderActive="
                + adder.getActiveCount()
                + " adderQueued="
                + adder.getQueue().size()
                + " heldAfter10s="
                + held.await(7, TimeUnit.SECONDS);
      }
      release.countDown();
      for (Future<?> worker : workers) {
        worker.get(40, TimeUnit.SECONDS);
      }
      return state;
    } finally {
      executor.shutdownNow();
    }
  }

  private static ThreadPoolExecutor adder(HikariDataSource dataSource) throws Exception {
    Field poolField = HikariDataSource.class.getDeclaredField("pool");
    poolField.setAccessible(true);
    Object pool = poolField.get(dataSource);
    Field adderField = pool.getClass().getDeclaredField("addConnectionExecutor");
    adderField.setAccessible(true);
    return (ThreadPoolExecutor) adderField.get(pool);
  }
}
