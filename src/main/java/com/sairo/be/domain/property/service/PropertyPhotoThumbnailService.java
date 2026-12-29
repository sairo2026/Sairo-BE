package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyPhotoThumbnailRepository;
import com.sairo.be.domain.property.repository.PropertyPhotoThumbnailRepository.PhotoFile;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Clock;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class PropertyPhotoThumbnailService {

  private static final Logger log = LoggerFactory.getLogger(PropertyPhotoThumbnailService.class);
  private static final int MAX_WAITING = 8;
  private static final long WAIT_SECONDS = 5;
  private static final long RETRY_SECONDS = 2;
  private static final int MAX_WEBP_BYTES = 512 * 1024;
  private static final String WEBP = "webp";
  private static final String JPEG = "image/jpeg";

  public record Thumbnail(byte[] content, String contentType) {}

  private final PropertyPhotoThumbnailRepository repository;
  private final ObjectStorage objectStorage;
  private final Clock clock;
  private final Semaphore admitted = new Semaphore(MAX_WAITING);
  private final Semaphore worker = new Semaphore(1, true);

  public PropertyPhotoThumbnailService(
      PropertyPhotoThumbnailRepository repository, ObjectStorage objectStorage, Clock clock) {
    this.repository = repository;
    this.objectStorage = objectStorage;
    this.clock = clock;
  }

  public static String etag(long photoId) {
    return "\"photo-" + photoId + "-" + PhotoThumbnailer.MAX_EDGE + "\"";
  }

  public Optional<Thumbnail> read(
      StaffPrincipal principal, long propertyId, long photoId, String knownEtag) {
    PhotoFile file = find(principal, propertyId, photoId);
    if (file.unavailable()) {
      throw notFound();
    }
    if (knownEtag != null && knownEtag.contains(etag(photoId))) {
      return Optional.empty();
    }
    if (WEBP.equals(extension(file.objectKey()))) {
      return Optional.of(smallWebp(photoId, file.objectKey()));
    }
    if (file.thumbnailObjectKey() != null) {
      Optional<byte[]> stored = objectStorage.find(file.thumbnailObjectKey());
      if (stored.isPresent()) {
        return Optional.of(new Thumbnail(stored.get(), JPEG));
      }
    }
    return Optional.of(create(principal, propertyId, photoId));
  }

  private Thumbnail smallWebp(long photoId, String objectKey) {
    byte[] original = original(objectKey);
    if (original.length > MAX_WEBP_BYTES) {
      repository.markUnavailable(photoId, clock.instant());
      throw notFound();
    }
    return new Thumbnail(original, "image/webp");
  }

  private byte[] original(String objectKey) {
    return objectStorage.find(objectKey).orElseThrow(PropertyPhotoThumbnailService::notFound);
  }

  private PhotoFile find(StaffPrincipal principal, long propertyId, long photoId) {
    return repository
        .find(principal.officeId(), propertyId, photoId)
        .orElseThrow(PropertyPhotoThumbnailService::notFound);
  }

  private Thumbnail create(StaffPrincipal principal, long propertyId, long photoId) {
    if (!admitted.tryAcquire()) {
      throw busy();
    }
    try {
      if (!worker.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS)) {
        throw busy();
      }
      try {
        return createOnce(principal, propertyId, photoId);
      } finally {
        worker.release();
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw busy();
    } finally {
      admitted.release();
    }
  }

  private Thumbnail createOnce(StaffPrincipal principal, long propertyId, long photoId) {
    PhotoFile file = find(principal, propertyId, photoId);
    if (file.unavailable()) {
      throw notFound();
    }
    String existing = file.thumbnailObjectKey();
    if (existing != null) {
      Optional<byte[]> stored = objectStorage.find(existing);
      if (stored.isPresent()) {
        return new Thumbnail(stored.get(), JPEG);
      }
    }
    Optional<byte[]> made =
        PhotoThumbnailer.jpeg(original(file.objectKey()), extension(file.objectKey()));
    if (made.isEmpty()) {
      repository.markUnavailable(photoId, clock.instant());
      throw notFound();
    }
    store(propertyId, photoId, existing, made.get());
    return new Thumbnail(made.get(), JPEG);
  }

  private void store(long propertyId, long photoId, String existing, byte[] content) {
    String key =
        existing != null
            ? existing
            : "properties/" + propertyId + "/thumbnails/" + UUID.randomUUID() + ".jpg";
    objectStorage.put(key, content, JPEG);
    if (existing != null) {
      return;
    }
    boolean saved = false;
    try {
      saved = repository.saveThumbnail(photoId, key);
    } finally {
      if (!saved) {
        discard(key);
      }
    }
  }

  private void discard(String key) {
    try {
      objectStorage.delete(key);
    } catch (RuntimeException e) {
      log.warn("쓰지 않는 작은 그림 정리 실패 reason={}", e.getClass().getSimpleName());
    }
  }

  private static String extension(String key) {
    return key.substring(key.lastIndexOf('.') + 1);
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }

  private static BusinessException busy() {
    return BusinessException.rateLimited(RETRY_SECONDS);
  }
}
