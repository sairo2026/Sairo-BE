package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.AuthFlowSupport.jsonPost;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.document-part-upload-enabled=true")
class OfficeEvidenceUploadIntegrationTest extends OpsIntegrationTestBase {

  private static final String REGISTRATION =
      """
      {"entityType":"INDIVIDUAL","registrationAuthority":"서울특별시 종로구",
       "realEstateLicenseNumber":"P-1","businessRegistrationNumber":"1313131313",
       "requestedOfficeName":"합성공인중개사","requestedRepresentativeName":"홍대표",
       "requestedRepresentativePhone":"02-123-4567","requestedAddress":"서울 종로구 1",
       "applicantRegistrationRelation":"REPRESENTATIVE"}
      """;

  @Test
  void 나눠_올린_증빙으로_제출하면_심사_중이_되고_남은_조각을_지운다() throws Exception {
    saveEmailUser("applicant@example.com", "010-1111-2222");
    Cookie session = login("applicant@example.com", PASSWORD);
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPost("/api/office-registrations", REGISTRATION, session))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("registrationId")
            .longValue();
    mockMvc
        .perform(get("/api/office-registrations/me").cookie(session))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.evidenceUpload.enabled").value(true))
        .andExpect(jsonPath("$.evidenceUpload.maxBytes").value(10485760))
        .andExpect(
            jsonPath(
                "$.evidenceUpload.extensions",
                Matchers.contains("gif", "jpeg", "jpg", "pdf", "png", "webp")));
    String url = "/api/office-registrations/" + id + "/evidence-uploads";
    saveEmailUser("parted@example.com", "010-3333-4444");
    Cookie otherSession = login("parted@example.com", PASSWORD);
    MockMultipartHttpServletRequestBuilder request =
        multipart("/api/office-registrations/{id}/evidence", id);
    for (String type :
        List.of("BROKERAGE_LICENSE", "BUSINESS_CERTIFICATE", "REPRESENTATIVE_QUALIFICATION")) {
      byte[] content = ("%PDF-1.4 " + type).getBytes(StandardCharsets.ISO_8859_1);
      String body =
          "{\"fileName\":\"a.pdf\",\"size\":"
              + content.length
              + ",\"sha256\":\""
              + HmacSupport.sha256Hex(content)
              + "\"}";
      assertError(mockMvc.perform(jsonPost(url, body, otherSession)), ErrorCode.RESOURCE_NOT_FOUND);
      long uploadId =
          AuthFlowSupport.json(
                  mockMvc
                      .perform(jsonPost(url, body, session))
                      .andExpect(status().isCreated())
                      .andReturn())
              .get("uploadId")
              .longValue();
      assertError(
          mockMvc.perform(get(url + "/" + uploadId).cookie(otherSession)),
          ErrorCode.RESOURCE_NOT_FOUND);
      mockMvc
          .perform(
              put(url + "/" + uploadId + "/parts/0")
                  .contentType(MediaType.APPLICATION_OCTET_STREAM)
                  .content(content)
                  .cookie(session)
                  .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                  .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
          .andExpect(status().isNoContent());
      request.param("evidenceType", type).param("uploadId", String.valueOf(uploadId));
    }
    mockMvc
        .perform(
            request
                .cookie(session)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isOk());

    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_registration WHERE id = ?", String.class, id))
        .isEqualTo("PENDING_REVIEW");
    assertThat(
            jdbcTemplate.queryForObject("SELECT count(*) FROM import_upload_part", Integer.class))
        .isZero();
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT count(*) FROM import_upload WHERE status = 'COMPLETED' AND office_id IS"
                    + " NULL",
                Integer.class))
        .isEqualTo(3);

    Cookie reviewer = operatorSession(createOperator("8001090", "심사", OperatorRole.REVIEW));
    stepUp(reviewer);
    mockMvc
        .perform(
            jsonPost(
                "/api/ops/office-registrations/" + id + "/evidence/download-url",
                "{\"evidenceType\":\"BROKERAGE_LICENSE\"}",
                reviewer))
        .andExpect(status().isOk())
        .andExpect(
            jsonPath("$.downloadUrl")
                .value(containsString("response-content-disposition=attachment")));
  }

  @Test
  void 종류와_번호의_수가_다르면_조각을_읽기_전에_막는다() throws Exception {
    saveEmailUser("pairs@example.com", "010-5555-6666");
    Cookie session = login("pairs@example.com", PASSWORD);
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(jsonPost("/api/office-registrations", REGISTRATION, session))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("registrationId")
            .longValue();

    assertError(
            mockMvc.perform(
                multipart("/api/office-registrations/{id}/evidence", id)
                    .param("evidenceType", "BROKERAGE_LICENSE")
                    .param("uploadId", "1", "2")
                    .cookie(session)
                    .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                    .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE)),
            ErrorCode.INVALID_REQUEST)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("file"));
  }
}
