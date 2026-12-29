package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository;
import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository.PendingPhoto;
import com.sairo.be.global.port.ObjectStorage;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class PropertyPhotoDeletionScheduler {

  private static final int PAGE = 100;
  private static final int MAX_PAGES = 10;
  private static final int MAX_FAILURES = 10;

  private final PropertyPhotoDeletionRepository deletions;
  private final ObjectStorage storage;

  public PropertyPhotoDeletionScheduler(
      PropertyPhotoDeletionRepository deletions, ObjectStorage storage) {
    this.deletions = deletions;
    this.storage = storage;
  }

  @Scheduled(initialDelayString = "PT5M", fixedDelayString = "PT10M")
  @SchedulerLock(
      name = "property-photo-deletion",
      lockAtMostFor = "PT10M",
      lockAtLeastFor = "PT30S")
  public void deletePending() {
    int failures = 0;
    String failureType = null;
    long after = 0;
    for (int page = 0; page < MAX_PAGES && failures < MAX_FAILURES; page++) {
      List<PendingPhoto> pending = deletions.findPending(after, PAGE);
      for (PendingPhoto photo : pending) {
        try {
          storage.delete(photo.objectKey());
          deletions.complete(photo);
        } catch (RuntimeException exception) {
          failureType = exception.getClass().getSimpleName();
          if (++failures == MAX_FAILURES) {
            break;
          }
        }
      }
      if (pending.size() < PAGE) {
        break;
      }
      after = pending.getLast().photoId();
    }
    if (failures > 0) {
      log.warn("삭제한 매물 사진 파일을 지우지 못했습니다. count={} failureType={}", failures, failureType);
    }
  }
}
