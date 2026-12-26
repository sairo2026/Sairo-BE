package com.sairo.be.domain.auth.service;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "sairo.kakao")
public record KakaoAppLoginProperties(@DefaultValue List<String> appReturnUris) {

  private static final int URI_MAX = 300;
  private static final Pattern SCHEME = Pattern.compile("^[a-z][a-z0-9+.-]*$");
  private static final Set<String> FORBIDDEN_SCHEMES =
      Set.of(
          "javascript",
          "data",
          "file",
          "http",
          "ftp",
          "vbscript",
          "about",
          "blob",
          "content",
          "intent");

  public KakaoAppLoginProperties {
    appReturnUris =
        appReturnUris == null
            ? List.of()
            : appReturnUris.stream()
                .filter(value -> value != null && !value.isBlank())
                .map(String::strip)
                .distinct()
                .toList();
    for (String value : appReturnUris) {
      if (!isAcceptableReturnUri(value)) {
        throw new IllegalArgumentException("sairo.kakao.app-return-uris에 허용할 수 없는 주소가 있습니다.");
      }
    }
  }

  public static KakaoAppLoginProperties disabled() {
    return new KakaoAppLoginProperties(List.of());
  }

  public boolean enabled() {
    return !appReturnUris.isEmpty();
  }

  public boolean allows(String candidate) {
    return candidate != null && appReturnUris.contains(candidate);
  }

  static boolean isAcceptableReturnUri(String value) {
    if (value == null
        || value.length() > URI_MAX
        || value.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
      return false;
    }
    try {
      URI uri = new URI(value);
      String scheme = uri.getScheme();
      if (scheme == null
          || !SCHEME.matcher(scheme).matches()
          || FORBIDDEN_SCHEMES.contains(scheme)
          || uri.isOpaque()
          || uri.getRawUserInfo() != null
          || uri.getRawQuery() != null
          || uri.getRawFragment() != null) {
        return false;
      }
      return !"https".equals(scheme) || uri.getHost() != null;
    } catch (URISyntaxException e) {
      return false;
    }
  }
}
