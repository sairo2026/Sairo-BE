package com.sairo.be.global.support;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class AdvisoryLock {

  public static final Duration SHORT_WAIT = Duration.ofSeconds(1);
  public static final long SHORT_WAIT_RETRY_SECONDS = 3;

  private static final String LOCK_TIMEOUT = "55P03";

  private final JdbcClient jdbcClient;

  public AdvisoryLock(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public <T> T withShortWait(Supplier<T> work, Supplier<? extends RuntimeException> waitedTooLong) {
    try {
      limitWait(jdbcClient, SHORT_WAIT);
      return work.get();
    } catch (DataAccessException e) {
      throw LOCK_TIMEOUT.equals(LogMasking.sqlState(e)) ? waitedTooLong.get() : e;
    }
  }

  static void limitWait(JdbcClient jdbcClient, Duration limit) {
    jdbcClient
        .sql("SELECT set_config('lock_timeout', :limit, true)")
        .param("limit", limit.toMillis() + "ms")
        .query()
        .listOfRows();
  }

  public void lockForTransaction(String key) {
    jdbcClient
        .sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
        .param("key", key)
        .query()
        .listOfRows();
  }

  public boolean tryLockForTransaction(String key) {
    return jdbcClient
        .sql("SELECT pg_try_advisory_xact_lock(hashtextextended(:key, 0))")
        .param("key", key)
        .query(Boolean.class)
        .single();
  }

  public boolean tryLockSharedForTransaction(String key) {
    return jdbcClient
        .sql("SELECT pg_try_advisory_xact_lock_shared(hashtextextended(:key, 0))")
        .param("key", key)
        .query(Boolean.class)
        .single();
  }

  public void lockSharedForTransaction(String key) {
    jdbcClient
        .sql("SELECT pg_advisory_xact_lock_shared(hashtextextended(:key, 0))")
        .param("key", key)
        .query()
        .listOfRows();
  }

  public void lockDistinctForTransaction(Collection<String> keys) {
    jdbcClient
        .sql(
            """
            SELECT pg_advisory_xact_lock(ordered.hash) FROM (
              SELECT DISTINCT hashtextextended(wanted.key, 0) AS hash
                FROM unnest(CAST(:keys AS text[])) AS wanted(key)
               ORDER BY hash OFFSET 0
            ) ordered
            """)
        .param("keys", keys.toArray(String[]::new))
        .query()
        .listOfRows();
  }

  public void lockAllForTransaction(Collection<String> keys) {
    List<Long> hashes = new ArrayList<>();
    for (String key : keys) {
      Long hash =
          jdbcClient
              .sql("SELECT hashtextextended(:key, 0)")
              .param("key", key)
              .query(Long.class)
              .single();
      if (!hashes.contains(hash)) {
        hashes.add(hash);
      }
    }
    hashes.sort(Long::compare);
    for (Long hash : hashes) {
      jdbcClient
          .sql("SELECT pg_advisory_xact_lock(:hash)")
          .param("hash", hash)
          .query()
          .listOfRows();
    }
  }
}
