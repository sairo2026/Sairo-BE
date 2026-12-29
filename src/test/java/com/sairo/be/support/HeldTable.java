package com.sairo.be.support;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

public final class HeldTable {

  private HeldTable() {}

  public static <T> T during(DataSource source, String table, Duration limit, Callable<T> work)
      throws Exception {
    try (var timer = Executors.newSingleThreadScheduledExecutor();
        var blocker = source.getConnection()) {
      blocker.setAutoCommit(false);
      try (var statement = blocker.createStatement()) {
        statement.execute("LOCK TABLE public." + table + " IN ACCESS EXCLUSIVE MODE");
        var release =
            timer.schedule(
                () -> {
                  blocker.rollback();
                  return null;
                },
                limit.toMillis(),
                TimeUnit.MILLISECONDS);
        try {
          return work.call();
        } finally {
          release.cancel(false);
        }
      } finally {
        blocker.rollback();
        blocker.setAutoCommit(true);
      }
    }
  }
}
