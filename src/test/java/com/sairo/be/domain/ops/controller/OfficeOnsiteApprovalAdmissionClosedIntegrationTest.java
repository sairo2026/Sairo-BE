package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import com.sairo.be.support.fixture.AppUserBuilder;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class OfficeOnsiteApprovalAdmissionClosedIntegrationTest extends OpsIntegrationTestBase {

  @DynamicPropertySource
  static void closeOfficeAdmission(DynamicPropertyRegistry registry) {
    registry.add("sairo.launch.office-admission", () -> false);
    registry.add("sairo.launch.office-onsite-approval", () -> true);
  }

  @Test
  void 사무소_승인_문이_닫혀_있으면_현장_승인_플래그가_열려_있어도_현장_승인은_닫혀_있다() throws Exception {
    Operator reviewer = createOperator("8103001", "심사", OperatorRole.REVIEW);
    Cookie session = operatorSession(reviewer);
    stepUp(session);
    long applicant = appUserRepository.saveAndFlush(AppUserBuilder.anAppUser().build()).getId();
    long registration =
        jdbcTemplate.queryForObject(
            "INSERT INTO office_registration (applicant_user_id, status, entity_type,"
                + " registration_authority, real_estate_license_number,"
                + " business_registration_number, requested_office_name,"
                + " requested_representative_name, requested_representative_phone,"
                + " requested_address, applicant_registration_relation) VALUES (?, 'DRAFT',"
                + " 'INDIVIDUAL', '서울특별시 종로구', 'LIC-1', '1234567890', '사무소', '대표',"
                + " '02-123-4567', '주소', 'REPRESENTATIVE') RETURNING id",
            Long.class,
            applicant);

    mockMvcPost("/api/ops/office-registrations/1/approve-onsite", session);
    mockMvc
        .perform(
            jsonPost(
                "/api/ops/office-onsite-designations",
                "{\"registrationId\":"
                    + registration
                    + ",\"registrationAuthority\":\"서울특별시 종로구\",\"realEstateLicenseNumber\":\"LIC-1\","
                    + "\"businessRegistrationNumber\":\"1234567890\",\"reasonNote\":\"직접 방문\"}",
                session))
        .andExpect(status().isCreated());
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM office", Long.class)).isZero();
  }

  private void mockMvcPost(String url, Cookie session) throws Exception {
    assertError(mockMvc.perform(jsonPost(url, "{}", session)), ErrorCode.FEATURE_NOT_OPEN);
  }
}
