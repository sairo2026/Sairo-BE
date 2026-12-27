package com.sairo.be.domain.property.service;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class BuildingUpstreamHttp {

  static final JsonMapper MAPPER =
      JsonMapper.builder()
          .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .build();
  private static final int MAX_NUMBER_DIGITS = 32;
  private static final int MAX_BODY_BYTES = 4 * 1024 * 1024;

  record Raw(int status, String body) {}

  private BuildingUpstreamHttp() {}

  static URI uri(String base, String path, Map<String, String> params) {
    String query =
        params.entrySet().stream()
            .map(
                entry ->
                    UriUtils.encode(entry.getKey(), StandardCharsets.UTF_8)
                        + "="
                        + UriUtils.encode(entry.getValue(), StandardCharsets.UTF_8))
            .collect(Collectors.joining("&"));
    return URI.create(base + path + "?" + query);
  }

  static Map<String, String> params() {
    return new LinkedHashMap<>();
  }

  static Raw get(RestClient client, URI uri) {
    return client
        .get()
        .uri(uri)
        .accept(MediaType.APPLICATION_JSON)
        .exchange(
            (request, response) -> {
              byte[] body = response.getBody().readNBytes(MAX_BODY_BYTES + 1);
              if (body.length > MAX_BODY_BYTES) {
                throw new IOException("응답 크기 초과");
              }
              return new Raw(
                  response.getStatusCode().value(), new String(body, StandardCharsets.UTF_8));
            });
  }

  static JsonNode parse(String body) {
    return MAPPER.readTree(body);
  }

  static String text(JsonNode node, String name) {
    if (node == null || !node.hasNonNull(name)) {
      return null;
    }
    JsonNode value = node.get(name);
    if (!value.isString() && !value.isNumber()) {
      return null;
    }
    String text;
    if (value.isFloatingPointNumber()) {
      BigDecimal decimal = value.decimalValue();
      if (decimal.precision() > MAX_NUMBER_DIGITS
          || Math.abs((long) decimal.scale()) > MAX_NUMBER_DIGITS) {
        return "?";
      }
      text = decimal.toPlainString();
    } else {
      text = value.asString().strip();
    }
    return text.isEmpty() ? null : text;
  }

  static boolean wrongType(JsonNode node, String... names) {
    for (String name : names) {
      if (node.hasNonNull(name) && !node.get(name).isString() && !node.get(name).isNumber()) {
        return true;
      }
    }
    return false;
  }
}
