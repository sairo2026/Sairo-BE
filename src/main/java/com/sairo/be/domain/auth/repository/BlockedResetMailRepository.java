package com.sairo.be.domain.auth.repository;

import com.sairo.be.global.port.MailDeliveryException;
import com.sairo.be.global.support.TimeRules;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class BlockedResetMailRepository {

  public static final String JOB_NAME = "password-reset-mail-blocked";

  private final JdbcClient jdbcClient;

  public BlockedResetMailRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public void count(String tokenHash, Instant blockedAt) {
    jdbcClient
        .sql(
            """
            WITH undelivered AS (
              UPDATE password_reset_token SET superseded_at = :blockedAt
              WHERE token_hash = :token AND consumed_at IS NULL
                AND superseded_at IS DISTINCT FROM :blockedAt
              RETURNING id
            )
            INSERT INTO system_job_run (job_name, idempotency_key, status, started_at, finished_at,
              error_code)
            SELECT :job, :key, 'FAILED', :blockedAt, :blockedAt, :code FROM undelivered
            ON CONFLICT (idempotency_key) DO UPDATE SET
              attempt_count = system_job_run.attempt_count + 1,
              started_at = GREATEST(system_job_run.started_at, EXCLUDED.started_at),
              finished_at = GREATEST(system_job_run.finished_at, EXCLUDED.finished_at)
            """)
        .param("token", tokenHash)
        .param("job", JOB_NAME)
        .param("key", JOB_NAME + ":" + TimeRules.displayDate(blockedAt))
        .param("blockedAt", Timestamp.from(blockedAt))
        .param("code", MailDeliveryException.SUPPRESSED)
        .update();
  }
}
