package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.global.port.PartUploads.Kind;
import java.time.Clock;
import java.time.Instant;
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
public class ImportUploadScheduler {

  private static final int LIMIT = 20;
  private static final int MAX_ROUNDS = 10;

  private final ImportUploadRepository uploads;
  private final ImportUploadSplitter splitter;
  private final Clock clock;

  public ImportUploadScheduler(
      ImportUploadRepository uploads, ImportUploadSplitter splitter, Clock clock) {
    this.uploads = uploads;
    this.splitter = splitter;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT30M")
  @SchedulerLock(name = "import-upload-purge", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
  public void purge() {
    Instant now = clock.instant();
    Instant idle = now.minus(ImportLargeUploadPolicy.IDLE_LIMIT);
    int cancelled = uploads.cancelIdle(idle, now);
    for (Kind kind : Kind.values()) {
      cancelled += uploads.cancelIdle(kind, now.minus(kind.idleLimit()), now);
    }
    uploads.expireFailed(idle, now);
    deleteLeftoverParts();
    uploads.deleteFinishedDocuments(idle);
    if (cancelled > 0) {
      log.info("이어지지 않은 큰 파일 올리기를 취소했습니다. count={}", cancelled);
    }
  }

  private void deleteLeftoverParts() {
    for (int round = 0; round < MAX_ROUNDS; round++) {
      List<Long> uploadIds = uploads.findWithLeftoverParts(LIMIT);
      if (!deleteParts(uploadIds) || uploadIds.size() < LIMIT) {
        return;
      }
    }
  }

  private boolean deleteParts(List<Long> uploadIds) {
    boolean deleted = true;
    for (Long uploadId : uploadIds) {
      try {
        splitter.deleteParts(uploadId);
      } catch (RuntimeException exception) {
        log.warn(
            "큰 파일 조각을 지우지 못했습니다. uploadId={} failureType={}",
            uploadId,
            exception.getClass().getSimpleName());
        deleted = false;
      }
    }
    return deleted;
  }
}
