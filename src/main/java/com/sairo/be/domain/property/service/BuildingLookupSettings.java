package com.sairo.be.domain.property.service;

import com.sairo.be.global.security.access.LaunchAccess.BuildingLookupAvailability;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Profile("!migrate")
@Component
public class BuildingLookupSettings implements BuildingLookupAvailability {

  private static final Pattern PERCENT_ENCODED = Pattern.compile("%[0-9A-Fa-f]{2}");

  private final boolean enabled;
  private final String buildingHubApiKey;
  private final String jusoSearchApiKey;
  private final String buildingHubBaseUrl;
  private final String jusoBaseUrl;
  private final int connectTimeoutMillis;
  private final int readTimeoutMillis;
  private final int deadlineMillis;
  private final int dailyUpstreamLimit;

  public BuildingLookupSettings(
      @Value("${sairo.property.building-lookup.enabled:false}") boolean enabled,
      @Value("${sairo.property.building-lookup.building-hub-api-key:}") String buildingHubApiKey,
      @Value("${sairo.property.building-lookup.juso-search-api-key:}") String jusoSearchApiKey,
      @Value(
              "${sairo.property.building-lookup.building-hub-base-url:https://apis.data.go.kr/1613000/BldRgstHubService}")
          String buildingHubBaseUrl,
      @Value("${sairo.property.building-lookup.juso-base-url:https://business.juso.go.kr/addrlink}")
          String jusoBaseUrl,
      @Value("${sairo.property.building-lookup.connect-timeout-millis:2000}")
          int connectTimeoutMillis,
      @Value("${sairo.property.building-lookup.read-timeout-millis:3000}") int readTimeoutMillis,
      @Value("${sairo.property.building-lookup.deadline-millis:8000}") int deadlineMillis,
      @Value("${sairo.property.building-lookup.daily-upstream-limit:8000}")
          int dailyUpstreamLimit) {
    this.enabled = enabled;
    this.buildingHubApiKey = buildingHubApiKey == null ? "" : buildingHubApiKey.strip();
    this.jusoSearchApiKey = jusoSearchApiKey == null ? "" : jusoSearchApiKey.strip();
    this.buildingHubBaseUrl = buildingHubBaseUrl;
    this.jusoBaseUrl = jusoBaseUrl;
    this.connectTimeoutMillis = connectTimeoutMillis;
    this.readTimeoutMillis = readTimeoutMillis;
    this.deadlineMillis = deadlineMillis;
    this.dailyUpstreamLimit = dailyUpstreamLimit;
  }

  public boolean enabled() {
    return enabled;
  }

  @Override
  public boolean buildingLookupAvailable() {
    return searchConfigured() && registerConfigured();
  }

  public boolean searchConfigured() {
    return enabled && !jusoSearchApiKey.isEmpty();
  }

  public boolean registerConfigured() {
    return enabled && !buildingHubApiKey.isEmpty();
  }

  String buildingHubKey() {
    return decodedOnce(buildingHubApiKey);
  }

  String jusoSearchKey() {
    return decodedOnce(jusoSearchApiKey);
  }

  String buildingHubBaseUrl() {
    return buildingHubBaseUrl;
  }

  String jusoBaseUrl() {
    return jusoBaseUrl;
  }

  long deadlineNanos() {
    return Duration.ofMillis(deadlineMillis).toNanos();
  }

  int dailyUpstreamLimit() {
    return dailyUpstreamLimit;
  }

  RestClient newRestClient() {
    var http =
        HttpClient.newBuilder().connectTimeout(Duration.ofMillis(connectTimeoutMillis)).build();
    var factory = new JdkClientHttpRequestFactory(http);
    factory.setReadTimeout(Duration.ofMillis(readTimeoutMillis));
    return RestClient.builder().requestFactory(factory).build();
  }

  static String decodedOnce(String key) {
    return PERCENT_ENCODED.matcher(key).find()
        ? URLDecoder.decode(key.replace("+", "%2B"), StandardCharsets.UTF_8)
        : key;
  }
}
