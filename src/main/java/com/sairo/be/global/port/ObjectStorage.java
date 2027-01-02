package com.sairo.be.global.port;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

public interface ObjectStorage {

  Duration PUT_LIMIT = Duration.ofSeconds(60);

  void put(String key, byte[] content, String contentType);

  default void put(String key, byte[] content, String contentType, Duration limit) {
    put(key, content, contentType);
  }

  default void putFile(String key, Path file, String contentType) {
    try {
      put(key, Files.readAllBytes(file), contentType);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  Optional<byte[]> find(String key);

  @FunctionalInterface
  interface ContentReader {
    void read(InputStream input, long length) throws IOException;
  }

  /** 파일이 없을 때만 false다. 전송 도중 실패하면 부분 파일을 정상으로 기록하지 않는다. */
  default boolean readContent(String key, ContentReader reader) throws IOException {
    Optional<byte[]> bytes = find(key);
    if (bytes.isEmpty()) {
      return false;
    }
    byte[] body = bytes.get();
    try (var input = new ByteArrayInputStream(body)) {
      reader.read(input, body.length);
    }
    return true;
  }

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

  URI issueNoStoreDownloadUrl(String key, Duration timeToLive);

  default URI issueNoStoreDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    long seconds = Duration.between(issuedAt, notAfter).toSeconds();
    if (seconds < 1) {
      throw new DownloadDeadlineExceededException();
    }
    return issueNoStoreDownloadUrl(key, Duration.ofSeconds(seconds));
  }

  default URI issueAttachmentDownloadUrl(String key, Duration timeToLive) {
    return issueNoStoreDownloadUrl(key, timeToLive);
  }

  default URI issueAttachmentDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    long seconds = Duration.between(issuedAt, notAfter).toSeconds();
    if (seconds < 1) {
      throw new DownloadDeadlineExceededException();
    }
    return issueAttachmentDownloadUrl(key, Duration.ofSeconds(seconds));
  }

  void delete(String key);

  default void delete(String key, Duration timeout) {
    delete(key);
  }

  default boolean exists(String key) {
    return find(key).isPresent();
  }

  final class DownloadDeadlineExceededException extends IllegalArgumentException {
    public DownloadDeadlineExceededException() {
      super("다운로드 링크의 반환 기한을 지킬 수 없습니다.");
    }
  }
}
