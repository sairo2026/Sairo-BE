package com.sairo.be.global.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@IntegrationTest
class SideReadsDeadlineIntegrationTest {

  private static final long LOCK = 7_340_169L;
  private static final Duration SHORT = Duration.ofSeconds(1);
  private static final Duration PROMPT = Duration.ofSeconds(4);

  @Autowired private DataSource dataSource;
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

  private static void pause() {
    try {
      TimeUnit.MILLISECONDS.sleep(10);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
