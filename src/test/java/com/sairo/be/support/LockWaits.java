package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Future;
import org.springframework.jdbc.core.JdbcTemplate;

public final class LockWaits {

  private LockWaits() {}

  public static void awaitBlockedByCurrentTransaction(JdbcTemplate jdbc, Future<?> blocked) {
    boolean waiting = false;
    for (int i = 0; i < 300 && !waiting && !blocked.isDone(); i++) {
      jdbc.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbc.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() = ANY"
                      + " (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    assertThat(waiting).isTrue();
    assertThat(blocked.isDone()).isFalse();
  }
}
