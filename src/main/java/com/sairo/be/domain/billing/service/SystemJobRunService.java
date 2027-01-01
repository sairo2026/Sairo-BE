package com.sairo.be.domain.billing.service;

import com.sairo.be.global.error.BusinessException;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * system_job_run 키로 배치 작업을 한 번만 실행한다. 같은 키의 실행은 실패(FAILED)일 때만 다시 시작하고 실행 중(RUNNING)이거나
 * 성공(SUCCESS)이면 건너뛴다. 키가 UNIQUE라서 여러 인스턴스가 같은 작업을 동시에 시작해도 하나만 시작된다.
 */
@Slf4j
@Profile("!migrate")
@Component
public class SystemJobRunService {

  /** 운영자 재실행 결과다. */
  public enum RerunOutcome {
    NOT_STARTED,
    SUCCESS,
    FAILED
  }

  /** 실행 수단이 없어 건너뛴 실행의 결과 구분이다. 저장 상태는 SUCCESS이고 사유 코드가 error_code에 남는다. */
  public static final String SKIPPED = "SKIPPED";

  private static final int ERROR_CODE_MAX = 80;

  private final JdbcClient jdbcClient;

  public SystemJobRunService(JdbcClient jdbcClient) {
    this.jdbcClient = jdbcClient;
  }

  public boolean runOnce(
      String jobName, Long officeId, String idempotencyKey, Instant scheduledAt, Runnable work) {
    if (tryStart(jobName, officeId, idempotencyKey, scheduledAt).isEmpty()) {
      return false;
    }
    try {
      work.run();
      finish(idempotencyKey, "SUCCESS", null);
      return true;
    } catch (SystemJobSkipped e) {
      log.info("배치 작업을 건너뛰었습니다. job={} key={} reason={}", jobName, idempotencyKey, e.code());
      finish(idempotencyKey, "SUCCESS", e.code());
      return true;
    } catch (RuntimeException e) {
      log.warn("배치 작업이 실패했습니다. job={} key={}", jobName, idempotencyKey, e);
      finish(idempotencyKey, "FAILED", errorCode(e));
      return false;
    }
  }

  /**
   * 실패한 실행을 원래 멱등키로 다시 실행한다. 실패 상태일 때만 시도 회수를 올리고 실행 중으로 바꾸며, 그 사이 다른 실행이 시작했거나 성공했으면 실행하지 않는다. 작업은
   * 현재 상태를 스스로 다시 검사한다.
   */
  public RerunOutcome rerunFailed(String idempotencyKey, Runnable work) {
    boolean started =
        !jdbcClient
            .sql(
                """
                UPDATE system_job_run SET status = 'RUNNING', attempt_count = attempt_count + 1,
                  started_at = now(), finished_at = NULL, error_code = NULL
                WHERE idempotency_key = :key AND status = 'FAILED'
                  AND error_code IS DISTINCT FROM :unknownMail
                RETURNING id
                """)
            .param("key", idempotencyKey)
            .param("unknownMail", ReconciliationAlertService.MAIL_OUTCOME_UNKNOWN)
            .query(Long.class)
            .list()
            .isEmpty();
    if (!started) {
      return RerunOutcome.NOT_STARTED;
    }
    try {
      work.run();
      finish(idempotencyKey, "SUCCESS", null);
      return RerunOutcome.SUCCESS;
    } catch (SystemJobSkipped e) {
      log.info("재실행을 건너뛰었습니다. key={} reason={}", idempotencyKey, e.code());
      finish(idempotencyKey, "SUCCESS", e.code());
      return RerunOutcome.SUCCESS;
    } catch (RuntimeException e) {
      log.warn("재실행이 실패했습니다. key={}", idempotencyKey, e);
      finish(idempotencyKey, "FAILED", errorCode(e));
      return RerunOutcome.FAILED;
    }
  }

  /**
   * 시작한 뒤 기준 시각이 지나도록 끝나지 않은 실행 중 작업을 실패로 되돌린다. 프로세스가 중단돼 RUNNING으로 남은 작업을 다음 주기에 같은 키로 다시 시작하게 한다.
   * 되돌린 작업 수를 돌려준다.
   */
  public int reclaimStale(java.util.Collection<String> jobNames, Instant startedBefore) {
    return jdbcClient
        .sql(
            """
            UPDATE system_job_run SET status = 'FAILED', finished_at = now(),
              error_code = CASE WHEN job_name = :mailJob THEN :unknownMail ELSE 'STALE_RUNNING' END
            WHERE status = 'RUNNING' AND job_name IN (:jobNames) AND started_at < :before
            RETURNING id
            """)
        .param("jobNames", jobNames)
        .param("mailJob", ReconciliationAlertService.JOB_NAME)
        .param("unknownMail", ReconciliationAlertService.MAIL_OUTCOME_UNKNOWN)
        .param("before", java.sql.Timestamp.from(startedBefore))
        .query(Long.class)
        .list()
        .size();
  }

  /**
   * 저장 상태와 오류 코드로 실행 결과를 구분한다. 건너뛴 실행은 SUCCESS로 저장되지만 사유 코드가 남으므로 SKIPPED로 돌려준다. 정상 성공은 오류 코드가 없다.
   */
  public static String outcome(String status, String errorCode) {
    return "SUCCESS".equals(status) && errorCode != null ? SKIPPED : status;
  }

  private static String errorCode(RuntimeException e) {
    String code =
        e instanceof SystemJobFailure failure
            ? failure.code()
            : e instanceof BusinessException business
                ? business.getErrorCode().name()
                : e.getClass().getSimpleName();
    return code.length() > ERROR_CODE_MAX ? code.substring(0, ERROR_CODE_MAX) : code;
  }

  /** 외부 조회는 트랜잭션 밖에서 준비하고, 결과와 완료 상태는 같은 트랜잭션에 기록한다. */
  boolean runOnceWithAtomicResult(
      String jobName,
      String key,
      Instant scheduledAt,
      TransactionTemplate transaction,
      Supplier<Supplier<String>> prepare) {
    Optional<Integer> started = tryStart(jobName, null, key, scheduledAt);
    if (started.isEmpty()) {
      return false;
    }
    int attempt = started.get();
    try {
      Supplier<String> storeResult = prepare.get();
      return Boolean.TRUE.equals(
          transaction.execute(
              status -> {
                if (!finishAttempt(key, attempt, "SUCCESS", null)) {
                  return false;
                }
                String failure = storeResult.get();
                if (failure != null) {
                  finish(key, "FAILED", failure);
                }
                return failure == null;
              }));
    } catch (RuntimeException e) {
      log.warn("배치 작업이 실패했습니다. job={} key={}", jobName, key, e);
      finishAttempt(key, attempt, "FAILED", errorCode(e));
      return false;
    }
  }

  public boolean runOnceAtomically(
      String jobName,
      Long officeId,
      String key,
      Instant scheduledAt,
      TransactionTemplate transaction,
      Runnable work) {
    Optional<Integer> started = tryStart(jobName, officeId, key, scheduledAt);
    if (started.isEmpty()) {
      return false;
    }
    int attempt = started.get();
    try {
      return Boolean.TRUE.equals(
          transaction.execute(
              status -> {
                if (!finishAttempt(key, attempt, "SUCCESS", null)) {
                  return false;
                }
                work.run();
                return true;
              }));
    } catch (SystemJobSkipped e) {
      log.info("배치 작업을 건너뛰었습니다. job={} key={} reason={}", jobName, key, e.code());
      return finishAttempt(key, attempt, "SUCCESS", e.code());
    } catch (RuntimeException e) {
      log.warn("배치 작업이 실패했습니다. job={} key={}", jobName, key, e);
      finishAttempt(key, attempt, "FAILED", errorCode(e));
      return false;
    }
  }

  public Set<String> succeededKeys(Collection<String> keys) {
    if (keys.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(
        jdbcClient
            .sql(
                "SELECT idempotency_key FROM system_job_run WHERE idempotency_key IN (:keys) AND"
                    + " status = 'SUCCESS'")
            .param("keys", keys)
            .query(String.class)
            .list());
  }

  private boolean finishAttempt(String key, int attempt, String status, String errorCode) {
    return jdbcClient
            .sql(
                """
                UPDATE system_job_run SET status = :status, finished_at = now(), error_code = :error
                WHERE idempotency_key = :key AND attempt_count = :attempt AND status = 'RUNNING'
                """)
            .param("status", status)
            .param("error", errorCode)
            .param("key", key)
            .param("attempt", attempt)
            .update()
        == 1;
  }

  public Optional<String> statusOf(String idempotencyKey) {
    return jdbcClient
        .sql("SELECT status FROM system_job_run WHERE idempotency_key = :key")
        .param("key", idempotencyKey)
        .query(String.class)
        .optional();
  }

  private Optional<Integer> tryStart(
      String jobName, Long officeId, String key, Instant scheduledAt) {
    return jdbcClient
        .sql(
            """
            INSERT INTO system_job_run (job_name, office_id, idempotency_key, status, scheduled_at)
            VALUES (:jobName, :officeId, :key, 'RUNNING', :scheduledAt)
            ON CONFLICT (idempotency_key) DO UPDATE SET
              status = 'RUNNING', attempt_count = system_job_run.attempt_count + 1,
              started_at = now(), finished_at = NULL, error_code = NULL
            WHERE system_job_run.status = 'FAILED'
              AND system_job_run.error_code IS DISTINCT FROM :unknownMail
            RETURNING attempt_count
            """)
        .param("jobName", jobName)
        .param("unknownMail", ReconciliationAlertService.MAIL_OUTCOME_UNKNOWN)
        .param("officeId", officeId)
        .param("key", key)
        .param("scheduledAt", scheduledAt == null ? null : java.sql.Timestamp.from(scheduledAt))
        .query(Integer.class)
        .optional();
  }

  private void finish(String key, String status, String errorCode) {
    jdbcClient
        .sql(
            "UPDATE system_job_run SET status = :status, finished_at = clock_timestamp(),"
                + " error_code = :errorCode WHERE idempotency_key = :key")
        .param("status", status)
        .param("errorCode", errorCode)
        .param("key", key)
        .update();
  }
}
