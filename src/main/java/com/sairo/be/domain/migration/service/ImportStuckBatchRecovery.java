package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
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
 * #STALE_MINUTES}분보다 오래된 배치만 대상이다. 회원 서버가 이어 할 수 있는 배치는 마지막 진행 표시부터 하루까지 기다린다. 이미 저장된 줄 결과는 그대로여서
 * 다시 시도해도 처리된 줄은 건너뛴다.
 */
@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class ImportStuckBatchRecovery {

  static final int STALE_MINUTES = 60;
  private static final Duration RESUME_DEADLINE = Duration.ofHours(24);
  private static final int BATCH_LIMIT = 20;

  private final JdbcClient jdbcClient;
  private final ImportRunTransactions transactions;

  public ImportStuckBatchRecovery(JdbcClient jdbcClient, ImportRunTransactions transactions) {
    this.jdbcClient = jdbcClient;
    this.transactions = transactions;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT10M")
  @SchedulerLock(
      name = "import-stuck-batch-recovery",
      lockAtMostFor = "PT5M",
      lockAtLeastFor = "PT30S")
  public void run() {
    recover();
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
                    + " AND NOT "
                    + ImportBatchJdbcRepository.RESUMABLE
                    + " ORDER BY b.updated_at LIMIT :limit")
            .param("attempts", ImportRunResumer.MAX_ATTEMPTS)
            .param("deadline", RESUME_DEADLINE.toSeconds())
            .param("minutes", STALE_MINUTES)
            .param("limit", BATCH_LIMIT)
            .query(Long.class)
            .list();
    int recovered = 0;
    for (Long batchId : stuck) {
      try {
        if (transactions.markFailedIfStale(
            batchId,
            Duration.ofMinutes(STALE_MINUTES),
            RESUME_DEADLINE,
            ImportRunResumer.MAX_ATTEMPTS)) {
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
