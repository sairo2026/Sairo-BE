package com.sairo.be.global.support;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class AdvisoryLock {

  private static final String LOCK_TIMEOUT = "55P03";

  private final JdbcClient jdbcClient;

  public AdvisoryLock(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void limitWaitForTransaction(Duration limit) {
    jdbcClient
        .sql("SELECT set_config('lock_timeout', :limit, true)")
        .param("limit", limit.toMillis() + "ms")
        .query()
        .listOfRows();
  }

  public static boolean waitedTooLong(Throwable failure) {
    return LOCK_TIMEOUT.equals(LogMasking.sqlState(failure));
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
