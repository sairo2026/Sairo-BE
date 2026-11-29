package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.sairo.be.support.IntegrationTest;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsProperties;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** 외부 스캐너의 무작위 경로 요청이 http.server.requests의 uri 태그를 채워 정상 API 지표를 밀어내지 못하게 한다. */
@IntegrationTest
class HttpServerMetricsUriTagIntegrationTest {

  private static final String METRIC = "http.server.requests";

  @Autowired private MockMvc mockMvc;
  @Autowired private MeterRegistry meterRegistry;
  @Autowired private MetricsProperties metricsProperties;

  @Autowired
  @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping handlerMapping;

  @Test
  void 무작위_경로_요청은_고유_uri_태그를_만들지_않는다() throws Exception {
    Set<String> before = uriTags();
    String marker = UUID.randomUUID().toString().substring(0, 8);
    for (int i = 0; i < 40; i++) {
      String token = marker + i;
      mockMvc.perform(get("/wp-admin/" + token + ".php")).andReturn();
      mockMvc.perform(get("/api/" + token)).andReturn();
      mockMvc.perform(get("/api/properties/" + token + "/zz")).andReturn();
      mockMvc.perform(post("/." + token)).andReturn();
    }

    mockMvc.perform(get("/api/probe/public")).andReturn();

    Set<String> added = new TreeSet<>(uriTags());
    added.removeAll(before);
    assertThat(uriTags()).contains("/api/probe/public");
    added.remove("/api/probe/public");
    assertThat(added).noneMatch(tag -> tag.contains(marker));
    assertThat(added).hasSizeLessThanOrEqualTo(3);
  }

  @Test
  void uri_태그_상한은_등록된_API_경로_수보다_커서_정상_API_지표가_잘리지_않는다() {
    Set<String> patterns =
        handlerMapping.getHandlerMethods().keySet().stream()
            .flatMap(info -> info.getPatternValues().stream())
            .collect(Collectors.toSet());
    int limit = metricsProperties.getWeb().getServer().getMaxUriTags();

    assertThat(limit).isGreaterThan(patterns.size());
  }

  private Set<String> uriTags() {
    return meterRegistry.find(METRIC).meters().stream()
        .map(Meter::getId)
        .map(id -> id.getTag("uri"))
        .filter(tag -> tag != null)
        .collect(Collectors.toSet());
  }
}
