package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.repository.PropertyPhotoThumbnailRepository;
import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.ObjectStorage;
import com.sairo.be.global.security.StaffPrincipal;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

@Profile("!migrate")
@Service
public class PropertyPhotoThumbnailService {

  private static final int MAX_WAITING = 8;
  private static final long WAIT_SECONDS = 5;
  private static final long RETRY_SECONDS = 2;
  private static final int MAX_WEBP_BYTES = 512 * 1024;
  private static final String WEBP = "webp";

  public record Thumbnail(byte[] content, String contentType) {

    static final Thumbnail UNAVAILABLE = new Thumbnail(new byte[0], "image/jpeg");
  }

  private final PropertyPhotoThumbnailRepository repository;
  private final ObjectStorage objectStorage;
  private final PhotoThumbnailCache cache;
  private final Semaphore admitted = new Semaphore(MAX_WAITING);
  private final Semaphore worker = new Semaphore(1, true);

  public PropertyPhotoThumbnailService(
      PropertyPhotoThumbnailRepository repository, ObjectStorage objectStorage, Clock clock) {
    this.repository = repository;
    this.objectStorage = objectStorage;
    this.cache = new PhotoThumbnailCache(clock);
  }

  public static String etag(long photoId) {
    return "\"photo-" + photoId + "-" + PhotoThumbnailer.MAX_EDGE + "\"";
  }

  public Optional<Thumbnail> read(
      StaffPrincipal principal, long propertyId, long photoId, String knownEtag) {
    findKey(principal, propertyId, photoId);
    if (knownEtag != null && knownEtag.contains(etag(photoId))) {
      return Optional.empty();
    }
    Thumbnail thumbnail =
        cache.get(photoId).orElseGet(() -> makeInTurn(principal, propertyId, photoId));
    if (thumbnail == Thumbnail.UNAVAILABLE) {
      throw notFound();
    }
    return Optional.of(thumbnail);
  }

  private String findKey(StaffPrincipal principal, long propertyId, long photoId) {
    return repository
        .findObjectKey(principal.officeId(), propertyId, photoId)
        .orElseThrow(PropertyPhotoThumbnailService::notFound);
  }

  private Thumbnail makeInTurn(StaffPrincipal principal, long propertyId, long photoId) {
    if (!admitted.tryAcquire()) {
      throw busy();
    }
    try {
      if (!worker.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS)) {
        throw busy();
      }
      try {
        String key = findKey(principal, propertyId, photoId);
        return cache.get(photoId).orElseGet(() -> make(photoId, key));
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

  private Thumbnail make(long photoId, String key) {
    String extension = key.substring(key.lastIndexOf('.') + 1);
    boolean webp = WEBP.equals(extension);
    byte[] original =
        objectStorage
            .findUpTo(key, webp ? MAX_WEBP_BYTES : PhotoSanitizer.MAX_STORED_BYTES)
            .orElseThrow(PropertyPhotoThumbnailService::notFound);
    Optional<Thumbnail> made =
        webp
            ? Optional.of(original)
                .filter(PhotoThumbnailer::smallWebp)
                .map(content -> new Thumbnail(content, "image/webp"))
            : PhotoThumbnailer.jpeg(original, extension)
                .map(content -> new Thumbnail(content, "image/jpeg"));
    Thumbnail thumbnail = made.orElse(Thumbnail.UNAVAILABLE);
    cache.put(photoId, thumbnail);
    return thumbnail;
  }

  private static BusinessException notFound() {
    return new BusinessException(ErrorCode.RESOURCE_NOT_FOUND);
  }

  private static BusinessException busy() {
    return BusinessException.rateLimited(RETRY_SECONDS);
  }
}
