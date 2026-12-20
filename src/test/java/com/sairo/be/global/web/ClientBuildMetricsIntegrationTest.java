package com.sairo.be.global.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@IntegrationTest
class ClientBuildMetricsIntegrationTest extends CustomerIntegrationTestBase {

  @Autowired private MeterRegistry registry;

  private double count(String build) {
    var counter = registry.find(ClientBuildMetricsFilter.METER).tag("build", build).counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  void 인증된_요청만_보안_체인_뒤에서_빌드별로_세고_인증_안_된_요청은_세지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    double before = count("1a2b3c4d");
    mockMvc
        .perform(
            get("/api/customers")
                .cookie(cookieOf(owner))
                .header(ClientBuildMetricsFilter.HEADER, "1a2b3c4d"))
        .andExpect(status().isOk());
    assertThat(count("1a2b3c4d")).isEqualTo(before + 1);

    double invalidBefore = count("invalid");
    double noneBefore = count("none");
    mockMvc
        .perform(get("/api/customers").header(ClientBuildMetricsFilter.HEADER, "5e6f7a8b"))
        .andExpect(status().isUnauthorized());
    assertThat(count("5e6f7a8b")).isZero();
    assertThat(count("invalid")).isEqualTo(invalidBefore);
    assertThat(count("none")).isEqualTo(noneBefore);
  }
}
