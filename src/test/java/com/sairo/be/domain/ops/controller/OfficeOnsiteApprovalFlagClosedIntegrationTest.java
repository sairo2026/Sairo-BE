package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class OfficeOnsiteApprovalFlagClosedIntegrationTest extends OpsIntegrationTestBase {

  @DynamicPropertySource
  static void closeOnsiteApproval(DynamicPropertyRegistry registry) {
    registry.add("sairo.launch.office-onsite-approval", () -> false);
  }

  @Test
  void 플래그가_닫혀_있으면_로그인한_심사_운영자도_모든_현장_승인_엔드포인트가_닫혀_있다() throws Exception {
    Operator reviewer = createOperator("8102001", "심사", OperatorRole.REVIEW);
    Cookie session = operatorSession(reviewer);
    stepUp(session);
    List<String> urls =
        List.of(
            "/api/ops/office-onsite-designations",
            "/api/ops/office-onsite-designations/1/approve",
            "/api/ops/office-onsite-designations/1/revoke",
            "/api/ops/office-registrations/1/onsite-check",
            "/api/ops/office-registrations/1/approve-onsite");
    for (String url : urls) {
      assertError(mockMvc.perform(jsonPost(url, "{}", session)), ErrorCode.FEATURE_NOT_OPEN);
    }
    assertError(
        mockMvc.perform(get("/api/ops/office-onsite-designations").cookie(session)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_onsite_designation", Long.class))
        .isZero();
  }
}
