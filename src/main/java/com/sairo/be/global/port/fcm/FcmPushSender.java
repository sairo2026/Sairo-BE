package com.sairo.be.global.port.fcm;

import com.sairo.be.global.port.PushSender;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Profile("!migrate")
@Component
public class FcmPushSender implements PushSender {

  static final String REQUIRED_CHANNEL = "sairo_required";
  static final String OPTIONAL_CHANNEL = "sairo_optional";

  private static final Logger log = LoggerFactory.getLogger(FcmPushSender.class);
  private static final JsonMapper MAPPER = JsonMapper.builder().build();
  private static final Pattern PROJECT = Pattern.compile("^[a-z][a-z0-9-]{4,62}[a-z0-9]$");
  private static final Duration TOKEN_MARGIN = Duration.ofMinutes(5);

  private final FcmCredentials credentials;
  private final String tokenUrl;
  private final URI sendUri;
  private final Duration timeout;
  private final Clock clock;
  private final HttpClient http;
  private String accessToken;
  private Instant accessTokenUntil = Instant.EPOCH;

  public FcmPushSender(
      @Value("${sairo.push.enabled:false}") boolean enabled,
      @Value("${sairo.push.fcm.project-id:}") String projectId,
      @Value("${sairo.push.fcm.service-account:}") String serviceAccount,
      @Value("${sairo.push.fcm.base-url:https://fcm.googleapis.com}") String baseUrl,
      @Value("${sairo.push.fcm.token-url:https://oauth2.googleapis.com/token}") String tokenUrl,
      @Value("${sairo.push.fcm.timeout:5s}") Duration timeout,
      Clock clock) {
    String project = projectId == null ? "" : projectId.strip();
    boolean named = PROJECT.matcher(project).matches();
    this.credentials =
        enabled && named ? FcmCredentials.parse(serviceAccount, MAPPER).orElse(null) : null;
    if (enabled && credentials == null) {
      log.warn("푸시가 켜져 있지만 {} 설정이 없거나 올바르지 않아 보내지 않습니다.", named ? "서비스 계정" : "프로젝트 ID");
    }
    this.tokenUrl = tokenUrl;
    this.sendUri =
        credentials == null
            ? null
            : URI.create(
                baseUrl.replaceAll("/+$", "") + "/v1/projects/" + project + "/messages:send");
    this.timeout = timeout;
    this.clock = clock;
    this.http =
        credentials == null
            ? null
            : HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
  }

  @Override
  public boolean ready() {
    return credentials != null;
  }

  @Override
  public Result send(PushMessage message) {
    if (!ready()) {
      return Result.of(Outcome.UNAUTHORIZED, "NOT_CONFIGURED");
    }
    try {
      Result token = authorize();
      if (token != null) {
        return token;
      }
      HttpResponse<String> response = post(message);
      if (response.statusCode() == 401 && !"THIRD_PARTY_AUTH_ERROR".equals(code(response))) {
        accessToken = null;
        token = authorize();
        if (token != null) {
          return token;
        }
        response = post(message);
      }
      return result(response);
    } catch (HttpTimeoutException e) {
      return Result.of(Outcome.RETRY, "TIMEOUT");
    } catch (IOException e) {
      return Result.of(Outcome.RETRY, "CONNECTION_FAILED");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Result.of(Outcome.RETRY, "INTERRUPTED");
    }
  }

  private Result authorize() throws IOException, InterruptedException {
    Instant now = clock.instant();
    if (accessToken != null && now.isBefore(accessTokenUntil)) {
      return null;
    }
    accessToken = null;
    String form =
        "grant_type="
            + encode("urn:ietf:params:oauth:grant-type:jwt-bearer")
            + "&assertion="
            + encode(credentials.assertion(tokenUrl, now, MAPPER));
    HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(timeout)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    int status = response.statusCode();
    if (status == 429) {
      return new Result(Outcome.THROTTLED, "TOKEN_429", retryAfter(response, now));
    }
    if (status >= 500) {
      return Result.of(Outcome.RETRY, "TOKEN_" + status);
    }
    JsonNode body = json(response.body());
    String token = body == null ? "" : body.path("access_token").asString("");
    if (status != 200 || token.isBlank()) {
      return Result.of(Outcome.UNAUTHORIZED, "TOKEN_REJECTED");
    }
    long seconds = body.path("expires_in").asLong(0);
    accessToken = token;
    accessTokenUntil = now.plusSeconds(seconds).minus(TOKEN_MARGIN);
    return null;
  }

  private HttpResponse<String> post(PushMessage message) throws IOException, InterruptedException {
    return http.send(
        HttpRequest.newBuilder(sendUri)
            .timeout(timeout)
            .header("Authorization", "Bearer " + accessToken)
            .header("Content-Type", "application/json; charset=utf-8")
            .POST(HttpRequest.BodyPublishers.ofString(payload(message, clock.instant())))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static String payload(PushMessage message, Instant now) {
    String tag = "n-" + message.notificationId();
    long ttl = Math.max(0, Duration.between(now, message.expiresAt()).toSeconds());
    Map<String, Object> body = new LinkedHashMap<>();
    body.put(message.installationId() ? "fid" : "token", message.address());
    body.put("notification", Map.of("title", message.title(), "body", message.body()));
    body.put("data", Map.of("notificationId", String.valueOf(message.notificationId()), "v", "1"));
    body.put(
        "android",
        Map.of(
            "priority",
            "HIGH",
            "ttl",
            ttl + "s",
            "notification",
            Map.of(
                "channel_id",
                message.required() ? REQUIRED_CHANNEL : OPTIONAL_CHANNEL,
                "tag",
                tag,
                "visibility",
                "PRIVATE")));
    body.put(
        "apns",
        Map.of(
            "headers",
            Map.of(
                "apns-collapse-id",
                tag,
                "apns-expiration",
                String.valueOf(message.expiresAt().getEpochSecond()),
                "apns-priority",
                "10"),
            "payload",
            Map.of("aps", Map.of("sound", "default"))));
    return MAPPER.writeValueAsString(Map.of("message", body));
  }

  private Result result(HttpResponse<String> response) {
    int status = response.statusCode();
    if (status == 200) {
      return Result.of(Outcome.ACCEPTED, null);
    }
    String code = code(response);
    if ("UNREGISTERED".equals(code)) {
      return Result.of(Outcome.UNREGISTERED, code);
    }
    if ("SENDER_ID_MISMATCH".equals(code) || status == 400) {
      return Result.of(Outcome.REJECTED, code);
    }
    if ("THIRD_PARTY_AUTH_ERROR".equals(code)) {
      return Result.of(Outcome.RETRY, code);
    }
    if (status == 429) {
      return new Result(Outcome.THROTTLED, code, retryAfter(response, clock.instant()));
    }
    if (status >= 500) {
      return new Result(Outcome.RETRY, code, retryAfter(response, clock.instant()));
    }
    return Result.of(Outcome.UNAUTHORIZED, code);
  }

  private static String code(HttpResponse<String> response) {
    JsonNode body = json(response.body());
    if (body != null) {
      for (JsonNode detail : body.path("error").path("details")) {
        String code = detail.path("errorCode").asString("");
        if (code.matches("[A-Z_]{3,60}")) {
          return code;
        }
      }
      String status = body.path("error").path("status").asString("");
      if (status.matches("[A-Z_]{3,60}")) {
        return status;
      }
    }
    return "HTTP_" + response.statusCode();
  }

  private static Duration retryAfter(HttpResponse<String> response, Instant now) {
    String value = response.headers().firstValue("Retry-After").orElse("").strip();
    if (value.isEmpty()) {
      return null;
    }
    try {
      return value.matches("\\d{1,6}")
          ? Duration.ofSeconds(Long.parseLong(value))
          : Duration.between(
              now, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
    } catch (DateTimeParseException e) {
      return null;
    }
  }

  private static JsonNode json(String body) {
    try {
      return MAPPER.readTree(body);
    } catch (JacksonException e) {
      return null;
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }
}
