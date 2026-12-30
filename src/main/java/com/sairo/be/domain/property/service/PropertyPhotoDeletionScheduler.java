package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository;
import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository.PendingPhoto;
import com.sairo.be.global.port.ObjectStorage;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(
    name = {"sairo.batch.enabled", "sairo.property-photo-deletion-retry-enabled"},
    havingValue = "true")
public class PropertyPhotoDeletionScheduler {

  private static final int MAX_PER_RUN = 200;
  private static final Duration BUDGET = Duration.ofSeconds(40);

  private final PropertyPhotoDeletionRepository deletions;
  private final PropertyPhotoFiles files;
  private final Duration budget;

  @Autowired
  public PropertyPhotoDeletionScheduler(
      PropertyPhotoDeletionRepository deletions, ObjectStorage storage) {
    this(deletions, storage, BUDGET);
  }

  PropertyPhotoDeletionScheduler(
      PropertyPhotoDeletionRepository deletions, ObjectStorage storage, Duration budget) {
    this.deletions = deletions;
    this.files = new PropertyPhotoFiles(deletions, storage);
    this.budget = budget;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT10M")
  @SchedulerLock(
      name = "property-photo-deletion",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT30S")
  public void deletePending() {
    long started = System.nanoTime();
    int failures = 0;
    String failureType = null;
    for (PendingPhoto photo : deletions.findDue(MAX_PER_RUN)) {
      if (System.nanoTime() - started > budget.toNanos()) {
        break;
      }
      try {
        files.retry(photo);
      } catch (RuntimeException exception) {
        failures++;
        failureType = exception.getClass().getSimpleName();
        postpone(photo);
      }
    }
    if (failures > 0) {
      log.warn("삭제한 매물 사진 파일을 지우지 못했습니다. count={} failureType={}", failures, failureType);
    }
  }

  private void postpone(PendingPhoto photo) {
    try {
      deletions.postpone(photo, PropertyPhotoFiles.RETRY_DELAY);
    } catch (RuntimeException exception) {
      log.warn("사진 삭제 대기를 미루지 못했습니다. failureType={}", exception.getClass().getSimpleName());
    }
  }
}
