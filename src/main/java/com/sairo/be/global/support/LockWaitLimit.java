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

@Profile("!migrate")
@Component
public class LockWaitLimit {

  private static final long RETRY_MILLIS = 50;

  private final JdbcClient jdbcClient;
  private final Duration limit;

  public LockWaitLimit(
      JdbcClient jdbcClient, @Value("${sairo.lock-wait.limit:PT5S}") Duration limit) {
    this.jdbcClient = jdbcClient;
    this.limit = limit;
  }

  public void applyToTransaction() {
    lockTimeout(limit.toMillis() + "ms");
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

  public Attempts attempts() {
    return new Attempts(System.nanoTime() + limit.toNanos());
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
      while (!acquired.getAsBoolean()) {
        if (System.nanoTime() - deadline >= 0) {
          throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
        try {
          Thread.sleep(RETRY_MILLIS);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new BusinessException(ErrorCode.VERSION_CONFLICT);
        }
      }
    }
  }
}
