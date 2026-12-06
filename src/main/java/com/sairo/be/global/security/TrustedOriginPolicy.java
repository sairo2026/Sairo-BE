package com.sairo.be.global.security;

import com.sairo.be.global.error.BusinessException;
import com.sairo.be.global.error.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/**
 * 브라우저가 보낸 Origin(없으면 Referer)이 허용한 프런트엔드 출처인지 확인한다. 두 헤더가 모두 없으면 서버 간 호출로 보고 통과한다. 허용 출처는 프런트엔드 기준
 * 주소와 선택 설정 app.additional-trusted-origins(쉼표 구분)다.
 */
@Profile("!migrate")
@Component
public class TrustedOriginPolicy {

  private final Set<String> trusted = new HashSet<>();

  public TrustedOriginPolicy(
      @Value("${app.frontend-base-url:http://localhost:3000}") String frontendBaseUrl,
      @Value("${app.additional-trusted-origins:}") List<String> additionalOrigins) {
    String base = originOf(frontendBaseUrl);
    if (base != null) {
      trusted.add(base);
    }
    for (String extra : additionalOrigins) {
      String origin = originOf(extra == null ? null : extra.trim());
      if (origin != null) {
        trusted.add(origin);
      }
    }
  }

  public void requireTrustedOrigin(HttpServletRequest request) {
    String origin = request.getHeader(HttpHeaders.ORIGIN);
    if (origin != null) {
      requireTrusted(originOf(origin));
      return;
    }
    String referer = request.getHeader(HttpHeaders.REFERER);
    if (referer != null) {
      requireTrusted(originOf(referer));
    }
  }

  private void requireTrusted(String origin) {
    if (origin == null || !trusted.contains(origin)) {
      throw new BusinessException(ErrorCode.FORBIDDEN);
    }
  }

  static String originOf(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      URI uri = new URI(value.trim());
      String scheme = uri.getScheme();
      String host = uri.getHost();
      if (scheme == null || host == null || uri.getUserInfo() != null) {
        return null;
      }
      scheme = scheme.toLowerCase(Locale.ROOT);
      if (!scheme.equals("http") && !scheme.equals("https")) {
        return null;
      }
      int port = uri.getPort();
      boolean defaultPort =
          port < 0
              || (scheme.equals("http") && port == 80)
              || (scheme.equals("https") && port == 443);
      return scheme + "://" + host.toLowerCase(Locale.ROOT) + (defaultPort ? "" : ":" + port);
    } catch (URISyntaxException e) {
      return null;
    }
  }
}
