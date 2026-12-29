package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportBatchJdbcRepository;
import com.sairo.be.domain.migration.repository.ImportSupportJdbcRepository;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class ImportRunResumer {

  private static final int BATCH_LIMIT = 20;
  private static final Duration HEARTBEAT_LOST = Duration.ofMinutes(3);
  private static final int MAX_ATTEMPTS = 3;

  private final ImportBatchJdbcRepository batches;
  private final ImportRunTransactions transactions;
  private final ImportRunDispatcher dispatcher;
  private final ImportSupportJdbcRepository members;

  public ImportRunResumer(
      ImportBatchJdbcRepository batches,
      ImportRunTransactions transactions,
      ImportRunDispatcher dispatcher,
      ImportSupportJdbcRepository members) {
    this.batches = batches;
    this.transactions = transactions;
    this.dispatcher = dispatcher;
    this.members = members;
  }

  public boolean hasLostRuns() {
    return !batches.findLostRuns(HEARTBEAT_LOST, 1).isEmpty();
  }

  public int resume() {
    return resume(HEARTBEAT_LOST);
  }

  int resume(Duration lost) {
    int resumed = 0;
    for (Long batchId : batches.findLostRuns(lost, BATCH_LIMIT)) {
      try {
        var taken = transactions.takeOver(batchId, lost, MAX_ATTEMPTS);
        if (taken.isEmpty()) {
          continue;
        }
        var run = taken.get();
        var principal = members.findMemberPrincipal(run.membershipId(), run.officeId());
        if (principal.isEmpty()) {
          transactions.markFailed(
              batchId, run.generation(), ImportRunTransactions.PERMISSION_REVOKED);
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
}
