package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
public final class ImportMonthlyPolicy {
  // 이전 화면의 정수 필드 호환용이다. 월 제한 해제 중에는 사용량을 조회하지 않는다.
  public static final int LEGACY_REMAINING = 1000;

  private final ImportBatchJdbcRepository batches;
  private final Clock clock;
  private final int limit;

  public ImportMonthlyPolicy(
      ImportBatchJdbcRepository batches,
      Clock clock,
      @Value("${sairo.import.monthly-limit:0}") int limit) {
    if (limit < 0) throw new IllegalArgumentException("음수 월 실행 한도");
    this.batches = batches;
    this.clock = clock;
    this.limit = limit;
  }

  public boolean unlimited() {
    return limit == 0;
  }

  public int remaining(long officeId) {
    return unlimited() ? LEGACY_REMAINING : available(officeId, 0);
  }

  // 기술적 동시 실행 검사를 통과한 뒤, 같은 사무소의 실행 잠금 안에서 호출한다.
  public void requireAvailable(long officeId, long batchId) {
    if (!unlimited() && available(officeId, batchId) <= 0) {
      throw new BusinessException(ErrorCode.IMPORT_QUOTA_EXCEEDED);
    }
  }

  private int available(long officeId, long sameBatch) {
    var start = TimeRules.displayDate(clock.instant()).withDayOfMonth(1);
    return Math.max(
        0,
        limit
            - batches.countMonthlyUsage(
                officeId,
                sameBatch,
                TimeRules.startOfDisplayDay(start),
                TimeRules.startOfDisplayDay(start.plusMonths(1)),
                limit));
  }
}
