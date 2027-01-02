package com.sairo.be.domain.migration.service;

import com.sairo.be.domain.migration.repository.ImportUploadRepository;
import com.sairo.be.global.port.PartUploads.Kind;
import com.sairo.be.global.support.PendingFiles;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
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
@ConditionalOnProperty(name = "sairo.batch.enabled", havingValue = "true")
public class ImportUploadScheduler {

  private static final int MAX_PER_RUN = 200;
  private static final Duration BUDGET = Duration.ofSeconds(40);
  private static final List<PendingFiles.Kind> PENDING =
      List.of(
          PendingFiles.Kind.UPLOAD_PART,
          PendingFiles.Kind.CONTRACT_DOCUMENT,
          PendingFiles.Kind.SUPPORT_ATTACHMENT);

  private final ImportUploadRepository uploads;
  private final ImportUploadSplitter splitter;
  private final Clock clock;
  private final Duration budget;

  @Autowired
  public ImportUploadScheduler(
      ImportUploadRepository uploads, ImportUploadSplitter splitter, Clock clock) {
    this(uploads, splitter, clock, BUDGET);
  }

  ImportUploadScheduler(
      ImportUploadRepository uploads, ImportUploadSplitter splitter, Clock clock, Duration budget) {
    this.uploads = uploads;
    this.splitter = splitter;
    this.clock = clock;
    this.budget = budget;
  }

  @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT30M")
  @SchedulerLock(name = "import-upload-purge", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
  public void purge() {
    Instant now = clock.instant();
    Instant idle = now.minus(ImportLargeUploadPolicy.IDLE_LIMIT);
    int cancelled = step(() -> uploads.cancelIdle(idle, now));
    for (Kind kind : Kind.values()) {
      cancelled += step(() -> uploads.cancelIdle(kind, now.minus(kind.idleLimit()), now));
    }
    step(() -> uploads.expireFailed(idle, now));
    step(() -> releaseLeftoverParts(limit()));
    for (PendingFiles.Kind kind : PENDING) {
      step(
          () -> {
            splitter.deletePending(kind, limit());
            return 0;
          });
    }
    step(() -> uploads.deleteFinishedDocuments(idle));
    if (cancelled > 0) {
      log.info("이어지지 않은 큰 파일 올리기를 취소했습니다. count={}", cancelled);
    }
  }

  private BooleanSupplier limit() {
    long started = System.nanoTime();
    return () -> System.nanoTime() - started > budget.toNanos();
  }

  private static int step(IntSupplier cleanup) {
    try {
      return cleanup.getAsInt();
    } catch (RuntimeException exception) {
      log.warn(
          "큰 파일 올리기 정리 한 단계를 다음 차례로 미룹니다. failureType={}", exception.getClass().getSimpleName());
      return 0;
    }
  }

  private int releaseLeftoverParts(BooleanSupplier expired) {
    int released = 0;
    for (long uploadId : uploads.findWithLeftoverParts(MAX_PER_RUN)) {
      if (expired.getAsBoolean()) {
        break;
      }
      try {
        splitter.releaseParts(uploadId);
        splitter.deleteOtherParts(uploadId, expired);
        released++;
      } catch (RuntimeException exception) {
        log.warn(
            "큰 파일 조각을 삭제 대기로 옮기지 못했습니다. uploadId={} failureType={}",
            uploadId,
            exception.getClass().getSimpleName());
        step(
            () -> {
              uploads.postponeCleanup(uploadId, clock.instant());
              return 0;
            });
      }
    }
    return released;
  }
}
