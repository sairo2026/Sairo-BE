package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.BulkJobRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Profile("!migrate")
@Component
public class BulkJobPurger {

  static final Duration RETENTION = Duration.ofDays(90);
  private static final int ITEM_CHUNK = 2_000;
  private static final int MAX_STEPS = 200;

  private final BulkJobRepository repository;
  private final TransactionTemplate transaction;

  public BulkJobPurger(BulkJobRepository repository, PlatformTransactionManager manager) {
    this.repository = repository;
    this.transaction = new TransactionTemplate(manager);
    this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  public int purge(Instant now) {
    Instant before = now.minus(RETENTION);
    int removed = 0;
    for (int step = 0; step < MAX_STEPS; step++) {
      Optional<Integer> deleted = transaction.execute(status -> purgeStep(before));
      if (deleted.isEmpty()) {
        break;
      }
      removed += deleted.get();
    }
    return removed;
  }

  private Optional<Integer> purgeStep(Instant before) {
    return repository
        .lockExpired(before)
        .map(
            jobId ->
                repository.deleteItems(jobId, ITEM_CHUNK) < ITEM_CHUNK
                    ? repository.deleteExpired(jobId, before)
                    : 0);
  }
}
