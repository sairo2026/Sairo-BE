package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class ClientBuildMetricsFilterTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ClientBuildMetricsFilter filter = new ClientBuildMetricsFilter(registry);

  @BeforeEach
  void signIn() {
    SecurityContextHolder.getContext()
        .setAuthentication(new TestingAuthenticationToken("직원", "자격", "ROLE_AGENT"));
  }

  @AfterEach
  void signOut() {
    SecurityContextHolder.clearContext();
  }

  private void call(String uri, String header) throws Exception {
    var request = new MockHttpServletRequest("GET", uri);
    request.setRequestURI(uri);
    if (header != null) {
      request.addHeader(ClientBuildMetricsFilter.HEADER, header);
    }
    var response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> {});
  }

  private double count(String build) {
    var counter = registry.find(ClientBuildMetricsFilter.METER).tag("build", build).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void 헤더가_없거나_형식이_틀리면_none과_invalid로_센다() throws Exception {
    call("/api/customers", null);
    call("/api/customers", "../../etc");
    call("/api/customers", "ABCDEF12");
    assertThat(count("none")).isEqualTo(1);
    assertThat(count("invalid")).isEqualTo(2);
  }

  @Test
  void 올바른_식별자는_그대로_세고_개수는_상한을_넘지_않는다() throws Exception {
    call("/api/customers", "0a1b2c3d");
    call("/api/properties", "0a1b2c3d");
    assertThat(count("0a1b2c3d")).isEqualTo(2);
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 100));
    }
    assertThat(count("other")).isGreaterThan(0);
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters().size())
        .isLessThanOrEqualTo(ClientBuildMetricsFilter.MAX_BUILDS + 1);
  }

  @Test
  void 인증되지_않았거나_익명인_요청은_세지_않아_자리를_채울_수_없다() throws Exception {
    SecurityContextHolder.clearContext();
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 500));
    }
    SecurityContextHolder.getContext()
        .setAuthentication(
            new AnonymousAuthenticationToken(
                "키", "익명", java.util.List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 900));
    }
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters()).isEmpty();
    signIn();
    call("/api/customers", "0a1b2c3d");
    assertThat(count("0a1b2c3d")).isEqualTo(1);
  }

  @Test
  void api가_아닌_경로는_세지_않는다() throws Exception {
    call("/actuator/health", "0a1b2c3d");
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters()).isEmpty();
  }

  @Test
  void 예열_요청은_warmup_라벨로_분리하고_슬롯을_쓰지_않는다() throws Exception {
    call("/api/customers", ClientBuildMetricsFilter.WARMUP_LABEL);
    call("/api/customers", ClientBuildMetricsFilter.WARMUP_LABEL);
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS; i++) {
      call("/api/customers", String.format("%08x", i + 2000));
    }
    assertThat(count("warmup")).isEqualTo(2);
    assertThat(count("other")).isZero();
  }

  @Test
  void 보고기는_값이_바뀐_경우의_요약_문장을_만든다() throws Exception {
    var reporter = new ClientBuildMetricsReporter(registry);
    call("/api/customers", "0a1b2c3d");
    call("/api/customers", "warmup");
    registry
        .counter("sairo_count_job_finished", "kind", "customer", "status", "SUCCEEDED")
        .increment();
    assertThat(reporter.snapshot())
        .isEqualTo("builds[0a1b2c3d=1,warmup=1] countJobs[customer/SUCCEEDED=1]");
  }

  @Test
  void 보고기는_예약_주석_없이_자체_스케줄러를_시작하고_멈출_수_있다() throws Exception {
    var reporter = new ClientBuildMetricsReporter(registry);
    reporter.start();
    reporter.report();
    reporter.report();
    reporter.stop();
    assertThat(
            java.util.Arrays.stream(ClientBuildMetricsReporter.class.getDeclaredMethods())
                .anyMatch(
                    m ->
                        m.isAnnotationPresent(
                            org.springframework.scheduling.annotation.Scheduled.class)))
        .as("API 슬롯은 배치가 꺼져 예약 주석이 동작하지 않는다")
        .isFalse();
  }
}
