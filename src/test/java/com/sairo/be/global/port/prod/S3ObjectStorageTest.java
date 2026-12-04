package com.sairo.be.global.port.prod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.MalformedURLException;
import java.net.URI;
import java.time.Instant;
import org.junit.jupiter.api.Test;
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

  private static PresignedGetObjectRequest signedRequest(URI uri, Instant expiry)
      throws MalformedURLException {
    PresignedGetObjectRequest request = mock(PresignedGetObjectRequest.class);
    when(request.expiration()).thenReturn(expiry);
    when(request.url()).thenReturn(uri.toURL());
    return request;
  }
}
