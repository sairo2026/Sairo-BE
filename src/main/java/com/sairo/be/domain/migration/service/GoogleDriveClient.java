package com.sairo.be.domain.migration.service;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.error.FieldErrorCode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.BodySubscribers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Slf4j
@Profile("!migrate")
@Component
public class GoogleDriveClient {

  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final String SHEET_TYPE = "application/vnd.google-apps.spreadsheet";
  private static final String XLSX_TYPE =
      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
  private static final int SMALL_BODY = 64 * 1024;
  private static final long EXPORT_LIMIT = 10L * 1024 * 1024;
  private static final Duration REVOKE_LIMIT = Duration.ofSeconds(3);
  private static final String NOT_CONFIGURED = "accessNotConfigured";
  private static final Set<String> BUSY =
      Set.of(
          "rateLimitExceeded",
          "userRateLimitExceeded",
          "sharingRateLimitExceeded",
          "dailyLimitExceeded",
          "quotaExceeded");
  private static final Set<String> NOT_EXPORTABLE =
      Set.of("fileNotExportable", "cannotExportFile", "cannotDownloadFile", "fileNotDownloadable");

  private final String apiBaseUrl;
  private final String oauthBaseUrl;
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(3))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  public GoogleDriveClient(
      @Value("${sairo.google-sheets.api-base-url:https://www.googleapis.com}") String apiBaseUrl,
      @Value("${sairo.google-sheets.oauth-base-url:https://oauth2.googleapis.com}")
          String oauthBaseUrl) {
    this.apiBaseUrl = trusted(apiBaseUrl, "www.googleapis.com");
    this.oauthBaseUrl = trusted(oauthBaseUrl, "oauth2.googleapis.com");
  }

  record Sheet(String name, byte[] content) {
    @Override
    public String toString() {
      return "Sheet";
    }
  }

  private record Reply(int status, byte[] body) {}

  private static final class BodyTooLargeException extends IOException {}

  Sheet read(String fileId, String token, long deadline) {
    String file = apiBaseUrl + "/drive/v3/files/" + fileId;
    Reply found;
    try {
      found =
          get(
              file + "?fields=name,mimeType,trashed&supportsAllDrives=true",
              token,
              SMALL_BODY,
              deadline);
    } catch (BodyTooLargeException e) {
      throw rejected("metadata", 200, "bodyTooLarge");
    }
    requireOk("metadata", found);
    JsonNode metadata = json(found.body());
    if (metadata == null) {
      throw rejected("metadata", 200, "unreadable");
    }
    if (metadata.path("trashed").asBoolean(false)) {
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);
    }
    if (!SHEET_TYPE.equals(metadata.path("mimeType").asString(""))) {
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_NOT_SUPPORTED);
    }
    Reply exported;
    try {
      exported = get(file + "/export?mimeType=" + encode(XLSX_TYPE), token, EXPORT_LIMIT, deadline);
    } catch (BodyTooLargeException e) {
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_TOO_LARGE);
    }
    requireOk("export", exported);
    if (exported.body().length == 0) {
      throw ImportRequestParser.invalid("file", FieldErrorCode.REQUIRED, "파일이 필요합니다.");
    }
    return new Sheet(metadata.path("name").asString(""), exported.body());
  }

  boolean revoke(String token, long deadline) {
    long now = System.nanoTime();
    long left = Math.min(deadline - now, REVOKE_LIMIT.toNanos());
    if (left <= 0) {
      return false;
    }
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(oauthBaseUrl + "/revoke"))
              .header("Content-Type", "application/x-www-form-urlencoded")
              .POST(HttpRequest.BodyPublishers.ofString("token=" + encode(token)))
              .build();
      Reply reply = send(request, SMALL_BODY, now + left);
      if (reply.status() == 200) {
        return true;
      }
      JsonNode body = json(reply.body());
      if (reply.status() == 400
          && body != null
          && "invalid_token".equals(body.path("error").asString(""))) {
        return true;
      }
      log.warn("구글 시트 권한을 풀지 못했습니다. status={}", reply.status());
    } catch (RuntimeException | BodyTooLargeException e) {
      log.warn("구글 시트 권한을 풀지 못했습니다. failureType={}", e.getClass().getSimpleName());
    }
    return false;
  }

  private Reply get(String uri, String token, long limit, long deadline)
      throws BodyTooLargeException {
    return send(
        HttpRequest.newBuilder(URI.create(uri))
            .header("Authorization", "Bearer " + token)
            .GET()
            .build(),
        limit,
        deadline);
  }

  private Reply send(HttpRequest request, long limit, long deadline) throws BodyTooLargeException {
    CompletableFuture<HttpResponse<byte[]>> pending =
        http.sendAsync(
            request, info -> new LimitedBody(info.statusCode() == 200 ? limit : SMALL_BODY));
    try {
      HttpResponse<byte[]> response =
          pending.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
      return new Reply(response.statusCode(), response.body());
    } catch (TimeoutException e) {
      pending.cancel(true);
      throw unavailable("transport", 0, "timeout");
    } catch (InterruptedException e) {
      pending.cancel(true);
      Thread.currentThread().interrupt();
      throw unavailable("transport", 0, "interrupted");
    } catch (ExecutionException e) {
      for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
        if (cause instanceof BodyTooLargeException) {
          throw new BodyTooLargeException();
        }
      }
      throw unavailable("transport", 0, e.getCause().getClass().getSimpleName());
    }
  }

  private static void requireOk(String stage, Reply reply) {
    int status = reply.status();
    if (status == 200) {
      return;
    }
    if (status == 401) {
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_AUTH_EXPIRED);
    }
    if (status == 404) {
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);
    }
    String reason = reason(reply.body());
    if (status >= 500 || status == 429 || status == 403 && BUSY.contains(reason)) {
      throw unavailable(stage, status, reason);
    }
    if (status != 403 || NOT_CONFIGURED.equals(reason)) {
      throw rejected(stage, status, reason);
    }
    if ("exportSizeLimitExceeded".equals(reason)) {
      throw new BusinessException(ErrorCode.GOOGLE_SHEET_TOO_LARGE);
    }
    throw new BusinessException(
        NOT_EXPORTABLE.contains(reason)
            ? ErrorCode.GOOGLE_SHEET_NOT_SUPPORTED
            : ErrorCode.GOOGLE_SHEET_ACCESS_DENIED);
  }

  private static String reason(byte[] body) {
    JsonNode parsed = json(body);
    String reason =
        parsed == null
            ? ""
            : parsed.path("error").path("errors").path(0).path("reason").asString("");
    return reason.matches("[A-Za-z]{1,60}") ? reason : "unknown";
  }

  private static JsonNode json(byte[] body) {
    try {
      return MAPPER.readTree(body);
    } catch (JacksonException e) {
      return null;
    }
  }

  private static BusinessException unavailable(String stage, int status, String reason) {
    log.warn("구글 시트를 읽지 못했습니다. stage={} status={} reason={}", stage, status, reason);
    return new BusinessException(ErrorCode.GOOGLE_SHEET_UNAVAILABLE);
  }

  private static BusinessException rejected(String stage, int status, String reason) {
    log.error("구글 시트 요청이 거절됐습니다. 설정을 확인하세요. stage={} status={} reason={}", stage, status, reason);
    return new BusinessException(ErrorCode.GOOGLE_SHEET_FAILED);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String trusted(String baseUrl, String host) {
    URI uri = URI.create(baseUrl);
    boolean local = "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
    if (!local && !baseUrl.equals("https://" + host)) {
      throw new IllegalStateException("구글 주소 설정이 올바르지 않습니다.");
    }
    return baseUrl;
  }

  private static final class LimitedBody implements BodySubscriber<byte[]> {

    private final BodySubscriber<byte[]> delegate = BodySubscribers.ofByteArray();
    private final long limit;
    private Flow.Subscription subscription;
    private long received;
    private boolean stopped;

    private LimitedBody(long limit) {
      this.limit = limit;
    }

    @Override
    public CompletionStage<byte[]> getBody() {
      return delegate.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
      this.subscription = subscription;
      delegate.onSubscribe(subscription);
    }

    @Override
    public void onNext(List<ByteBuffer> items) {
      if (stopped) {
        return;
      }
      received += items.stream().mapToLong(ByteBuffer::remaining).sum();
      if (received > limit) {
        stopped = true;
        subscription.cancel();
        delegate.onError(new BodyTooLargeException());
        return;
      }
      delegate.onNext(items);
    }

    @Override
    public void onError(Throwable throwable) {
      if (!stopped) {
        delegate.onError(throwable);
      }
    }

    @Override
    public void onComplete() {
      if (!stopped) {
        delegate.onComplete();
      }
    }
  }
}
