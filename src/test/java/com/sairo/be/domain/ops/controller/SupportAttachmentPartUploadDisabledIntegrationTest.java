package com.sairo.be.domain.ops.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import com.sairo.be.support.fixture.TestData;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(properties = "sairo.document-part-upload-enabled=true")
class SupportAttachmentPartUploadDisabledIntegrationTest extends OpsConsoleTestBase {

  private static <T extends AbstractMockHttpServletRequestBuilder<T>> T signed(
      T request, Cookie cookie) {
    return request
        .cookie(cookie, new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
  }

  @Test
  void 서류_나눠_올리기만_켜져_있으면_문의_첨부는_404이고_한_번에_올리는_방식은_그대로다() throws Exception {
    TestData.Staff writer = staff(OfficeMembershipRole.OWNER);
    long inquiryId = insertInquiry(writer.office().getId(), writer.user().getId());
    Map<String, Cookie> bases =
        Map.of(
            "/api/support-inquiries/",
            memberSession(writer),
            "/api/ops/support-inquiries/",
            sessionOf(operator("김지원", OperatorRole.SUPPORT)));
    byte[] content = "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1);
    for (var target : bases.entrySet()) {
      String url = target.getKey() + inquiryId + "/attachment-uploads";
      Cookie cookie = target.getValue();
      mockMvc
          .perform(get(target.getKey() + inquiryId).cookie(cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.attachmentUpload.enabled").value(false))
          .andExpect(jsonPath("$.attachmentUpload.maxBytes").value(4000000))
          .andExpect(
              jsonPath(
                  "$.attachmentUpload.extensions", Matchers.contains("jpeg", "jpg", "pdf", "png")));
      assertError(
          post(
              url,
              "{\"fileName\":\"a.pdf\",\"size\":8,\"sha256\":\"" + "a".repeat(64) + "\"}",
              cookie),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertError(
          mockMvc.perform(
              signed(
                  put(url + "/1/parts/0")
                      .contentType(MediaType.APPLICATION_OCTET_STREAM)
                      .content(content),
                  cookie)),
          ErrorCode.RESOURCE_NOT_FOUND);
      assertError(mockMvc.perform(get(url + "/1").cookie(cookie)), ErrorCode.RESOURCE_NOT_FOUND);
      String attachments = target.getKey() + inquiryId + "/attachments";
      assertError(
              mockMvc.perform(
                  signed(
                      multipart(attachments).param("uploadId", "1").param("fileName", "a.pdf"),
                      cookie)),
              ErrorCode.INVALID_REQUEST)
          .andExpect(jsonPath("$.fieldErrors[0].field").value("uploadId"))
          .andExpect(jsonPath("$.fieldErrors[0].code").value("NOT_ALLOWED"));
      mockMvc
          .perform(
              signed(
                  multipart(attachments)
                      .file(new MockMultipartFile("file", "a.pdf", "application/pdf", content)),
                  cookie))
          .andExpect(status().isCreated());
    }
    assertThat(count("SELECT count(*) FROM support_inquiry_attachment")).isEqualTo(2);
  }
}
