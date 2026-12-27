package com.sairo.be.domain.auth.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import org.junit.jupiter.api.Test;

@IntegrationTest
class MobileDeviceRegistrationClosedIntegrationTest extends PropertyIntegrationTestBase {

  @Test
  void 기본_설정은_푸시_토큰의_저장을_막고_기기_해제는_허용한다() throws Exception {
    var cookie = cookieOf(newStaff(OfficeMembershipRole.AGENT));
    String token = "synthetic-closed-push-token-".repeat(3);
    String registration =
        """
        {\"platform\":\"ANDROID\",\"appBuild\":1,\"token\":\"%s\"}
        """
            .formatted(token);

    assertError(
        mockMvc.perform(jsonPostAs("/api/devices", registration, cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM mobile_device", Long.class))
        .isZero();

    mockMvc
        .perform(jsonPostAs("/api/devices/unregister", "{\"token\":\"" + token + "\"}", cookie))
        .andExpect(status().isNoContent());
  }
}
