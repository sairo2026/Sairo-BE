package com.sairo.be.global.port;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

public interface ObjectStorage {

  void put(String key, byte[] content, String contentType);

  Optional<byte[]> find(String key);

  URI issueDownloadUrl(String key, Duration timeToLive);

  default URI issueDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    long seconds = Duration.between(issuedAt, notAfter).toSeconds();
    if (seconds < 1) {
      throw new DownloadDeadlineExceededException();
    }
    return issueDownloadUrl(key, Duration.ofSeconds(seconds));
  }

  URI issueNoStoreDownloadUrl(String key, Duration timeToLive);

  default URI issueNoStoreDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    long seconds = Duration.between(issuedAt, notAfter).toSeconds();
    if (seconds < 1) {
      throw new DownloadDeadlineExceededException();
    }
    return issueNoStoreDownloadUrl(key, Duration.ofSeconds(seconds));
  }

  void delete(String key);

  default boolean exists(String key) {
    return find(key).isPresent();
  }

  final class DownloadDeadlineExceededException extends IllegalArgumentException {
    public DownloadDeadlineExceededException() {
      super("다운로드 링크의 반환 기한을 지킬 수 없습니다.");
    }
  }
}
