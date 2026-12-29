package com.sairo.be.global.support;

import org.springframework.jdbc.core.simple.JdbcClient;

public final class CleanupTimeLimit {

  private CleanupTimeLimit() {}

  public static void apply(JdbcClient jdbc) {
    jdbc.sql(
            "SELECT set_config('lock_timeout', '3s', true),"
                + " set_config('statement_timeout', '10s', true)")
        .query((rs, n) -> rs.getString(1))
        .single();
  }
}
