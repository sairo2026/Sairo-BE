package com.sairo.be.domain.migration.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.RequestBuilder;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.migration.new-fields-enabled=false",
      "sairo.migration.sessions-enabled=true",
      "sairo.import.large-upload-enabled=true"
    })
class TemplateImportSwitchesOnIntegrationTest extends TemplateImportChecks {

  private static final String UPLOADS = "/api/import-uploads";

  private JsonNode answer(RequestBuilder request, int expected) throws Exception {
    return AuthFlowSupport.json(
        mockMvc.perform(request).andExpect(status().is(expected)).andReturn());
  }

  private long session(Cookie cookie) throws Exception {
    return answer(jsonPostAs("/api/import-sessions", "{\"name\":\"합성 묶음\"}", cookie), 201)
        .get("sessionId")
        .longValue();
  }

  private void execute(Cookie cookie, long session, long... batches) throws Exception {
    mockMvc
        .perform(
            jsonPostAs(
                "/api/import-sessions/" + session + "/execute", sessionFiles(batches), cookie))
        .andExpect(status().isOk());
  }

  @Test
  void 같은_파일을_고객과_매물로_한_묶음에_넣어도_결과가_같다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    long session = session(cookie);
    List<Long> batches = new ArrayList<>();
    for (String type : List.of("CUSTOMER", "PROPERTY")) {
      batches.add(
          answer(
                  multipart("/api/import-batches")
                      .file(
                          new MockMultipartFile(
                              "file", "간편.xlsx", "application/octet-stream", typedWorkbook()))
                      .param("targetType", type)
                      .param("sessionId", String.valueOf(session))
                      .cookie(cookie)
                      .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                      .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE),
                  200)
              .get("batchId")
              .longValue());
    }
    mapByHeaders(cookie, batches.get(0), 6);
    mapByHeaders(cookie, batches.get(1), 16);
    execute(cookie, session, batches.get(0), batches.get(1));
    assertCounts(cookie, batches.get(0), 3, 0, 0);
    assertCounts(cookie, batches.get(1), 3, 0, 0);
    assertExampleProperties(cookie);
  }

  private JsonNode sent(Cookie cookie, String type, byte[] book) throws Exception {
    JsonNode started =
        answer(
            jsonPostAs(
                UPLOADS,
                "{\"fileName\":\"간편.xlsx\",\"size\":"
                    + book.length
                    + ",\"sha256\":\""
                    + HmacSupport.sha256Hex(book)
                    + "\",\"targetType\":\""
                    + type
                    + "\"}",
                cookie),
            201);
    String upload = UPLOADS + "/" + started.get("uploadId").longValue();
    mockMvc
        .perform(
            put(upload + "/parts/0")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(book)
                .cookie(cookie)
                .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
        .andExpect(status().isNoContent());
    mockMvc.perform(jsonPostAs(upload + "/complete", "", cookie)).andExpect(status().isOk());
    return started;
  }

  @ParameterizedTest
  @CsvSource({
    "고객6,",
    "고객6,Never",
    "고객6,Always",
    "고객7,",
    "고객7,Never",
    "고객7,Always",
    "매물16,",
    "매물16,Never",
    "매물16,Always"
  })
  void 나눈_양식은_큰_파일로_올려도_시트를_묻지_않고_그대로_들어간다(String form, Zip64Mode inline) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    JsonNode started = sent(cookie, type(form), oneSheetForm(form, inline));
    JsonNode done =
        answer(authedGet(UPLOADS + "/" + started.get("uploadId").longValue(), cookie), 200);
    assertThat(done.get("status").asString()).isEqualTo("COMPLETED");
    assertThat(done.get("failureCode").isNull()).isTrue();
    long batch = onlyBatch();
    mapByHeaders(cookie, batch, columns(form));
    execute(cookie, started.get("sessionId").longValue(), batch);
    assertFormSaved(cookie, batch, form);
  }

  private JsonNode sentLarge(Cookie cookie, String type, String sheet) throws Exception {
    JsonNode started = sent(cookie, type, typedWorkbook());
    String upload = UPLOADS + "/" + started.get("uploadId").longValue();
    JsonNode waiting = answer(authedGet(upload, cookie), 200);
    assertThat(waiting.get("failureCode").asString()).isEqualTo("SHEET_REQUIRED");
    assertThat(waiting.get("sheetNames").toString()).isEqualTo("[\"고객\",\"매물\"]");

    mockMvc
        .perform(jsonPostAs(upload + "/complete", "{\"sheetName\":\"" + sheet + "\"}", cookie))
        .andExpect(status().isOk());
    assertThat(answer(authedGet(upload, cookie), 200).get("status").asString())
        .isEqualTo("COMPLETED");
    return started;
  }

  private long onlyBatch() {
    Long batch = jdbcTemplate.queryForObject("SELECT id FROM import_batch", Long.class);
    return batch == null ? -1 : batch;
  }

  @Test
  void 큰_파일로_올리면_시트를_고르게_한_뒤_결과가_같다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    JsonNode started = sentLarge(cookie, "PROPERTY", "매물");
    long batch = onlyBatch();
    mapByHeaders(cookie, batch, 16);
    execute(cookie, started.get("sessionId").longValue(), batch);
    assertCounts(cookie, batch, 3, 0, 0);
    assertExampleProperties(cookie);
  }

  @ParameterizedTest
  @CsvSource({"CUSTOMER,매물", "PROPERTY,고객"})
  void 큰_파일에서_종류와_다른_시트를_골라도_실행_전에_멈춘다(String type, String sheet) throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    JsonNode started = sentLarge(cookie, type, sheet);
    long batch = onlyBatch();
    assertWrongSheetStops(cookie, batch);
    long session = started.get("sessionId").longValue();
    assertThat(
            mockMvc
                .perform(
                    jsonPostAs(
                        "/api/import-sessions/" + session + "/execute",
                        sessionFiles(batch),
                        cookie))
                .andReturn()
                .getResponse()
                .getStatus())
        .isBetween(400, 499);
    assertThat(count("customer")).isZero();
    assertThat(count("property")).isZero();
  }
}
