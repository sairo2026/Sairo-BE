package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.ObjectStorage;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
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
        RequestBody.fromBytes(content));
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

  private GetObjectRequest.Builder object(String key) {
    return GetObjectRequest.builder().bucket(bucket).key(key);
  }

  private GetObjectRequest noStore(String key) {
    return object(key).responseCacheControl(NO_STORE).build();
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
    client.deleteObject(
        DeleteObjectRequest.builder()
            .bucket(bucket)
            .key(key)
            .overrideConfiguration(
                config ->
                    config
                        .apiCallTimeout(Duration.ofSeconds(60))
                        .apiCallAttemptTimeout(Duration.ofSeconds(20)))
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
