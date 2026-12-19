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
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** 요청 헤더의 프런트 빌드 식별자별 요청 수만 센다. 식별자 외의 요청 정보는 기록하지 않는다. */
@Profile("!migrate")
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class ClientBuildMetricsFilter extends OncePerRequestFilter {

  static final String HEADER = "X-Sairo-Client-Build";
  static final String METER = "sairo_client_build_requests";
  static final int MAX_BUILDS = 32;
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
    filterChain.doFilter(request, response);
    int status = response.getStatus();
    if (status != HttpServletResponse.SC_UNAUTHORIZED
        && status != HttpServletResponse.SC_FORBIDDEN) {
      registry.counter(METER, "build", label(request.getHeader(HEADER))).increment();
    }
  }

  private String label(String header) {
    if (header == null) {
      return "none";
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
