package com.sairo.be.domain.ops.service;

import com.sairo.be.domain.billing.service.SystemJobFailure;
import com.sairo.be.domain.billing.service.SystemJobRunService;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository;
import com.sairo.be.domain.ops.repository.OfficeUsageRepository.StoredCounts;
import com.sairo.be.domain.ops.repository.OfficeUsageStore;
import com.sairo.be.domain.ops.repository.OfficeUsageStore.Measured;
import com.sairo.be.global.support.TimeRules;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Profile("!migrate")
@Service
public class OfficeUsageScanService {

  public static final String JOB_NAME = "office-usage-count";
  public static final String PARTIAL = "OFFICE_USAGE_PARTIAL";

  static final Duration OFFICE_TIMEOUT = Duration.ofSeconds(5);
  static final Duration RUN_LIMIT = Duration.ofSeconds(20);

  private static final Duration STALE_AFTER = Duration.ofMinutes(8);

  private final OfficeUsageSettings settings;
  private final OfficeUsageRepository repository;
  private final OfficeUsageStore store;
  private final SystemJobRunService jobRunService;
  private final TransactionTemplate reads;
  private final Clock clock;

  public OfficeUsageScanService(
      OfficeUsageSettings settings,
      OfficeUsageRepository repository,
      OfficeUsageStore store,
      SystemJobRunService jobRunService,
      PlatformTransactionManager transactions,
      Clock clock) {
    this.settings = settings;
    this.repository = repository;
    this.store = store;
    this.jobRunService = jobRunService;
    this.reads = new TransactionTemplate(transactions);
    this.reads.setReadOnly(true);
    this.clock = clock;
  }

  public boolean runScheduled() {
    if (!settings.enabled()) {
      return false;
    }
    Instant now = clock.instant();
    LocalDate day = TimeRules.displayDate(now);
    jobRunService.reclaimStale(List.of(JOB_NAME), now.minus(STALE_AFTER));
    return jobRunService.runOnce(
        JOB_NAME,
        null,
        JOB_NAME + ":" + day,
        now,
        () -> countAll(TimeRules.startOfDisplayDay(day), now.plus(RUN_LIMIT)));
  }

  private void countAll(Instant startOfDay, Instant deadline) {
    List<Long> offices = new ArrayList<>(repository.officeIds());
    Collections.shuffle(offices);
    Map<Long, Measured> measured = store.all();
    int left = 0;
    for (long officeId : offices) {
      Measured previous = measured.get(officeId);
      if (previous != null && !previous.measuredAt().isBefore(startOfDay)) {
        continue;
      }
      if (!clock.instant().isBefore(deadline) || !countOne(officeId)) {
        left++;
      }
    }
    store.keepOnly(offices);
    if (left > 0) {
      log.warn("사무소 사용량을 세지 못한 사무소 {}곳은 이전 값을 그대로 둡니다.", left);
      throw new SystemJobFailure(PARTIAL);
    }
  }

  private boolean countOne(long officeId) {
    StoredCounts counts;
    try {
      counts =
          reads.execute(
              status -> {
                repository.limitTime(OFFICE_TIMEOUT);
                return repository.count(officeId);
              });
    } catch (DataAccessException e) {
      return false;
    }
    store.save(officeId, counts, clock.instant());
    return true;
  }
}
