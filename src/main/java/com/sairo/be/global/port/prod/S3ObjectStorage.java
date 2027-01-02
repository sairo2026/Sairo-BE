package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.ObjectStorage;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

@Component
@Profile("prod")
class S3ObjectStorage implements ObjectStorage {
  static final String NO_STORE = "private, no-store";

  private final S3Client client;
  private final S3Presigner presigner;
  private final String bucket;

  S3ObjectStorage(
      S3Client client,
      S3Presigner presigner,
      @Value("${sairo.delivery.storage.bucket}") String bucket) {
    this.client = client;
    this.presigner = presigner;
    this.bucket = bucket;
  }

  @Override
  public void put(String key, byte[] content, String contentType) {
    client.putObject(
        PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).build(),
        body(content, contentType));
  }

  @Override
  public void put(String key, byte[] content, String contentType, Duration limit) {
    client.putObject(
        PutObjectRequest.builder()
            .bucket(bucket)
            .key(key)
            .contentType(contentType)
            .overrideConfiguration(config -> config.apiCallTimeout(limit))
            .build(),
        body(content, contentType));
  }

  private static RequestBody body(byte[] content, String contentType) {
    return RequestBody.fromContentProvider(
        () -> new ByteArrayInputStream(content), content.length, contentType);
  }

  @Override
  public void putFile(String key, Path file, String contentType) {
    client.putObject(
        PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).build(),
        RequestBody.fromFile(file));
  }

  @Override
  public Optional<byte[]> find(String key) {
    try {
      return Optional.of(
          client
              .getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
              .asByteArray());
    } catch (NoSuchKeyException missing) {
      return Optional.empty();
    }
  }

  @Override
  public boolean readContent(String key, ContentReader reader) throws IOException {
    ResponseInputStream<GetObjectResponse> response;
    try {
      response = client.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build());
    } catch (NoSuchKeyException missing) {
      return false;
    }
    try (response) {
      try {
        Long length = response.response().contentLength();
        if (length == null || length < 0) {
          throw new IOException("첨부 파일의 크기를 확인할 수 없습니다.");
        }
        reader.read(response, length);
        return true;
      } catch (IOException | RuntimeException cause) {
        response.abort();
        throw cause;
      }
    }
  }

  @Override
  public Optional<byte[]> findUpTo(String key, long maxBytes) {
    GetObjectRequest request =
        GetObjectRequest.builder()
            .bucket(bucket)
            .key(key)
            .overrideConfiguration(
                config ->
                    config
                        .apiCallTimeout(Duration.ofSeconds(10))
                        .apiCallAttemptTimeout(Duration.ofSeconds(5)))
            .build();
    try (ResponseInputStream<GetObjectResponse> object = client.getObject(request)) {
      Long length = object.response().contentLength();
      if (length == null || length > maxBytes) {
        object.abort();
        return Optional.empty();
      }
      byte[] content = new byte[Math.toIntExact(length)];
      if (object.readNBytes(content, 0, content.length) != content.length) {
        throw new EOFException("저장된 파일이 알려진 크기보다 짧습니다.");
      }
      return Optional.of(content);
    } catch (NoSuchKeyException missing) {
      return Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public URI issueDownloadUrl(String key, Duration timeToLive) {
    return URI.create(presign(object(key).build(), timeToLive).url().toString());
  }

  @Override
  public URI issueDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    return presignUntil(object(key).build(), notAfter);
  }

  @Override
  public URI issueNoStoreDownloadUrl(String key, Duration timeToLive) {
    return URI.create(presign(noStore(key), timeToLive).url().toString());
  }

  @Override
  public URI issueNoStoreDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    return presignUntil(noStore(key), notAfter);
  }

  @Override
  public URI issueAttachmentDownloadUrl(String key, Duration timeToLive) {
    return URI.create(presign(attachment(key), timeToLive).url().toString());
  }

  @Override
  public URI issueAttachmentDownloadUrlUntil(String key, Instant issuedAt, Instant notAfter) {
    return presignUntil(attachment(key), notAfter);
  }

  private GetObjectRequest.Builder object(String key) {
    return GetObjectRequest.builder().bucket(bucket).key(key);
  }

  private GetObjectRequest noStore(String key) {
    return object(key).responseCacheControl(NO_STORE).build();
  }

  private GetObjectRequest attachment(String key) {
    return object(key)
        .responseCacheControl(NO_STORE)
        .responseContentDisposition("attachment")
        .build();
  }

  private URI presignUntil(GetObjectRequest request, Instant notAfter) {
    long seconds = Duration.between(Instant.now(), notAfter).toSeconds();
    if (seconds < 1) {
      throw new DownloadDeadlineExceededException();
    }
    PresignedGetObjectRequest signed = presign(request, Duration.ofSeconds(seconds));
    if (signed.expiration().isAfter(notAfter)) {
      throw new DownloadDeadlineExceededException();
    }
    return URI.create(signed.url().toString());
  }

  private PresignedGetObjectRequest presign(GetObjectRequest request, Duration timeToLive) {
    if (timeToLive.isNegative()
        || timeToLive.isZero()
        || timeToLive.compareTo(Duration.ofDays(7)) > 0) {
      throw new IllegalArgumentException("다운로드 링크의 유효기간이 올바르지 않습니다.");
    }
    return presigner.presignGetObject(
        GetObjectPresignRequest.builder()
            .signatureDuration(timeToLive)
            .getObjectRequest(request)
            .build());
  }

  @Override
  public void delete(String key) {
    delete(key, Duration.ofSeconds(60));
  }

  @Override
  public void delete(String key, Duration timeout) {
    Duration attempt = Duration.ofSeconds(20);
    client.deleteObject(
        DeleteObjectRequest.builder()
            .bucket(bucket)
            .key(key)
            .overrideConfiguration(
                config ->
                    config
                        .apiCallTimeout(timeout)
                        .apiCallAttemptTimeout(timeout.compareTo(attempt) < 0 ? timeout : attempt))
            .build());
  }

  @Override
  public boolean exists(String key) {
    try {
      client.headObject(
          HeadObjectRequest.builder()
              .bucket(bucket)
              .key(key)
              .overrideConfiguration(
                  config ->
                      config
                          .apiCallTimeout(Duration.ofSeconds(60))
                          .apiCallAttemptTimeout(Duration.ofSeconds(20)))
              .build());
      return true;
    } catch (NoSuchKeyException missing) {
      return false;
    } catch (S3Exception e) {
      if (e.statusCode() == 404) {
        return false;
      }
      throw e;
    }
  }
}
