package com.sairo.be.domain.property.service;

import com.sairo.be.domain.property.dto.response.AdResponses.AdContentView;
import com.sairo.be.domain.property.dto.response.AdResponses.AdItemView;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class AdContent {

  private static final int TOKEN_BYTES = 18;

  private AdContent() {}

  static List<String> changedKeys(AdContentView before, AdContentView after) {
    Map<String, String> left = values(before);
    Map<String, String> right = values(after);
    Set<String> keys = new LinkedHashSet<>(left.keySet());
    keys.addAll(right.keySet());
    return keys.stream().filter(key -> !Objects.equals(left.get(key), right.get(key))).toList();
  }

  private static Map<String, String> values(AdContentView content) {
    Map<String, String> values = new LinkedHashMap<>();
    values.put("HEADLINE", content.headline());
    values.put("BODY", content.body());
    content.items().forEach(item -> values.put(item.key(), item.label() + "\n" + item.value()));
    return values;
  }

  static String token(AdContentView content) {
    StringBuilder text = new StringBuilder();
    values(content)
        .forEach((key, value) -> text.append(key).append('\0').append(value).append('\0'));
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256")
              .digest(text.toString().getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(java.util.Arrays.copyOf(digest, TOKEN_BYTES));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static AdItemView item(String key, String label, String value) {
    return new AdItemView(key, label, value);
  }
}
