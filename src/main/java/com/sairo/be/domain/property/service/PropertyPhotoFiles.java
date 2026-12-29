package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository;
import com.sairo.be.domain.property.repository.PropertyPhotoDeletionRepository.PendingPhoto;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.support.AfterCommit;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;

@Slf4j
final class PropertyPhotoFiles {

  static final Duration DELETE_TIMEOUT = Duration.ofSeconds(10);

  private final PropertyPhotoDeletionRepository deletions;
  private final ObjectStorage storage;

  PropertyPhotoFiles(PropertyPhotoDeletionRepository deletions, ObjectStorage storage) {
    this.deletions = deletions;
    this.storage = storage;
  }

  void deleteAfterCommit(List<PendingPhoto> photos) {
    photos.forEach(deletions::enqueue);
    AfterCommit.run(() -> deleteNow(photos));
  }

  void delete(PendingPhoto photo) {
    if (!deletions.isUsed(photo.objectKey())) {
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
        delete(photo);
      }
    } catch (RuntimeException failure) {
      log.warn("매물 사진 파일을 지우지 못해 다시 시도합니다. reason={}", failure.getClass().getSimpleName());
    }
  }
}
