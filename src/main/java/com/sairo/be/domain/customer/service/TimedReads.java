package com.sairo.be.domain.customer.service;

import com.sairo.be.domain.customer.repository.FieldSearchRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import java.sql.SQLException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Component
public class TimedReads {

  private static final String QUERY_CANCELED = "57014";
  private static final int RETRY_SECONDS = 2;

  private final FieldSearchRepository repository;
  private final TransactionTemplate reads;
  private final long timeoutMillis;

  TimedReads(
      FieldSearchRepository repository,
      PlatformTransactionManager transactions,
      @Value("${sairo.property-lookup.timeout-millis:3000}") long timeoutMillis) {
    this.repository = repository;
    this.reads = new TransactionTemplate(transactions);
    this.reads.setReadOnly(true);
    this.reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    this.timeoutMillis = timeoutMillis;
  }

  public final class Budget {

    private final long began = System.nanoTime();

    boolean halfSpent() {
      return spentMillis() > timeoutMillis / 2;
    }

    public void limitNext() {
      repository.limitTime(Math.max(1, timeoutMillis - spentMillis()));
    }

    private long spentMillis() {
      return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    }
  }

  public <T> T require(Function<Budget, T> work) {
    Budget budget = new Budget();
    return within(timeoutMillis, () -> work.apply(budget))
        .orElseThrow(
            () ->
                BusinessException.withDetails(
                    ErrorCode.SERVICE_UNAVAILABLE, Map.of("retryAfterSeconds", RETRY_SECONDS)));
  }

  <T> Optional<T> within(long millis, Supplier<T> work) {
    try {
      return Optional.ofNullable(
          reads.execute(
              status -> {
                repository.limitTime(millis);
                return work.get();
              }));
    } catch (RuntimeException failure) {
      if (timedOut(failure)) {
        return Optional.empty();
      }
      throw failure;
    }
  }

  private static boolean timedOut(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && QUERY_CANCELED.equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }
}
