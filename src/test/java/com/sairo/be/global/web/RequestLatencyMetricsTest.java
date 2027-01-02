package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RequestLatencyMetricsTest {

  @Test
  void 경로_패턴은_고정된_묶음으로만_나뉜다() {
    assertThat(RequestLatencyGroups.of("/api/customers")).isEqualTo("customers");
    assertThat(RequestLatencyGroups.of("/api/customers/{id}")).isEqualTo("customers");
    assertThat(RequestLatencyGroups.of("/api/properties/{id}/photos")).isEqualTo("properties");
    assertThat(RequestLatencyGroups.of("/api/import-batches/{id}/execute")).isEqualTo("imports");
    assertThat(RequestLatencyGroups.of("/api/subscriptions/current")).isEqualTo("billing");
    assertThat(RequestLatencyGroups.of("/api/home")).isEqualTo("home");
    assertThat(RequestLatencyGroups.of("/api/customersx")).isEqualTo("other");
    assertThat(RequestLatencyGroups.of(null)).isEqualTo("other");
    assertThat(RequestLatencyGroups.of("/api/unknown/{id}")).isEqualTo("other");
  }

  @Test
  void 서버가_발급한_표지가_있는_워밍업_요청만_지연_집계에서_제외한다() {
    RequestLatencyFilter filter = new RequestLatencyFilter(new SimpleMeterRegistry());
    org.springframework.mock.web.MockHttpServletRequest warmup =
        new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/customers");
    warmup.addHeader(WarmupRequestToken.HEADER, WarmupRequestToken.value());
    org.springframework.mock.web.MockHttpServletRequest forged =
        new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/customers");
    forged.addHeader(ClientBuildMetricsFilter.HEADER, ClientBuildMetricsFilter.WARMUP_LABEL);
    forged.addHeader(WarmupRequestToken.HEADER, "warmup");
    org.springframework.mock.web.MockHttpServletRequest real =
        new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/customers");

    assertThat(filter.shouldNotFilter(warmup)).isTrue();
    assertThat(filter.shouldNotFilter(forged)).isFalse();
    assertThat(filter.shouldNotFilter(real)).isFalse();
  }

  @Test
  void 위조한_표지가_있는_요청도_지연_표본으로_기록된다() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RequestLatencyFilter filter = new RequestLatencyFilter(registry);
    org.springframework.mock.web.MockHttpServletRequest forged =
        new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/customers");
    forged.addHeader(ClientBuildMetricsFilter.HEADER, ClientBuildMetricsFilter.WARMUP_LABEL);
    forged.addHeader(WarmupRequestToken.HEADER, "warmup");

    filter.doFilter(
        forged,
        new org.springframework.mock.web.MockHttpServletResponse(),
        new org.springframework.mock.web.MockFilterChain());

    assertThat(registry.get("sairo_request_latency").timer().count()).isEqualTo(1);
  }

  @Test
  void 나중에_답하는_요청은_답이_끝날_때까지의_시간을_한_번만_기록한다() throws Exception {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    org.springframework.mock.web.MockHttpServletRequest request =
        new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/auth/login");
    request.setAsyncSupported(true);

    new RequestLatencyFilter(registry)
        .doFilter(
            request,
            new org.springframework.mock.web.MockHttpServletResponse(),
            (req, res) -> {
              req.setAttribute(
                  org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                  "/api/auth/login");
              req.startAsync();
            });
    assertThat(registry.find("sairo_request_latency").timer()).isNull();
    TimeUnit.MILLISECONDS.sleep(200);
    request.getAsyncContext().complete();

    var timer =
        registry.get("sairo_request_latency").tag("group", "auth").tag("kind", "write").timer();
    assertThat(timer.count()).isEqualTo(1);
    assertThat(timer.max(TimeUnit.MILLISECONDS)).isGreaterThanOrEqualTo(200);
  }

  @Test
  void 읽기와_쓰기를_구분한다() {
    assertThat(RequestLatencyGroups.kind("GET")).isEqualTo("read");
    assertThat(RequestLatencyGroups.kind("POST")).isEqualTo("write");
  }

  @Test
  void 보고_줄에는_묶음과_분위수만_담고_값이_같으면_다시_남기지_않는다() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    RequestLatencyFilter filter = new RequestLatencyFilter(registry);
    for (int i = 1; i <= 100; i++) {
      filter.record("customers", "read", TimeUnit.MILLISECONDS.toNanos(i));
    }
    filter.record("billing", "write", TimeUnit.MILLISECONDS.toNanos(40));
    RequestLatencyReporter reporter = new RequestLatencyReporter(registry, Duration.ofMinutes(5));

    String snapshot = reporter.snapshot();

    assertThat(snapshot)
        .contains("billing/write[n=1,")
        .contains("customers/read[n=100,")
        .doesNotContain("/api")
        .doesNotContain("userId");
    assertThat(snapshot)
        .containsPattern("customers/read\\[n=100,p50=\\d+,p95=\\d+,p99=\\d+,max=100\\]");
  }
}
