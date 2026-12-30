package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

class S3ObjectStorageTest {

  @Test
  void 서명기가_반환_시각을_넘긴_링크를_생성하면_노출하지_않는다() throws MalformedURLException {
    Instant now = Instant.now();
    Instant deadline = now.plusSeconds(120);
    S3Presigner presigner = mock(S3Presigner.class);
    S3ObjectStorage storage = new S3ObjectStorage(mock(S3Client.class), presigner, "synthetic");
    URI url = URI.create("https://storage.test.invalid/synthetic");
    PresignedGetObjectRequest valid = signedRequest(url, deadline);
    PresignedGetObjectRequest late = signedRequest(url, deadline.plusSeconds(1));
    when(presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(valid, late);

    assertThat(storage.issueDownloadUrlUntil("synthetic", now, deadline)).isEqualTo(url);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> storage.issueDownloadUrlUntil("synthetic", now, deadline));
  }

  private static final String KEY = "exports/1/반환 자료.zip";

  private static S3ObjectStorage signing(S3Presigner presigner) {
    return new S3ObjectStorage(mock(S3Client.class), presigner, "synthetic");
  }

  private static S3Presigner presigner() {
    return S3Presigner.builder()
        .region(Region.AP_NORTHEAST_2)
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create("synthetic", "synthetic")))
        .build();
  }

  private static Map<String, String> query(URI link) {
    return Arrays.stream(link.getRawQuery().split("&"))
        .map(pair -> pair.split("=", 2))
        .collect(
            Collectors.toMap(
                pair -> pair[0], pair -> URLDecoder.decode(pair[1], StandardCharsets.UTF_8)));
  }

  @Test
  void 저장_금지_링크는_서명에_캐시_금지만_더하고_다른_응답_헤더와_만료는_그대로_둔다() {
    try (S3Presigner presigner = presigner()) {
      S3ObjectStorage storage = signing(presigner);
      URI plain = storage.issueDownloadUrl(KEY, Duration.ofMinutes(10));
      URI noStore = storage.issueNoStoreDownloadUrl(KEY, Duration.ofMinutes(10));

      Map<String, String> added = new HashMap<>(query(noStore));
      added.keySet().removeAll(query(plain).keySet());
      assertThat(added).isEqualTo(Map.of("response-cache-control", "private, no-store"));
      assertThat(query(noStore))
          .containsEntry("X-Amz-Expires", "600")
          .containsEntry("X-Amz-SignedHeaders", "host");
      assertThat(noStore.getRawPath()).isEqualTo(plain.getRawPath());
      assertThat(query(plain))
          .noneSatisfy((name, value) -> assertThat(name).startsWith("response-"));
    }
  }

  @Test
  void 반환_기한이_있는_저장_금지_링크도_기한을_넘기지_않는다() {
    try (S3Presigner presigner = presigner()) {
      S3ObjectStorage storage = signing(presigner);
      Instant now = Instant.now();

      Map<String, String> query =
          query(storage.issueNoStoreDownloadUrlUntil(KEY, now, now.plusSeconds(120)));

      assertThat(query).containsEntry("response-cache-control", "private, no-store");
      assertThat(Long.parseLong(query.get("X-Amz-Expires"))).isBetween(1L, 120L);
      assertThatIllegalArgumentException()
          .isThrownBy(() -> storage.issueNoStoreDownloadUrlUntil(KEY, now, now));
    }
  }

  private static PresignedGetObjectRequest signedRequest(URI uri, Instant expiry)
      throws MalformedURLException {
    PresignedGetObjectRequest request = mock(PresignedGetObjectRequest.class);
    when(request.expiration()).thenReturn(expiry);
    when(request.url()).thenReturn(uri.toURL());
    return request;
  }
}
