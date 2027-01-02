package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class OverlappingRequests {

  private OverlappingRequests() {}

  public static <T> T secondWaitsForFirst(
      TransactionTemplate transaction, JdbcTemplate jdbc, Callable<?> first, Callable<T> second)
      throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<T> running =
          transaction.execute(
              held -> {
                try {
                  first.call();
                } catch (Exception failed) {
                  throw new IllegalStateException(failed);
                }
                Future<T> submitted = pool.submit(second);
                awaitBlocked(jdbc, submitted);
                return submitted;
              });
      return running.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void awaitBlocked(JdbcTemplate jdbc, Future<?> second) {
    List<Integer> waiting = List.of();
    for (int i = 0; i < 300 && waiting.isEmpty() && !second.isDone(); i++) {
      jdbc.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          jdbc.queryForList(
              "SELECT DISTINCT pid FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY"
                  + " (pg_blocking_pids(pid))",
              Integer.class);
    }
    assertThat(waiting).hasSize(1);
    assertThat(second.isDone()).isFalse();
  }
}
