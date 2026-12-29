package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 서버가 재시작되거나 작업이 멈춰 EXECUTING에 머문 자료 이전을 실패로 돌려 사용자가 다시 시도할 수 있게 한다. 마지막 변경과 마지막 줄 결과가 모두 {@value
 * #STALE_MINUTES}분보다 오래된 배치만 대상이다. 이미 저장된 줄 결과는 그대로여서 다시 시도해도 처리된 줄은 건너뛴다.
 */
@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class ImportStuckBatchRecovery {

  static final int STALE_MINUTES = 60;
  private static final int BATCH_LIMIT = 20;
  private static final Duration HEARTBEAT_LOST = Duration.ofMinutes(3);
  private static final int MAX_ATTEMPTS = 3;

  private final JdbcClient jdbcClient;
  private final ImportRunTransactions transactions;
  private final ImportRunDispatcher dispatcher;
  private final ImportSupportJdbcRepository members;

  public ImportStuckBatchRecovery(
      JdbcClient jdbcClient,
      ImportRunTransactions transactions,
      ImportRunDispatcher dispatcher,
      ImportSupportJdbcRepository members) {
    this.jdbcClient = jdbcClient;
    this.transactions = transactions;
    this.dispatcher = dispatcher;
    this.members = members;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT10M")
  @SchedulerLock(
      name = "import-stuck-batch-recovery",
      lockAtMostFor = "PT5M",
      lockAtLeastFor = "PT30S")
  public void run() {
    recover();
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  @SchedulerLock(name = "import-run-resume", lockAtMostFor = "PT5M", lockAtLeastFor = "PT10S")
  public void runResume() {
    resume();
  }

  public int resume() {
    List<Long> lost =
        jdbcClient
            .sql(
                "SELECT id FROM import_batch WHERE status = 'EXECUTING'"
                    + " AND run_heartbeat_at < now() - make_interval(secs => :seconds)"
                    + " AND run_heartbeat_at >= updated_at - interval '1 minute'"
                    + " ORDER BY id LIMIT :limit")
            .param("seconds", HEARTBEAT_LOST.toSeconds())
            .param("limit", BATCH_LIMIT)
            .query(Long.class)
            .list();
    int resumed = 0;
    for (Long batchId : lost) {
      try {
        var taken = transactions.takeOver(batchId, HEARTBEAT_LOST, MAX_ATTEMPTS);
        if (taken.isEmpty()) {
          continue;
        }
        var run = taken.get();
        var principal = members.findMemberPrincipal(run.membershipId(), run.officeId());
        if (principal.isEmpty()) {
          transactions.markFailed(batchId, run.generation());
          continue;
        }
        dispatcher.dispatch(
            batchId,
            principal.get(),
            true,
            run.mappingVersionId(),
            run.generation(),
            run.managingMembershipId());
        resumed++;
        log.warn("IMPORT_RUN_RESUMED batchId={}", batchId);
      } catch (RuntimeException e) {
        log.error(
            "IMPORT_RUN_RESUME_FAILED batchId={} failureType={}",
            batchId,
            e.getClass().getSimpleName());
      }
    }
    return resumed;
  }

  public int recover() {
    List<Long> stuck =
        jdbcClient
            .sql(
                "SELECT b.id FROM import_batch b WHERE b.status = 'EXECUTING'"
                    + " AND b.updated_at < now() - make_interval(mins => :minutes)"
                    + " AND (b.run_heartbeat_at IS NULL"
                    + " OR b.run_heartbeat_at < now() - make_interval(mins => :minutes))"
                    + " AND NOT EXISTS (SELECT 1 FROM import_row_result r WHERE r.batch_id = b.id"
                    + " AND r.updated_at >= now() - make_interval(mins => :minutes))"
                    + " ORDER BY b.updated_at LIMIT :limit")
            .param("minutes", STALE_MINUTES)
            .param("limit", BATCH_LIMIT)
            .query(Long.class)
            .list();
    int recovered = 0;
    for (Long batchId : stuck) {
      try {
        if (transactions.markFailedIfStale(batchId, Duration.ofMinutes(STALE_MINUTES))) {
          recovered++;
          log.error("IMPORT_STUCK_RECOVERED batchId={} staleMinutes={}", batchId, STALE_MINUTES);
        }
      } catch (RuntimeException e) {
        log.error(
            "IMPORT_STUCK_RECOVERY_FAILED batchId={} failureType={}",
            batchId,
            e.getClass().getSimpleName());
      }
    }
    return recovered;
  }
}
