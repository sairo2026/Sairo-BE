package com.sairo.be.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class SecurityProbeRequestsTest {

  @Test
  void 메인_포트에_프로브를_열지_않으면_어떤_경로도_허용하지_않는다() {
    for (String path :
        new String[] {"/livez", "/readyz", "/actuator/prometheus", "/actuator/metrics"}) {
      assertThat(
              SecurityConfig.probeRequests(false).matches(new MockHttpServletRequest("GET", path)))
          .as(path)
          .isFalse();
    }
  }

  @Test
  void 메인_포트에_프로브를_열면_livez와_readyz만_허용한다() {
    var matcher = SecurityConfig.probeRequests(true);

    assertThat(matcher.matches(new MockHttpServletRequest("GET", "/livez"))).isTrue();
    assertThat(matcher.matches(new MockHttpServletRequest("GET", "/readyz"))).isTrue();
    for (String path :
        new String[] {
          "/actuator/prometheus", "/actuator/metrics", "/actuator", "/livez/x", "/api/me", "/"
        }) {
      assertThat(matcher.matches(new MockHttpServletRequest("GET", path))).as(path).isFalse();
    }
  }
}
