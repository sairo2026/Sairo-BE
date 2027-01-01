package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository;
import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository.PendingPhoto;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.support.AfterCommit;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class PropertyPhotoFiles {

  static final Duration DELETE_TIMEOUT = Duration.ofSeconds(10);
  static final Duration RETRY_DELAY = Duration.ofHours(1);
  private static final Pattern OWN_KEY =
      Pattern.compile(
          "properties/[1-9][0-9]*/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(jpg|png|webp)");

  private final PropertyPhotoDeletionRepository deletions;
  private final ObjectStorage storage;

  PropertyPhotoFiles(PropertyPhotoDeletionRepository deletions, ObjectStorage storage) {
    this.deletions = deletions;
    this.storage = storage;
  }

  void enqueue(List<PendingPhoto> photos) {
    photos.forEach(deletions::enqueue);
  }

  void deleteEnqueued(List<PendingPhoto> photos) {
    AfterCommit.run(() -> deleteNow(photos));
  }

  void discard(String objectKey) {
    try {
      storage.delete(objectKey, DELETE_TIMEOUT);
    } catch (RuntimeException failure) {
      log.warn("등록하지 못한 매물 사진 정리 실패 reason={}", failure.getClass().getSimpleName());
      try {
        deletions.enqueueUnregistered(objectKey);
      } catch (RuntimeException unrecorded) {
        log.error(
            "등록하지 못한 매물 사진을 삭제 대기에 남기지 못했습니다. reason={}", unrecorded.getClass().getSimpleName());
      }
    }
  }

  void retry(PendingPhoto photo) {
    delete(photo, deletions::isUsedAnywhere);
  }

  private void delete(PendingPhoto photo, Predicate<String> used) {
    if (!OWN_KEY.matcher(photo.objectKey()).matches()) {
      log.error("서버가 만든 사진 이름이 아니어서 지우지 않고 삭제 대기에 남깁니다. photoId={}", photo.photoId());
      deletions.postpone(photo, RETRY_DELAY);
      return;
    }
    if (!used.test(photo.objectKey())) {
      storage.delete(photo.objectKey(), DELETE_TIMEOUT);
    }
    deletions.complete(photo);
  }

  private void deleteNow(List<PendingPhoto> photos) {
    long started = System.nanoTime();
    try {
      for (PendingPhoto photo : photos) {
        if (System.nanoTime() - started > DELETE_TIMEOUT.toNanos()) {
          return;
        }
        delete(photo, deletions::isUsed);
      }
    } catch (RuntimeException failure) {
      log.warn("매물 사진 파일을 지우지 못해 다시 시도합니다. reason={}", failure.getClass().getSimpleName());
    }
  }
}
