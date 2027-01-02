package com.sairo.be.global.support;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import com.sairo.be.global.error.FieldErrorItem;
import com.sairo.be.global.port.AttachmentScanner;
import com.sairo.be.global.port.AttachmentScanner.Verdict;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Slf4j
@Profile("!migrate")
@Component
public class UploadedFileScan {

  static final int SLOTS = 4;
  static final int RETRY_AFTER_SECONDS = 30;
  private static final Duration LIMIT = Duration.ofSeconds(50);

  public record UploadedFile(String field, String contentType, byte[] content) {}

  private final AttachmentScanner scanner;
  private final boolean enabled;
  private final Duration limit;
  private final Semaphore slots = new Semaphore(SLOTS);

  @Autowired
  public UploadedFileScan(
      AttachmentScanner scanner,
      @Value("${sairo.uploaded-file-scan-enabled:false}") boolean enabled) {
    this(scanner, enabled, LIMIT);
  }

  UploadedFileScan(AttachmentScanner scanner, boolean enabled, Duration limit) {
    this.scanner = scanner;
    this.enabled = enabled;
    this.limit = limit;
  }

  public boolean enabled() {
    return enabled;
  }

  public void requireClean(List<UploadedFile> files) {
    if (!enabled) {
      return;
    }
    long deadline = System.nanoTime() + limit.toNanos();
    for (UploadedFile file : files) {
      if (scan(file, deadline) != Verdict.CLEAN) {
        log.warn("악성 파일로 의심돼 저장하지 않았습니다. field={}", file.field());
        throw BusinessException.withFieldErrors(
            ErrorCode.INVALID_REQUEST,
            List.of(
                new FieldErrorItem(
                    file.field(),
                    FieldErrorCode.INVALID_VALUE,
                    "악성 파일로 의심돼 올릴 수 없습니다. 다른 파일로 다시 올려 주세요.")));
      }
    }
  }

  private Verdict scan(UploadedFile file, long deadline) {
    CompletableFuture<Verdict> verdict = new CompletableFuture<>();
    Thread worker = Thread.ofVirtual().unstarted(() -> judge(file, verdict));
    try {
      if (!slots.tryAcquire(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
        throw new TimeoutException();
      }
      worker.start();
      return verdict.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      worker.interrupt();
      Thread.currentThread().interrupt();
      throw unavailable(e);
    } catch (TimeoutException e) {
      worker.interrupt();
      throw unavailable(e);
    } catch (ExecutionException e) {
      throw unavailable(e.getCause());
    }
  }

  private void judge(UploadedFile file, CompletableFuture<Verdict> verdict) {
    try {
      Verdict result;
      try {
        result = scanner.scan("upload", file.contentType(), file.content());
      } finally {
        slots.release();
      }
      verdict.complete(result);
    } catch (Throwable e) {
      verdict.completeExceptionally(e);
    }
  }

  private static BusinessException unavailable(Throwable cause) {
    log.warn("파일 검사를 마치지 못해 저장하지 않았습니다. failureType={}", cause.getClass().getSimpleName());
    return BusinessException.withDetails(
        ErrorCode.SERVICE_UNAVAILABLE, Map.of("retryAfterSeconds", RETRY_AFTER_SECONDS));
  }
}
