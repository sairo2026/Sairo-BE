package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import java.time.Clock;
import java.time.Instant;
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

  private final ImportUploadRepository uploads;
  private final ImportUploadSplitter splitter;
  private final Clock clock;

  public ImportUploadScheduler(
      ImportUploadRepository uploads, ImportUploadSplitter splitter, Clock clock) {
    this.uploads = uploads;
    this.splitter = splitter;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1M")
  @SchedulerLock(name = "import-upload-resume", lockAtMostFor = "PT2M", lockAtLeastFor = "PT5S")
  public void resume() {
    uploads
        .findStalled(clock.instant().minus(ImportUploadSplitter.STALE), LIMIT)
        .forEach(splitter::dispatch);
  }

  @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT30M")
  @SchedulerLock(name = "import-upload-purge", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
  public void purge() {
    Instant now = clock.instant();
    Instant idle = now.minus(ImportLargeUploadPolicy.IDLE_LIMIT);
    int cancelled = uploads.cancelIdle(idle, now);
    for (Long uploadId : uploads.findWithLeftoverParts(idle, LIMIT)) {
      try {
        splitter.deleteParts(uploadId);
      } catch (RuntimeException exception) {
        log.warn(
            "큰 파일 조각을 지우지 못했습니다. uploadId={} failureType={}",
            uploadId,
            exception.getClass().getSimpleName());
      }
    }
    if (cancelled > 0) {
      log.info("이어지지 않은 큰 파일 올리기를 취소했습니다. count={}", cancelled);
    }
  }
}
