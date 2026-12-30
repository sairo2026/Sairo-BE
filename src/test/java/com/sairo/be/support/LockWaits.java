package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.Future;
import org.springframework.jdbc.core.JdbcTemplate;

public final class LockWaits {

  public static final String ADVISORY_KEY =
      "((classid::bigint << 32) | objid::bigint) = hashtextextended(?, 0) AND objsubid = 1";

  public record Lock(String acquire, String waiting, String argument) {

    public static Lock row(String table, long id) {
      return new Lock(
          "SELECT id FROM " + table + " WHERE id = " + id + " FOR UPDATE",
          "w.locktype IN ('transactionid', 'tuple') AND EXISTS (SELECT 1 FROM pg_locks r WHERE"
              + " r.pid = w.pid AND r.granted AND r.locktype = 'relation' AND r.relation ="
              + " CAST(? AS regclass) AND r.mode IN ('RowShareLock', 'RowExclusiveLock'))",
          table);
    }

    public static Lock advisory(String key) {
      return new Lock(
          "SELECT pg_advisory_xact_lock(hashtextextended('" + key + "', 0))::text",
          "w.locktype = 'advisory' AND " + ADVISORY_KEY,
          key);
    }

    public static Lock inserts(String table) {
      return new Lock(
          "LOCK TABLE " + table + " IN SHARE MODE",
          "w.locktype = 'relation' AND w.relation = CAST(? AS regclass)",
          table);
    }

    public void hold(JdbcTemplate jdbc) {
      jdbc.execute(acquire);
    }
  }

  private LockWaits() {}

  public static int awaitWaiter(JdbcTemplate jdbc, Future<?> blocked, Lock lock) {
    List<Integer> waiting = List.of();
    for (int i = 0; i < 300 && waiting.isEmpty() && !blocked.isDone(); i++) {
      jdbc.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          jdbc.queryForList(
              "SELECT DISTINCT w.pid FROM pg_locks w WHERE NOT w.granted AND pg_backend_pid() ="
                  + " ANY (pg_blocking_pids(w.pid)) AND "
                  + lock.waiting(),
              Integer.class,
              lock.argument());
    }
    assertThat(waiting).hasSize(1);
    assertThat(blocked.isDone()).isFalse();
    return waiting.get(0);
  }
}
