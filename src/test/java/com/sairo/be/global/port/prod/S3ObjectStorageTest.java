package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sairo.be.global.port.ObjectStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

class S3ObjectStorageTest {

  @Test
  void attachmentReaderSeesLengthAndMissingObjectDoesNotInvokeIt() throws IOException {
    S3Client client = mock(S3Client.class);
    var storage = new S3ObjectStorage(client, mock(S3Presigner.class), "synthetic");
    var stream =
        new ResponseInputStream<>(
            GetObjectResponse.builder().contentLength(1L).build(),
            AbortableInputStream.create(new ByteArrayInputStream(new byte[] {42})));
    when(client.getObject(any(GetObjectRequest.class)))
        .thenReturn(stream)
        .thenThrow(NoSuchKeyException.builder().build());
    assertThat(
            storage.readContent(
                "a",
                (input, length) -> {
                  assertThat(length).isOne();
                  assertThat(input).isSameAs(stream);
                  assertThat(input.read()).isEqualTo(42);
                  assertThat(input.read()).isEqualTo(-1);
                }))
        .isTrue();
    assertThat(
            storage.readContent(
                "missing",
                (input, length) -> {
                  throw new AssertionError();
                }))
        .isFalse();
  }

  @Test
  void 제한을_정한_저장만_그_시간에_끊고_나머지는_제한하지_않는다() {
    S3Client client = mock(S3Client.class);
    var storage = new S3ObjectStorage(client, mock(S3Presigner.class), "synthetic");
    storage.put("limited", new byte[] {1}, "image/png", ObjectStorage.PUT_LIMIT);
    storage.put("open", new byte[] {1}, "image/png");

    var requests = ArgumentCaptor.forClass(PutObjectRequest.class);
    verify(client, times(2)).putObject(requests.capture(), any(RequestBody.class));
    var limited = requests.getAllValues().getFirst();
    assertThat(limited.key()).isEqualTo("limited");
    assertThat(limited.overrideConfiguration().orElseThrow().apiCallTimeout())
        .hasValue(Duration.ofSeconds(60));
    var open = requests.getAllValues().getLast();
    assertThat(open.key()).isEqualTo("open");
    assertThat(open.overrideConfiguration()).isEmpty();
  }

  @Test
  void partialAttachmentAbortsDownloadAndPropagatesFailure() {
    S3Client client = mock(S3Client.class);
    var storage = new S3ObjectStorage(client, mock(S3Presigner.class), "synthetic");
    AtomicBoolean aborted = new AtomicBoolean();
    when(client.getObject(any(GetObjectRequest.class)))
        .thenReturn(
            new ResponseInputStream<>(
                GetObjectResponse.builder().contentLength(2L).build(),
                AbortableInputStream.create(
                    new ByteArrayInputStream(new byte[] {42, 24}), () -> aborted.set(true))));
    assertThatThrownBy(
            () ->
                storage.readContent(
                    "a",
                    (input, length) -> {
                      input.read();
                      throw new IOException("write failed");
                    }))
        .isInstanceOf(IOException.class)
        .hasMessage("write failed");
    assertThat(aborted).isTrue();
  }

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

  @Test
  void 정한_크기를_넘는_파일은_내용을_읽지_않고_끊는다() throws Exception {
    S3Client client = mock(S3Client.class);
    S3ObjectStorage storage = new S3ObjectStorage(client, mock(S3Presigner.class), "synthetic");
    for (long length : new long[] {3, 4}) {
      InputStream body = spy(new ByteArrayInputStream(new byte[] {1, 2, 3, 4}, 0, (int) length));
      AtomicBoolean aborted = new AtomicBoolean();
      when(client.getObject(any(GetObjectRequest.class)))
          .thenReturn(
              new ResponseInputStream<>(
                  GetObjectResponse.builder().contentLength(length).build(),
                  AbortableInputStream.create(body, () -> aborted.set(true))));
      var found = storage.findUpTo("synthetic", 3);
      if (length <= 3) {
        assertThat(found)
            .hasValueSatisfying(content -> assertThat(content).containsExactly(1, 2, 3));
        assertThat(aborted).isFalse();
      } else {
        assertThat(found).isEmpty();
        assertThat(aborted).isTrue();
        verify(body, never()).read(any(byte[].class), anyInt(), anyInt());
      }
    }
    when(client.getObject(any(GetObjectRequest.class)))
        .thenThrow(NoSuchKeyException.builder().build());
    assertThat(storage.findUpTo("synthetic", 3)).isEmpty();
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
  void 첨부로_내려받는_링크는_저장_금지에_첨부_표시만_더하고_기한을_지킨다() {
    try (S3Presigner presigner = presigner()) {
      S3ObjectStorage storage = signing(presigner);
      Instant now = Instant.now();
      URI noStore = storage.issueNoStoreDownloadUrl(KEY, Duration.ofMinutes(10));
      URI attachment = storage.issueAttachmentDownloadUrl(KEY, Duration.ofMinutes(10));

      Map<String, String> added = new HashMap<>(query(attachment));
      added.keySet().removeAll(query(noStore).keySet());
      assertThat(added).isEqualTo(Map.of("response-content-disposition", "attachment"));
      assertThat(query(attachment)).containsEntry("response-cache-control", "private, no-store");

      Map<String, String> limited =
          query(storage.issueAttachmentDownloadUrlUntil(KEY, now, now.plusSeconds(120)));
      assertThat(limited).containsEntry("response-content-disposition", "attachment");
      assertThat(Long.parseLong(limited.get("X-Amz-Expires"))).isBetween(1L, 120L);
      assertThatIllegalArgumentException()
          .isThrownBy(() -> storage.issueAttachmentDownloadUrlUntil(KEY, now, now));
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
