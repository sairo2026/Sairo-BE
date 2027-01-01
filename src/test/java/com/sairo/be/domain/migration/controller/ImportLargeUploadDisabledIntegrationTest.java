package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.import.large-upload-enabled=false")
class ImportLargeUploadDisabledIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void 큰_파일_올리기만_꺼져_있으면_묶음은_되고_조각_올리기는_시작되지_않는다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    mockMvc
        .perform(authedGet("/api/import-batches", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.sessions").value(true))
        .andExpect(jsonPath("$.largeUpload").isEmpty());
    mockMvc
        .perform(jsonPostAs("/api/import-sessions", "{}", cookie))
        .andExpect(status().isCreated());

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/import-uploads",
                "{\"fileName\":\"고객.csv\",\"size\":10,\"sha256\":\""
                    + "0".repeat(64)
                    + "\",\"targetType\":\"CUSTOMER\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);

    assertThat(count("import_upload")).isZero();
  }
}
