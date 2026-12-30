package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URI;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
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

  private static PresignedGetObjectRequest signedRequest(URI uri, Instant expiry)
      throws MalformedURLException {
    PresignedGetObjectRequest request = mock(PresignedGetObjectRequest.class);
    when(request.expiration()).thenReturn(expiry);
    when(request.url()).thenReturn(uri.toURL());
    return request;
  }
}
