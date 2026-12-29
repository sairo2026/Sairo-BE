package com.sairo.be.global.support;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public class LockWaitLimit {

  private final JdbcClient jdbcClient;
  private final Duration limit;

  public LockWaitLimit(
      JdbcClient jdbcClient, @Value("${sairo.lock-wait.limit:PT5S}") Duration limit) {
    this.jdbcClient = jdbcClient;
    this.limit = limit;
  }

  public void applyToTransaction() {
    jdbcClient
        .sql("SELECT set_config('lock_timeout', :limit, true)")
        .param("limit", limit.toMillis() + "ms")
        .query(String.class)
        .single();
  }
}
