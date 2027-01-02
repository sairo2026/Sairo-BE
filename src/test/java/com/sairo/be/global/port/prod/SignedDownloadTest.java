package com.sairo.be.global.port.prod;

import static com.sairo.be.global.port.prod.SignedObjectStorageConfiguration.open;
import static org.assertj.core.api.Assertions.assertThat;

import com.sairo.be.global.port.ObjectStorage;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class SignedDownloadTest {
  private static final Duration TEN_MINUTES = Duration.ofMinutes(10);

  private final ObjectStorage storage = SignedObjectStorageConfiguration.storage();

  private static Map<String, List<String>> comparable(HttpResponse<byte[]> response) {
    Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    headers.putAll(response.headers().map());
    List.of("cache-control", "date", "x-amz-request-id", "x-amz-id-2").forEach(headers::remove);
    return headers;
  }

  @Test
  void 읽기_권한만_있는_서명으로_끝까지_받고_캐시_금지만_달라진다() throws Exception {
    byte[] content = "계약 서류 본문".repeat(50_000).getBytes(StandardCharsets.UTF_8);
    storage.put("contracts/1/document.pdf", content, "application/pdf");

    HttpResponse<byte[]> plain =
        open(storage.issueDownloadUrl("contracts/1/document.pdf", TEN_MINUTES).toString());
    HttpResponse<byte[]> noStore =
        open(storage.issueNoStoreDownloadUrl("contracts/1/document.pdf", TEN_MINUTES).toString());

    assertThat(plain.statusCode()).isEqualTo(200);
    assertThat(plain.headers().allValues("Cache-Control")).doesNotContain("private, no-store");
    assertThat(noStore.statusCode()).isEqualTo(200);
    assertThat(noStore.body()).isEqualTo(content);
    assertThat(noStore.headers().allValues("Cache-Control")).containsExactly("private, no-store");
    assertThat(noStore.headers().allValues("Content-Type")).containsExactly("application/pdf");
    assertThat(comparable(noStore)).isEqualTo(comparable(plain));

    HttpResponse<byte[]> attachment =
        open(
            storage.issueAttachmentDownloadUrl("contracts/1/document.pdf", TEN_MINUTES).toString());
    assertThat(attachment.statusCode()).isEqualTo(200);
    assertThat(attachment.body()).isEqualTo(content);
    assertThat(attachment.headers().allValues("Content-Disposition")).containsExactly("attachment");
    assertThat(attachment.headers().allValues("Cache-Control"))
        .containsExactly("private, no-store");
  }

  @Test
  void 받는_사람이_링크에서_캐시_금지를_빼거나_바꾸면_열리지_않는다() throws Exception {
    storage.put("exports/1/tampered.zip", new byte[] {1, 2, 3}, "application/zip");
    String link = storage.issueNoStoreDownloadUrl("exports/1/tampered.zip", TEN_MINUTES).toString();
    String parameter = "response-cache-control=private%2C%20no-store";

    assertThat(link).contains(parameter);
    assertThat(open(link).statusCode()).isEqualTo(200);
    assertThat(open(link.replace(parameter, "response-cache-control=public")).statusCode())
        .isEqualTo(403);
    assertThat(open(link.replace(parameter, "x=y")).statusCode()).isEqualTo(403);
  }
}
