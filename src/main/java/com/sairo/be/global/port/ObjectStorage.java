package com.sairo.be.global.port;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

public interface ObjectStorage {

  void put(String key, byte[] content, String contentType);

  default void putFile(String key, Path file, String contentType) {
    try {
      put(key, Files.readAllBytes(file), contentType);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  Optional<byte[]> find(String key);

  default Optional<byte[]> findUpTo(String key, long maxBytes) {
    return find(key).filter(content -> content.length <= maxBytes);
  }

  URI issueDownloadUrl(String key, Duration timeToLive);

  default URI issueDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    long seconds = Duration.between(issuedAt, notAfter).toSeconds();
    if (seconds < 1) {
      throw new DownloadDeadlineExceededException();
    }
    return issueDownloadUrl(key, Duration.ofSeconds(seconds));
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
