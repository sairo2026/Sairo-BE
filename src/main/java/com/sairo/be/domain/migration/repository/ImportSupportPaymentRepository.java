package com.sairo.be.domain.migration.repository;

import com.sairo.be.global.port.PgProvenance;
import com.sairo.be.global.support.HmacSupport;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Profile("!migrate")
@Repository
public class ImportSupportPaymentRepository {

  public static final String JOB_NAME = "import-support-payment";

  private static final int TAG_LENGTH = 32;

  private static final String RUNNING =
      """
      SELECT j.id, j.idempotency_key, j.attempt_count, j.started_at, r.id AS request_id,
             r.payment_order_id, r.payment_amount
        FROM system_job_run j
        JOIN import_support_request r
          ON r.office_id = j.office_id
         AND r.payment_order_id = split_part(j.idempotency_key, ':', 2)
       WHERE j.job_name = :job AND j.status = 'RUNNING'
      """;

  private final JdbcClient jdbcClient;

  public ImportSupportPaymentRepository(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public record Attempt(
      long id,
      String key,
      int attemptCount,
      Instant startedAt,
      long requestId,
      String orderId,
      long amount) {

    public boolean sentTo(PgProvenance provenance) {
      return key.split(":")[2].equals(merchantTag(provenance));
    }

    public boolean sentWith(String paymentKey) {
      return paymentKey != null && key.split(":")[3].equals(tag(paymentKey));
    }
  }

  public Optional<Attempt> start(
      long officeId, long requestId, String orderId, PgProvenance provenance, String paymentKey) {
    boolean started =
        jdbcClient
                .sql(
                    """
                    INSERT INTO system_job_run (job_name, office_id, idempotency_key, status)
                    VALUES (:job, :office, :key, 'RUNNING')
                    ON CONFLICT (idempotency_key) DO UPDATE SET
                      status = 'RUNNING', attempt_count = system_job_run.attempt_count + 1,
                      started_at = now(), finished_at = NULL, error_code = NULL
                    WHERE system_job_run.status = 'FAILED'
                    """)
                .param("job", JOB_NAME)
                .param("office", officeId)
                .param(
                    "key",
                    String.join(":", JOB_NAME, orderId, merchantTag(provenance), tag(paymentKey)))
                .update()
            == 1;
    return started ? findRunning(requestId) : Optional.empty();
  }

  public Optional<Attempt> findRunning(long requestId) {
    return jdbcClient
        .sql(RUNNING + " AND r.id = :request ORDER BY j.id LIMIT 1")
        .param("job", JOB_NAME)
        .param("request", requestId)
        .query(ImportSupportPaymentRepository::map)
        .optional();
  }

  public List<Attempt> findRunningAfter(long id) {
    return jdbcClient
        .sql(RUNNING + " AND j.id > :after ORDER BY j.id LIMIT 100")
        .param("job", JOB_NAME)
        .param("after", id)
        .query(ImportSupportPaymentRepository::map)
        .list();
  }

  public boolean hasUnsettled(long officeId) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql(
                "SELECT EXISTS (SELECT FROM system_job_run WHERE job_name = :job"
                    + " AND office_id = :office AND status = 'RUNNING')")
            .param("job", JOB_NAME)
            .param("office", officeId)
            .query(Boolean.class)
            .single());
  }

  public boolean hasSentSince(long officeId, Instant since) {
    return Boolean.TRUE.equals(
        jdbcClient
            .sql(
                "SELECT EXISTS (SELECT FROM system_job_run WHERE job_name = :job"
                    + " AND office_id = :office AND started_at > :since)")
            .param("job", JOB_NAME)
            .param("office", officeId)
            .param("since", Timestamp.from(since))
            .query(Boolean.class)
            .single());
  }

  public boolean finish(Attempt attempt, String status, String errorCode) {
    return jdbcClient
            .sql(
                """
                UPDATE system_job_run SET status = :status, finished_at = clock_timestamp(),
                  error_code = :error
                WHERE id = :id AND attempt_count = :attempt AND status = 'RUNNING'
                """)
            .param("status", status)
            .param("error", errorCode)
            .param("id", attempt.id())
            .param("attempt", attempt.attemptCount())
            .update()
        == 1;
  }

  private static Attempt map(ResultSet row, int index) throws SQLException {
    return new Attempt(
        row.getLong("id"),
        row.getString("idempotency_key"),
        row.getInt("attempt_count"),
        row.getTimestamp("started_at").toInstant(),
        row.getLong("request_id"),
        row.getString("payment_order_id"),
        row.getLong("payment_amount"));
  }

  private static String merchantTag(PgProvenance provenance) {
    String merchant =
        provenance.merchantId() == null ? provenance.credentialRef() : provenance.merchantId();
    return tag(provenance.environment() + "|" + merchant);
  }

  private static String tag(String value) {
    return HmacSupport.sha256Hex("sairo:import-support-payment:" + value).substring(0, TAG_LENGTH);
  }
}
