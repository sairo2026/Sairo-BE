package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.StubAttachmentScanner;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.uploaded-file-scan-enabled=true")
class OfficeEvidenceScanIntegrationTest extends AuthIntegrationTestBase {

  private static final String REGISTRATION =
      """
      {"entityType":"INDIVIDUAL","registrationAuthority":"서울특별시 종로구",
       "realEstateLicenseNumber":"S-1","businessRegistrationNumber":"1313131313",
       "requestedOfficeName":"합성공인중개사","requestedRepresentativeName":"홍대표",
       "requestedRepresentativePhone":"02-123-4567","requestedAddress":"서울 종로구 1",
       "applicantRegistrationRelation":"REPRESENTATIVE"}
      """;

  private ResultActions submit(long id, Cookie session, String last) throws Exception {
    MockMultipartHttpServletRequestBuilder request =
        multipart("/api/office-registrations/{id}/evidence", id);
    for (String type :
        List.of("BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION")) {
      String text = type.equals("REPRESENTATIVE_QUALIFICATION") ? last : "clean";
      request
          .file(
              new MockMultipartFile(
                  "file",
                  "a.pdf",
                  "application/pdf",
                  ("%PDF-1.4 " + text).getBytes(StandardCharsets.ISO_8859_1)))
          .param("evidenceType", type);
    }
    return mockMvc.perform(
        request
            .cookie(session)
            .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
            .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE));
  }

  @Test
  void 하나라도_악성이거나_검사하지_못하면_아무것도_저장하지_않고_깨끗하면_심사로_넘긴다() throws Exception {
    saveEmailUser("scan@example.com", "010-7777-8888");
    Cookie session = login("scan@example.com", PASSWORD);
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPost("/api/office-registrations", REGISTRATION, session))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("registrationId")
            .longValue();

    assertError(submit(id, session, StubAttachmentScanner.REJECT_MARKER), ErrorCode.INVALID_REQUEST)
        .andExpect(
            jsonPath("$.fieldErrors[0].field").value("evidenceType.REPRESENTATIVE_QUALIFICATION"));
    assertError(
            submit(id, session, StubAttachmentScanner.UNAVAILABLE_MARKER),
            ErrorCode.SERVICE_UNAVAILABLE)
        .andExpect(jsonPath("$.retryAfterSeconds").value(30));
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM office_registration_evidence", Long.class))
        .isZero();

    submit(id, session, "clean").andExpect(status().isOk());
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_registration WHERE id = ?", String.class, id))
        .isEqualTo("PENDING_REVIEW");
  }
}
