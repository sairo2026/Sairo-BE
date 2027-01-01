package com.sairo.be.global.support;

import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.support.PendingFiles.Kind;
import com.sairo.be.global.support.PendingFiles.PendingFile;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
public final class PendingFileCleaner {

  private static final int MAX_PER_RUN = 200;
  private static final Duration DELETE_TIMEOUT = Duration.ofSeconds(10);

  private final PendingFiles files;
  private final ObjectStorage storage;

  public PendingFileCleaner(PendingFiles files, ObjectStorage storage) {
    this.files = files;
    this.storage = storage;
  }

  public void storeUploadPart(
      long uploadId,
      String objectKey,
      byte[] content,
      TransactionTemplate transaction,
      BooleanSupplier save) {
    PendingFile file = new PendingFile(Kind.UPLOAD_PART, uploadId, objectKey);
    AtomicBoolean committing = new AtomicBoolean();
    files.reserve(file);
    try {
      storage.put(objectKey, content, "application/octet-stream");
      transaction.executeWithoutResult(
          status -> {
            if (save.getAsBoolean()) {
              files.register(file);
              committing.set(true);
            }
          });
    } finally {
      if (!committing.get()) {
        discard(file);
      }
    }
  }

  public void deleteAfterCommit(List<PendingFile> pending) {
    AfterCommit.run(() -> deleteNow(pending));
  }

  public void discard(PendingFile file) {
    try {
      storage.delete(file.objectKey(), DELETE_TIMEOUT);
      files.complete(file);
    } catch (RuntimeException failure) {
      log.warn(
          "등록하지 못한 파일 정리 실패 kind={} reason={}", file.kind(), failure.getClass().getSimpleName());
      try {
        files.expedite(file);
      } catch (RuntimeException delayed) {
        log.warn(
            "등록하지 못한 파일은 예약한 시각에 정리합니다. kind={} reason={}",
            file.kind(),
            delayed.getClass().getSimpleName());
      }
    }
  }

  public void deleteDue(Kind kind, BooleanSupplier expired) {
    int failures = 0;
    String failureType = null;
    for (PendingFile file : files.findDue(kind, MAX_PER_RUN)) {
      if (expired.getAsBoolean()) {
        break;
      }
      try {
        delete(file);
      } catch (RuntimeException failure) {
        failures++;
        failureType = failure.getClass().getSimpleName();
        postpone(file);
      }
    }
    if (failures > 0) {
      log.warn("삭제 대기 파일을 지우지 못했습니다. kind={} count={} failureType={}", kind, failures, failureType);
    }
  }

  private void postpone(PendingFile file) {
    try {
      if (files.postpone(file)) {
        log.error(
            "파일 삭제가 계속 실패해 멈췄습니다. 직접 확인해야 합니다. kind={} targetId={}", file.kind(), file.targetId());
      }
    } catch (RuntimeException failure) {
      log.warn(
          "파일 삭제 대기를 미루지 못했습니다. kind={} failureType={}",
          file.kind(),
          failure.getClass().getSimpleName());
    }
  }

  private void delete(PendingFile file) {
    if (!file.kind().owns(file.objectKey())) {
      files.giveUp(file);
      log.error(
          "서버가 만든 파일 이름이 아니어서 지우지 않습니다. 직접 확인해야 합니다. kind={} targetId={}",
          file.kind(),
          file.targetId());
      return;
    }
    if (!files.isUsed(file.objectKey())) {
      storage.delete(file.objectKey(), DELETE_TIMEOUT);
    }
    files.complete(file);
  }

  private void deleteNow(List<PendingFile> pending) {
    long started = System.nanoTime();
    try {
      for (PendingFile file : pending) {
        if (System.nanoTime() - started > DELETE_TIMEOUT.toNanos()) {
          return;
        }
        delete(file);
      }
    } catch (RuntimeException failure) {
      log.warn("파일을 지우지 못해 다시 시도합니다. reason={}", failure.getClass().getSimpleName());
    }
  }
}
