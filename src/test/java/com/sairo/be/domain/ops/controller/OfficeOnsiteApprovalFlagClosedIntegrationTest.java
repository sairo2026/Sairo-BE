package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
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

  @Test
  void 플래그가_닫혀_있으면_신청_상세는_현장_승인_표를_조회하지_않는다() throws Exception {
    Operator reviewer = createOperator("8102002", "심사", OperatorRole.REVIEW);
    Cookie session = operatorSession(reviewer);
    long applicant = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()).getId();
    long registration =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation) VALUES (?, 'DRAFT',"
                + " 'INDIVIDUAL', '서울특별시 종로구', 'CLOSED-1', '3100000001', '사무소', '대표',"
                + " '02-123-4567', '주소', 'REPRESENTATIVE') RETURNING id",
            Long.class,
            applicant);
    String[] tables = {
      "office_registration_onsite_approval",
      "office_registration_onsite_check",
      "office_onsite_designation"
    };
    for (String table : tables) {
      jdbcTemplate.execute("ALTER TABLE " + table + " RENAME TO " + table + "_hidden");
    }
    try {
      mockMvc
          .perform(get("/api/ops/office-registrations/" + registration).cookie(session))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.onsiteDesignation").doesNotExist())
          .andExpect(jsonPath("$.onsiteCheck").doesNotExist())
          .andExpect(jsonPath("$.onsiteApproval").doesNotExist());
    } finally {
      for (String table : tables) {
        jdbcTemplate.execute("ALTER TABLE " + table + "_hidden RENAME TO " + table);
      }
    }
  }
}
