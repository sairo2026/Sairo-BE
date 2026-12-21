package com.sairo.be.global.web;

import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 인증된 요청 헤더의 프런트 빌드 식별자별 요청 수만 센다. 보안 필터 뒤에서 실행해 공개 경로 요청은 세지 않는다. */
@Profile("!migrate")
@Component
@Order(-50)
public class ClientBuildMetricsFilter extends OncePerRequestFilter {

  static final String HEADER = "X-Sairo-Client-Build";
  static final String METER = "sairo_client_build_requests";
  static final int MAX_BUILDS = 64;
  static final String WARMUP_LABEL = "warmup";
  private static final Pattern BUILD = Pattern.compile("[0-9a-f]{8}");

  private final MeterRegistry registry;
  private final Set<String> seen = ConcurrentHashMap.newKeySet();

  public ClientBuildMetricsFilter(MeterRegistry registry) {
    this.registry = registry;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String path = request.getRequestURI();
    return !(path.equals("/api") || path.startsWith("/api/"));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    if (authenticated()) {
      registry.counter(METER, "build", label(request.getHeader(HEADER))).increment();
    }
    filterChain.doFilter(request, response);
  }

  private static boolean authenticated() {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    return authentication != null
        && authentication.isAuthenticated()
        && !(authentication instanceof AnonymousAuthenticationToken);
  }

  private String label(String header) {
    if (header == null) {
      return "none";
    }
    if (WARMUP_LABEL.equals(header)) {
      return WARMUP_LABEL;
    }
    if (!BUILD.matcher(header).matches()) {
      return "invalid";
    }
    if (seen.contains(header)) {
      return header;
    }
    synchronized (seen) {
      if (seen.size() < MAX_BUILDS) {
        seen.add(header);
        return header;
      }
    }
    return "other";
  }
}
