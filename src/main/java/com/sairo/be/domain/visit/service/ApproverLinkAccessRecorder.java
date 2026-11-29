package com.sairo.be.domain.visit.service;

import com.sairo.be.global.support.IndependentTransactions;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 승인자 공개 링크의 마지막 접근 시각을 남긴다. 요청이 이후에 실패해도 접근 기록은 남도록 업무 트랜잭션과 따로 전용 연결 풀에서 바로 확정한다. 업무 트랜잭션이 연결을 쥔
 * 채 업무 풀에서 두 번째 연결을 기다리지 않는다.
 */
@Profile("!migrate")
@Component
public class ApproverLinkAccessRecorder {

  private final IndependentTransactions independent;
  private final Clock clock;

  public ApproverLinkAccessRecorder(IndependentTransactions independent, Clock clock) {
    this.independent = independent;
    this.clock = clock;
  }

  public void record(Long linkId) {
    Timestamp at = Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS));
    independent.run(
        jdbcClient ->
            jdbcClient
                .sql(
                    "UPDATE visit_approver_property_link SET last_accessed_at = :at WHERE id = :id")
                .param("at", at)
                .param("id", linkId)
                .update());
  }
}
