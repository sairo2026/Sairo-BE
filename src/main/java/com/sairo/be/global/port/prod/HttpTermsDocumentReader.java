package com.sairo.be.global.port.prod;

import com.sairo.be.global.port.TermsDocumentReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 프런트엔드가 버전별로 게시하는 약관 원문(`/legal/source/{약관 코드}/{버전}`)을 읽는다. 원문은 화면 값으로 채우기 전의 본문 상수이고 약관 카탈로그의
 * content_hash가 같은 본문으로 계산됐다. 주소가 설정되지 않으면 빈이 없어 매일 대조가 NOT_CONFIGURED로 건너뛴다. 404는 그 버전의 원문이 게시되지
 * 않은 것으로 보고 비어 있게 돌려주고, 연결 실패와 그 밖의 응답은 예외로 알린다.
 */
@Slf4j
@Component
@Profile("prod")
@ConditionalOnExpression("!'${sairo.legal.terms-source.base-url:}'.isBlank()")
public class HttpTermsDocumentReader implements TermsDocumentReader {

  static final String SOURCE_PATH = "/legal/source/";
  private static final int MAX_BYTES = 1024 * 1024;
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();
  private final String baseUrl;

  public HttpTermsDocumentReader(@Value("${sairo.legal.terms-source.base-url}") String baseUrl) {
    String trimmed = baseUrl.strip().replaceAll("/+$", "");
    URI parsed = URI.create(trimmed);
    if (!("https".equals(parsed.getScheme()) || "http".equals(parsed.getScheme()))
        || parsed.getHost() == null
        || parsed.getRawQuery() != null) {
      throw new IllegalArgumentException("약관 원문 주소는 http 또는 https 절대 주소여야 합니다.");
    }
    this.baseUrl = trimmed;
  }

  @Override
  public Optional<String> read(String termsCode, String termsVersion, String documentUrl) {
    URI uri = URI.create(baseUrl + SOURCE_PATH + segment(termsCode) + "/" + segment(termsVersion));
    HttpRequest request =
        HttpRequest.newBuilder(uri)
            .timeout(REQUEST_TIMEOUT)
            .header("Accept", "text/plain")
            .GET()
            .build();
    HttpResponse<byte[]> response;
    try {
      response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw new UncheckedIOException("약관 원문 주소에 연결할 수 없습니다.", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("약관 원문 읽기가 중단되었습니다.", e);
    }
    if (response.statusCode() == 404) {
      log.warn("게시된 약관 원문이 없습니다. terms={}:{}", termsCode, termsVersion);
      return Optional.empty();
    }
    if (response.statusCode() != 200) {
      throw new IllegalStateException("약관 원문 응답이 올바르지 않습니다. 상태 " + response.statusCode());
    }
    byte[] body = response.body();
    if (body.length > MAX_BYTES) {
      throw new IllegalStateException("약관 원문이 허용 크기를 넘습니다.");
    }
    return Optional.of(decode(body));
  }

  private static String segment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static String decode(byte[] body) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(body))
          .toString();
    } catch (CharacterCodingException e) {
      throw new IllegalStateException("약관 원문이 UTF-8이 아닙니다.", e);
    }
  }
}
