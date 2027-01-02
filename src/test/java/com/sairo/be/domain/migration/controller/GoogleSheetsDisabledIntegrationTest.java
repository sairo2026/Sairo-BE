package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.migration.service.GoogleSheetsPolicy;
import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;

@IntegrationTest
class GoogleSheetsDisabledIntegrationTest extends ImportIntegrationTestBase {

  @Test
  void 꺼져_있으면_목록에_필드가_없고_요청은_404다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    for (String url : new String[] {"/api/import-batches", "/api/import-batches?page=0&size=25"}) {
      mockMvc
          .perform(authedGet(url, cookie))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.googleSheets").doesNotHaveJsonPath());
    }
    assertError(
        mockMvc.perform(
            jsonPostAs(
                "/api/import-batches/google-sheets",
                "{\"fileId\":\"synthetic-file-0001\",\"accessToken\":"
                    + "\"synthetic.token-for_test-0001\",\"targetType\":\"CUSTOMER\"}",
                cookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(count("import_batch")).isZero();
  }

  @Test
  void 설정이_하나라도_비면_켜지지_않는다() {
    assertThat(new GoogleSheetsPolicy(true, "client", "key", "", "", "").describe()).isNull();
    assertThat(new GoogleSheetsPolicy(true, "client", " ", "1", "", "").describe()).isNull();
    assertThat(new GoogleSheetsPolicy(true, "", "key", "1", "", "").describe()).isNull();
    assertThat(new GoogleSheetsPolicy(false, "client", "key", "1", "", "").describe()).isNull();
    assertThat(new GoogleSheetsPolicy(true, "client", "key", "1", "", "").describe()).isNotNull();
  }
}
