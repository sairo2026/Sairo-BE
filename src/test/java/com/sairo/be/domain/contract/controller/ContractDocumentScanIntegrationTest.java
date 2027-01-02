package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.port.stub.StubAttachmentScanner;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.document-part-upload-enabled=true",
      "sairo.uploaded-file-scan-enabled=true"
    })
class ContractDocumentScanIntegrationTest extends ContractIntegrationTestBase {

  private long contractId;

  @BeforeEach
  void createContract() throws Exception {
    contractId = createJeonse(property, today().minusDays(5), today().plusDays(60));
  }

  private static byte[] pdf(String text) {
    return ("%PDF-1.4 " + text).getBytes(StandardCharsets.ISO_8859_1);
  }

  private ResultActions submit(byte[] file, Long uploadId) throws Exception {
    MockMultipartHttpServletRequestBuilder builder =
        multipart("/api/contracts/" + contractId + "/documents");
    if (file != null) {
      builder.file(new MockMultipartFile("file", "a.pdf", "application/pdf", file));
    } else {
      builder.param("uploadId", String.valueOf(uploadId));
    }
    long revision =
        getJson("/api/contracts/" + contractId, ownerCookie).get("currentRevisionId").longValue();
    builder
        .param("contractRevisionId", String.valueOf(revision))
        .param("documentType", "SALES_CONTRACT")
        .param("writtenDate", today().toString())
        .param("deliveredDate", today().toString())
        .param("piiReviewed", "true")
        .cookie(ownerCookie)
        .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE);
    return mockMvc.perform(builder);
  }

  private long sendParts(byte[] content) throws Exception {
    String url = "/api/contracts/" + contractId + "/document-uploads";
    long id =
        AuthFlowSupport.json(
                mockMvc
                    .perform(
                        jsonPostAs(
                            url,
                            "{\"fileName\":\"a.pdf\",\"size\":"
                                + content.length
                                + ",\"sha256\":\""
                                + HmacSupport.sha256Hex(content)
                                + "\"}",
                            ownerCookie))
                    .andExpect(status().isCreated())
                    .andReturn())
            .get("uploadId")
            .longValue();
    mockMvc
        .perform(
            put(url + "/" + id + "/parts/0")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(content)
                .cookie(ownerCookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isNoContent());
    return id;
  }

  private void assertRejected(ResultActions result) throws Exception {
    assertError(result, ErrorCode.INVALID_REQUEST)
        .andExpect(jsonPath("$.fieldErrors[0].field").value("file"))
        .andExpect(jsonPath("$.fieldErrors[0].code").value("INVALID_VALUE"));
  }

  private void assertUnavailable(ResultActions result) throws Exception {
    assertError(result, ErrorCode.SERVICE_UNAVAILABLE)
        .andExpect(jsonPath("$.retryAfterSeconds").value(30));
  }

  private void assertNothingSaved() {
    assertThat(longValue("SELECT count(*) FROM contract_document")).isZero();
    assertThat(longValue("SELECT count(*) FROM deletion_pending_object")).isZero();
  }

  @Test
  void 작은_파일도_나눠_올린_파일도_악성이면_저장하지_않는다() throws Exception {
    jdbcTemplate.update("DELETE FROM deletion_pending_object");
    byte[] infected = pdf(StubAttachmentScanner.REJECT_MARKER);

    assertRejected(submit(infected, null));
    assertRejected(submit(null, sendParts(infected)));

    assertNothingSaved();
    submit(pdf("clean"), null).andExpect(status().isCreated());
  }

  @Test
  void 검사기가_멈추면_저장하지_않고_다시_시도하게_하며_보낸_조각은_남긴다() throws Exception {
    jdbcTemplate.update("DELETE FROM deletion_pending_object");
    byte[] unknown = pdf(StubAttachmentScanner.UNAVAILABLE_MARKER);

    assertUnavailable(submit(unknown, null));
    long uploadId = sendParts(unknown);
    assertUnavailable(submit(null, uploadId));

    assertNothingSaved();
    assertThat(longValue("SELECT count(*) FROM import_upload_part WHERE upload_id = ?", uploadId))
        .isEqualTo(1);
    submit(null, sendParts(pdf("clean"))).andExpect(status().isCreated());
  }
}
