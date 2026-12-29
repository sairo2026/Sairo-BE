package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.Future;
import org.springframework.jdbc.core.JdbcTemplate;

public final class LockWaits {

  public static final String ADVISORY_KEY =
      "((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0) AND objsubid = 1";

  private LockWaits() {}

  public static void awaitBlockedByCurrentTransaction(JdbcTemplate jdbc, Future<?> blocked) {
    await(jdbc, blocked, "true");
  }

  public static int awaitAdvisoryWaiter(JdbcTemplate jdbc, Future<?> blocked, String key) {
    return await(jdbc, blocked, "locktype = 'advisory' AND " + ADVISORY_KEY, key);
  }

  public static int awaitRowWaiter(JdbcTemplate jdbc, Future<?> blocked) {
    return await(jdbc, blocked, "locktype IN ('transactionid', 'tuple')");
  }

  private static int await(
      JdbcTemplate jdbc, Future<?> blocked, String condition, Object... arguments) {
    List<Integer> waiting = List.of();
    for (int i = 0; i < 300 && waiting.isEmpty() && !blocked.isDone(); i++) {
      jdbc.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          jdbc.queryForList(
              "SELECT DISTINCT pid FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY"
                  + " (pg_blocking_pids(pid)) AND "
                  + condition,
              Integer.class,
              arguments);
    }
    assertThat(waiting).hasSize(1);
    assertThat(blocked.isDone()).isFalse();
    return waiting.get(0);
  }
}
