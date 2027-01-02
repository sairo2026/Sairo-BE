package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.FakeGoogle;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class GoogleSheetsIncompleteIntegrationTest extends ImportIntegrationTestBase {

  private static final FakeGoogle GOOGLE = new FakeGoogle();

  @DynamicPropertySource
  static void leaveAppIdEmpty(DynamicPropertyRegistry registry) {
    registry.add("sairo.google-sheets.enabled", () -> true);
    registry.add("sairo.google-sheets.client-id", () -> "client");
    registry.add("sairo.google-sheets.picker-api-key", () -> "picker");
    registry.add("sairo.google-sheets.api-base-url", GOOGLE::url);
    registry.add("sairo.google-sheets.oauth-base-url", GOOGLE::url);
  }

  @AfterAll
  static void closeGoogle() {
    GOOGLE.close();
  }

  @Test
  void 켰어도_설정이_덜_되면_목록과_파일_올리기는_그대로이고_시트_요청만_404다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));

    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/import-batches/google-sheets",
                "{\"fileId\":\"synthetic-file-0001\",\"accessToken\":"
                    + "\"synthetic.token-for_test-0001\",\"targetType\":\"CUSTOMER\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(GOOGLE.calls()).isEmpty();
    long uploaded = uploadCustomers(cookie, "C-1,가람,010-1111-2222,,");
    for (String url : new String[] {"/api/import-batches", "/api/import-batches?page=0&size=25"}) {
      mockMvc
          .perform(authedGet(url, cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.items[0].batchId").value(uploaded))
          .andExpect(jsonPath("$.googleSheets").doesNotHaveJsonPath());
    }
  }
}
