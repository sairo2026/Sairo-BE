package com.sairo.be.global.web;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/** API 요청의 앱 안 처리 시간을 묶음(고정 목록)과 읽기·쓰기 구분별로만 잰다. IP·사용자·경로 원문·쿼리는 지표에 넣지 않는다. */
@Profile("!migrate")
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class RequestLatencyFilter extends OncePerRequestFilter {

  static final String METER = "sairo_request_latency";

  private final MeterRegistry registry;

  public RequestLatencyFilter(MeterRegistry registry) {
    this.registry = registry;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    if (WarmupRequestToken.matches(request.getHeader(WarmupRequestToken.HEADER))) {
      return true;
    }
    String path = request.getRequestURI();
    return !(path.equals("/api") || path.startsWith("/api/"));
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    long startedAt = System.nanoTime();
    try {
      filterChain.doFilter(request, response);
    } finally {
      String group = RequestLatencyGroups.of(pattern(request));
      String kind = RequestLatencyGroups.kind(request.getMethod());
      RequestCompletion.whenAnswered(
          request, () -> record(group, kind, System.nanoTime() - startedAt));
    }
  }

  void record(String group, String kind, long nanos) {
    Timer.builder(METER)
        .tag("group", group)
        .tag("kind", kind)
        .publishPercentiles(0.5, 0.95, 0.99)
        .distributionStatisticExpiry(Duration.ofMinutes(10))
        .distributionStatisticBufferLength(3)
        .register(registry)
        .record(nanos, TimeUnit.NANOSECONDS);
  }

  private static String pattern(HttpServletRequest request) {
    Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return pattern == null ? null : pattern.toString();
  }
}
