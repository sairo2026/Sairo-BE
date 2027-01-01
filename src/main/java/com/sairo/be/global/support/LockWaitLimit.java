package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.time.Duration;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Profile("!migrate")
@Component
public class LockWaitLimit {

  private static final long RETRY_MILLIS = 50;

  private final JdbcClient jdbcClient;
  private final Duration limit;

  public LockWaitLimit(
      JdbcClient jdbcClient, @Value("${sairo.lock-wait.limit:PT2S}") Duration limit) {
    this.jdbcClient = jdbcClient;
    this.limit = limit;
  }

  public void applyToTransaction() {
    lockTimeout(attempts().remainingMillis() + "ms");
  }

  public void refresh() {
    if (TransactionSynchronizationManager.getResource(this) != null) {
      applyToTransaction();
    }
  }

  public <T> T within(Supplier<T> acquisition) {
    String previous =
        jdbcClient.sql("SELECT current_setting('lock_timeout')").query(String.class).single();
    applyToTransaction();
    T acquired;
    try {
      acquired = acquisition.get();
    } catch (RuntimeException failed) {
      if (LockConflicts.isLockConflict(failed)) {
        throw new BusinessException(ErrorCode.VERSION_CONFLICT);
      }
      throw failed;
    }
    lockTimeout(previous);
    return acquired;
  }

  public Attempts start() {
    return new Attempts(System.nanoTime() + limit.toNanos());
  }

  public void join(Attempts attempts) {
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void suspend() {
            TransactionSynchronizationManager.unbindResource(LockWaitLimit.this);
          }

          @Override
          public void resume() {
            TransactionSynchronizationManager.bindResource(LockWaitLimit.this, attempts);
          }

          @Override
          public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(LockWaitLimit.this);
          }
        });
    TransactionSynchronizationManager.bindResource(this, attempts);
  }

  public Attempts attempts() {
    Attempts joined = (Attempts) TransactionSynchronizationManager.getResource(this);
    if (joined != null) {
      return joined;
    }
    Attempts started = start();
    join(started);
    return started;
  }

  private void lockTimeout(String value) {
    jdbcClient
        .sql("SELECT set_config('lock_timeout', :limit, true)")
        .param("limit", value)
        .query(String.class)
        .single();
  }

  public static final class Attempts {

    private final long deadline;

    private Attempts(long deadline) {
      this.deadline = deadline;
    }

    public void until(BooleanSupplier acquired) {
      long remaining = remainingMillis();
      while (!acquired.getAsBoolean()) {
        try {
          Thread.sleep(Math.min(RETRY_MILLIS, remaining));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        remaining = remainingMillis();
      }
    }

    private long remainingMillis() {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw new BusinessException(ErrorCode.VERSION_CONFLICT);
      }
      return Math.max(1, Duration.ofNanos(remaining).toMillis());
    }
  }
}
