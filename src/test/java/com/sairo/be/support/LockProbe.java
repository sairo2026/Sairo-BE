package com.sairo.be.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class LockProbe {

  public interface Step {
    void run() throws Exception;
  }

  private final JdbcTemplate jdbcTemplate;
  private final PlatformTransactionManager transactionManager;

  public LockProbe(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
    this.jdbcTemplate = jdbcTemplate;
    this.transactionManager = transactionManager;
  }

  public <R> R waiting(Step hold, Callable<R> other, Step whileWaiting) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      Future<R> running =
          new TransactionTemplate(transactionManager)
              .execute(
                  tx -> {
                    quietly(hold);
                    Future<R> submitted = pool.submit(other);
                    assertThat(waitsForUs(submitted)).isTrue();
                    quietly(whileWaiting);
                    return submitted;
                  });
      return running.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
  }

  public <R> R holding(Step hold, Callable<R> other) throws Exception {
    var pool = Executors.newSingleThreadExecutor();
    try {
      return new TransactionTemplate(transactionManager)
          .execute(
              tx -> {
                quietly(hold);
                try {
                  return pool.submit(other).get(60, TimeUnit.SECONDS);
                } catch (Exception failed) {
                  throw new IllegalStateException(failed);
                }
              });
    } finally {
      pool.shutdownNow();
    }
  }

  public void lockRow(String table, long id) {
    lock(table, id, "");
  }

  public void requireReferable(String table, long id) {
    jdbcTemplate.queryForObject(
        "SELECT id FROM " + table + " WHERE id = ? FOR KEY SHARE NOWAIT", Long.class, id);
  }

  public void requireFree(String table, long id) {
    lock(table, id, " NOWAIT");
  }

  private void lock(String table, long id, String option) {
    jdbcTemplate.queryForObject(
        "SELECT id FROM " + table + " WHERE id = ? FOR UPDATE" + option, Long.class, id);
  }

  private static void quietly(Step step) {
    try {
      step.run();
    } catch (RuntimeException failed) {
      throw failed;
    } catch (Exception failed) {
      throw new IllegalStateException(failed);
    }
  }

  private boolean waitsForUs(Future<?> other) {
    boolean waiting = false;
    for (int i = 0; i < 100 && !waiting && !other.isDone(); i++) {
      jdbcTemplate.queryForList("SELECT pg_sleep(0.1)::text", String.class);
      waiting =
          Boolean.TRUE.equals(
              jdbcTemplate.queryForObject(
                  "SELECT EXISTS (SELECT FROM pg_locks WHERE NOT granted AND pg_backend_pid() ="
                      + " ANY (pg_blocking_pids(pid)))",
                  Boolean.class));
    }
    return waiting;
  }
}
