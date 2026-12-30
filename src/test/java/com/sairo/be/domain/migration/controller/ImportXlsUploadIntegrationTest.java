package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static com.sairo.be.support.SpreadsheetFixtures.row;
import static com.sairo.be.support.SpreadsheetFixtures.sheets;
import static com.sairo.be.support.SpreadsheetFixtures.xls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.parser.SpreadsheetParser;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.support.HmacSupport;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
@TestPropertySource(properties = "sairo.import.xls-chunks-enabled=true")
class ImportXlsUploadIntegrationTest extends ImportIntegrationTestBase {
  private static final String UPLOADS = "/api/import-uploads";

  private ResultActions create(Cookie cookie, String digest, long size) throws Exception {
    return mockMvc.perform(
        jsonPostAs(
            UPLOADS,
            """
            {"fileName":"고객.XLS","targetType":"CUSTOMER","size":%d,"sha256":"%s"}
            """
                .formatted(size, digest),
            cookie));
  }

  @Test
  void 기존_크기_검사와_권한을_유지하고_조각_경로에서_행을_한번만_만든다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    byte[] file = xls(sheets("고객", List.of(row("고객명", "연락처"), row("가상 고객", "0010"))));
    String digest = HmacSupport.sha256Hex(file);
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(jsonPath("$.largeUpload.extensions", hasItem("xls")))
        .andExpect(jsonPath("$.largeUpload.xlsMaxBytes").value((int) SpreadsheetParser.MAX_BYTES));
    assertError(create(cookie, digest, SpreadsheetParser.MAX_BYTES + 1), ErrorCode.FILE_TOO_LARGE);
    var created =
        AuthFlowSupport.json(
            create(cookie, digest, file.length).andExpect(status().isCreated()).andReturn());
    long id = created.get("uploadId").longValue();
    String path = UPLOADS + "/" + id;
    for (int i = 0; i < 2; i++) {
      mockMvc
          .perform(
              put(path + "/parts/0")
                  .contentType(MediaType.APPLICATION_OCTET_STREAM)
                  .content(file)
                  .cookie(cookie)
                  .cookie(new Cookie("XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
                  .header("X-XSRF-TOKEN", AuthFlowSupport.CSRF_VALUE))
          .andExpect(status().isNoContent());
    }
    mockMvc.perform(jsonPostAs(path + "/complete", "", cookie)).andExpect(status().isOk());
    mockMvc
        .perform(authedGet(path, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.createdFiles").value(1))
        .andExpect(jsonPath("$.createdRows").value(1));
    assertThat(count("import_upload_part")).isZero();
  }
}
