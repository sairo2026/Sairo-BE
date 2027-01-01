package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.PlatformTransactionManager;

@IntegrationTest
class SideReadsDeadlineIntegrationTest {

  private static final long LOCK = 7_340_169L;
  private static final Duration SHORT = Duration.ofSeconds(1);
  private static final Duration PROMPT = Duration.ofSeconds(4);
  private static final int CANCEL_ROUNDS = 200;

  @Autowired private DataSource dataSource;
  @Autowired private JdbcConnectionDetails connectionDetails;
  @Autowired private PlatformTransactionManager transactions;
  @Autowired private JdbcTemplate jdbcTemplate;

  private final AtomicInteger laterReads = new AtomicInteger();
  private Connection blocker;

  @BeforeEach
  void block() throws SQLException {
    blocker = dataSource.getConnection();
    try (var statement = blocker.createStatement()) {
      statement.execute("SELECT pg_advisory_lock(" + LOCK + ")");
    }
  }

  @AfterEach
  void release() throws SQLException {
    try (var statement = blocker.createStatement()) {
      statement.execute("SELECT pg_advisory_unlock(" + LOCK + ")");
    } finally {
      blocker.close();
    }
  }

  @Test
  void 잠금에_걸린_추가_조회는_마감_시각에_끊기고_연결을_돌려준다() {
    SideReads reads = new SideReads(transactions, dataSource, SHORT);
    long started = System.nanoTime();

    assertThatThrownBy(() -> reads.run(scope -> blockedBeside(scope).get()))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));

    assertThat(since(started)).isBetween(SHORT, PROMPT);
    assertReturned(reads);
  }

  @Test
  void 본_조회가_잠금에_걸려도_같은_마감_시각에_끊기고_연결을_돌려준다() {
    SideReads reads = new SideReads(transactions, dataSource, SHORT);
    long started = System.nanoTime();

    assertThatThrownBy(
            () ->
                reads.run(
                    scope -> {
                      Supplier<Integer> side = scope.beside(() -> 1);
                      waitForLock();
                      return side.get();
                    }))
        .isInstanceOfSatisfying(
            BusinessException.class,
            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));

    assertThat(since(started)).isLessThan(PROMPT);
    assertReturned(reads);
  }

  @Test
  void 본_조회가_실패하면_마감_시각을_기다리지_않고_추가_조회를_취소한다() {
    SideReads reads = new SideReads(transactions, dataSource, Duration.ofMinutes(1));
    long started = System.nanoTime();

    assertThatThrownBy(
            () ->
                reads.run(
                    scope -> {
                      blockedBeside(scope);
                      throw new IllegalStateException("본 조회 실패");
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("본 조회 실패");

    assertReturned(reads);
    assertThat(since(started)).isLessThan(PROMPT);
  }

  @Test
  void 기다리던_요청이_중단되면_곧바로_끝나고_추가_조회를_취소한다() throws Exception {
    SideReads reads = new SideReads(transactions, dataSource, Duration.ofMinutes(1));
    var waiting = new CountDownLatch(1);
    var outcome = new CompletableFuture<Throwable>();
    Thread request =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    reads.run(
                        scope -> {
                          Supplier<Integer> side = blockedBeside(scope);
                          waiting.countDown();
                          return side.get();
                        });
                    outcome.complete(null);
                  } catch (Throwable e) {
                    outcome.complete(e);
                  }
                });
    assertThat(waiting.await(10, TimeUnit.SECONDS)).isTrue();
    long started = System.nanoTime();
    request.interrupt();

    assertThat(outcome.get(10, TimeUnit.SECONDS)).isInstanceOf(BusinessException.class);
    assertReturned(reads);
    assertThat(since(started)).isLessThan(PROMPT);
  }

  @Test
  void 추가_조회가_일찍_끝나도_마감_시각이_지나면_결과를_돌려주지_않는다() {
    SideReads reads = new SideReads(transactions, dataSource, SHORT);
    for (boolean readAgain : List.of(true, false)) {
      assertThatThrownBy(
              () ->
                  reads.run(
                      scope -> {
                        Supplier<Integer> side = scope.beside(() -> 1);
                        int value = side.get();
                        pause(SHORT.toMillis() + 50);
                        return readAgain ? side.get() : value;
                      }))
          .isInstanceOfSatisfying(
              BusinessException.class,
              e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
    }
    assertReturned(reads);
  }

  @Test
  void 취소_통신이_늦어도_요청은_바로_끝나고_연결은_취소가_끝난_뒤에_돌려준다() {
    var sending = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    try (HikariDataSource pool = twoConnections()) {
      SideReads reads =
          new SideReads(
              new DataSourceTransactionManager(pool),
              pool,
              Duration.ofMinutes(1),
              connection -> {
                sending.countDown();
                await(release);
                connection.cancelQuery();
              });
      JdbcTemplate jdbc = new JdbcTemplate(pool);
      var session = new CompletableFuture<Integer>();
      var finished = new CountDownLatch(1);
      long started = System.nanoTime();
      assertThatThrownBy(
              () ->
                  reads.run(
                      scope -> {
                        scope.beside(
                            () -> {
                              session.complete(backend(jdbc));
                              jdbc.queryForList("SELECT pg_sleep(0.3)");
                              finished.countDown();
                              return 1;
                            });
                        session.orTimeout(10, TimeUnit.SECONDS).join();
                        throw new IllegalStateException("본 조회 실패");
                      }))
          .hasMessage("본 조회 실패");
      assertThat(since(started)).isLessThan(Duration.ofMillis(300));
      await(sending);
      await(finished);
      pause(200);
      assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
      assertThat(follow(jdbc)).isNotEqualTo(session.join());

      release.countDown();
      awaitIdle(pool);
      assertThat(reads.freeReaders()).isEqualTo(SideReads.EXTRA_READERS);
      for (int i = 0; i < 20; i++) {
        follow(jdbc);
      }
    } finally {
      release.countDown();
    }
  }

  @Test
  void 취소_신호는_같은_연결을_이어_쓰는_다음_요청을_끊지_않는다() throws Exception {
    var canceled = new AtomicInteger();
    var reused = new AtomicInteger();
    try (HikariDataSource pool = twoConnections();
        ExecutorService next = Executors.newCachedThreadPool()) {
      SideReads reads = new SideReads(new DataSourceTransactionManager(pool), pool);
      JdbcTemplate jdbc = new JdbcTemplate(pool);
      for (int round = 0; round < CANCEL_ROUNDS; round++) {
        double seconds = round % 4 == 0 ? 1 : 0.001;
        long failAfter = TimeUnit.MICROSECONDS.toNanos(round % 20 * 100L);
        var session = new CompletableFuture<Integer>();
        var side = new CompletableFuture<Boolean>();
        List<Future<Integer>> followers = new ArrayList<>();
        assertThatThrownBy(
                () ->
                    reads.run(
                        scope -> {
                          scope.beside(
                              () -> {
                                session.complete(backend(jdbc));
                                try {
                                  jdbc.queryForList("SELECT pg_sleep(?)", seconds);
                                  side.complete(false);
                                } catch (RuntimeException e) {
                                  side.complete(true);
                                  throw e;
                                }
                                return 1;
                              });
                          session.orTimeout(10, TimeUnit.SECONDS).join();
                          for (int i = 0; i < 2; i++) {
                            followers.add(next.submit(() -> follow(jdbc)));
                          }
                          long until = System.nanoTime() + failAfter;
                          while (System.nanoTime() < until) {
                            Thread.onSpinWait();
                          }
                          throw new IllegalStateException("본 조회 실패");
                        }))
            .hasMessage("본 조회 실패");
        for (Future<Integer> follower : followers) {
          if (follower.get(10, TimeUnit.SECONDS).equals(session.join())) {
            reused.incrementAndGet();
          }
        }
        if (side.get(10, TimeUnit.SECONDS)) {
          canceled.incrementAndGet();
        }
        awaitIdle(pool);
      }
    }
    assertThat(canceled.get()).isGreaterThanOrEqualTo(CANCEL_ROUNDS / 4);
    assertThat(reused.get()).isGreaterThanOrEqualTo(CANCEL_ROUNDS / 4);
  }

  private static int follow(JdbcTemplate jdbc) {
    Integer session =
        jdbc.execute(
            (Connection connection) -> {
              var held = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
              int backend = backend(held);
              for (int i = 0; i < 5; i++) {
                held.queryForList("SELECT pg_sleep(0.001)");
              }
              return backend;
            });
    return session == null ? 0 : session;
  }

  private static int backend(JdbcTemplate jdbc) {
    Integer session = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
    return session == null ? 0 : session;
  }

  private static void awaitIdle(HikariDataSource pool) {
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (pool.getHikariPoolMXBean().getIdleConnections() < 2 && System.nanoTime() < limit) {
      pause();
    }
    assertThat(pool.getHikariPoolMXBean().getIdleConnections()).isEqualTo(2);
  }

  private HikariDataSource twoConnections() {
    var config = new HikariConfig();
    config.setJdbcUrl(connectionDetails.getJdbcUrl());
    config.setUsername(connectionDetails.getUsername());
    config.setPassword(connectionDetails.getPassword());
    config.setMaximumPoolSize(2);
    config.setMinimumIdle(2);
    var pool = new HikariDataSource(config);
    awaitIdle(pool);
    return pool;
  }

  private Supplier<Integer> blockedBeside(SideReads.Scope scope) {
    Supplier<Integer> side =
        scope.beside(
            () -> {
              waitForLock();
              return laterReads.incrementAndGet();
            });
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (waiters() == 0 && System.nanoTime() < limit) {
      pause();
    }
    return side;
  }

  private void waitForLock() {
    jdbcTemplate.query("SELECT pg_advisory_xact_lock(" + LOCK + ")", rs -> {});
  }

  private void assertReturned(SideReads reads) {
    long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    while ((active() > 1 || reads.freeReaders() < SideReads.EXTRA_READERS)
        && System.nanoTime() < limit) {
      pause();
    }
    assertThat(reads.freeReaders()).isEqualTo(SideReads.EXTRA_READERS);
    assertThat(active()).isEqualTo(1);
    assertThat(waiters()).isZero();
    assertThat(laterReads).hasValue(0);
    for (int i = 0; i < 12; i++) {
      assertThat(jdbcTemplate.queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
    }
  }

  private int waiters() {
    try (var statement = blocker.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted"
                    + " AND objid = "
                    + LOCK)) {
      rows.next();
      return rows.getInt(1);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private int active() {
    try {
      return dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().getActiveConnections();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Duration since(long started) {
    return Duration.ofNanos(System.nanoTime() - started);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static void pause() {
    pause(10);
  }

  private static void pause(long millis) {
    try {
      TimeUnit.MILLISECONDS.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
