package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ClientBuildMetricsFilterTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ClientBuildMetricsFilter filter = new ClientBuildMetricsFilter(registry);

  private void call(String uri, String header) throws Exception {
    call(uri, header, 200);
  }

  private void call(String uri, String header, int status) throws Exception {
    var request = new MockHttpServletRequest("GET", uri);
    request.setRequestURI(uri);
    if (header != null) {
      request.addHeader(ClientBuildMetricsFilter.HEADER, header);
    }
    var response = new MockHttpServletResponse();
    filter.doFilter(
        request,
        response,
        (req, res) -> ((jakarta.servlet.http.HttpServletResponse) res).setStatus(status));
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
  void 인증되지_않은_요청은_세지_않아_자리를_채울_수_없다() throws Exception {
    for (int i = 0; i < ClientBuildMetricsFilter.MAX_BUILDS + 5; i++) {
      call("/api/customers", String.format("%08x", i + 500), 401);
      call("/api/customers", String.format("%08x", i + 900), 403);
    }
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters()).isEmpty();
    call("/api/customers", "0a1b2c3d");
    assertThat(count("0a1b2c3d")).isEqualTo(1);
  }

  @Test
  void api가_아닌_경로는_세지_않는다() throws Exception {
    call("/actuator/health", "0a1b2c3d");
    assertThat(registry.find(ClientBuildMetricsFilter.METER).counters()).isEmpty();
  }
}
