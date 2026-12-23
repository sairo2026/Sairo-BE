package com.sairo.be.global.support;

import java.sql.Timestamp;
import java.time.Clock;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 재생 기간(24시간)이 지난 멱등 기록을 지운다. 첫 응답 본문에 담긴 개인정보 사본을 보관 기간 뒤에 남기지 않기 위해서다. */
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class IdempotencyRecordPurger {

  private static final int BATCH_SIZE = 1000;
  private static final int MAX_BATCHES = 20;

  private final JdbcClient jdbcClient;
  private final Clock clock;

  public IdempotencyRecordPurger(JdbcClient jdbcClient, Clock clock) {
    this.jdbcClient = jdbcClient;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT1H")
  @SchedulerLock(
      name = "idempotency-record-purge",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT1M")
  public void purgeExpired() {
    purge();
  }

  public int purge() {
    Timestamp cutoff = Timestamp.from(clock.instant().minus(IdempotentRequests.RETENTION));
    int total = 0;
    for (int batch = 0; batch < MAX_BATCHES; batch++) {
      int deleted =
          jdbcClient
              .sql(
                  "DELETE FROM idempotency_record WHERE id IN (SELECT id FROM idempotency_record"
                      + " WHERE created_at < :cutoff ORDER BY created_at LIMIT :limit)")
              .param("cutoff", cutoff)
              .param("limit", BATCH_SIZE)
              .update();
      total += deleted;
      if (deleted < BATCH_SIZE) {
        break;
      }
    }
    return total;
  }
}
