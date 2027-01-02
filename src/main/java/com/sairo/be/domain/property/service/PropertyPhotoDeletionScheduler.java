package com.sairo.be.domain.property.service;

import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.support.PendingFileCleaner;
import com.sairo.be.global.support.PendingFiles;
import java.time.Duration;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.property-photo-deletion-retry-enabled"},
    havingValue = "true")
public class PropertyPhotoDeletionScheduler {

  private static final Duration BUDGET = Duration.ofSeconds(40);

  private final PendingFileCleaner cleaner;
  private final Duration budget;

  @Autowired
  public PropertyPhotoDeletionScheduler(PendingFiles files, ObjectStorage storage) {
    this(files, storage, BUDGET);
  }

  PropertyPhotoDeletionScheduler(PendingFiles files, ObjectStorage storage, Duration budget) {
    this.cleaner = new PendingFileCleaner(files, storage);
    this.budget = budget;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT10M")
  @SchedulerLock(
      name = "property-photo-deletion",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT30S")
  public void deletePending() {
    long started = System.nanoTime();
    cleaner.deleteDue(
        PendingFiles.Kind.PROPERTY_PHOTO, () -> System.nanoTime() - started > budget.toNanos());
  }
}
