package com.sairo.be.domain.migration.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.AuthFlowSupport;
import com.sairo.be.support.ImportIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.import.large-upload-max-bytes=31457280",
      "sairo.import.xls-chunks-enabled=true"
    })
class ImportLargeUploadLimitIntegrationTest extends ImportIntegrationTestBase {

  private ResultActions declare(Cookie cookie, String fileName, long size) throws Exception {
    String body = "{\"fileName\":\"%s\",\"size\":%d,\"sha256\":\"%s\",\"targetType\":\"CUSTOMER\"}";
    return mockMvc.perform(
        jsonPostAs("/api/import-uploads", body.formatted(fileName, size, "0".repeat(64)), cookie));
  }

  @Test
  void 이력이_알린_한도까지만_받고_한_바이트라도_넘으면_거절한다() throws Exception {
    Cookie reader = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    JsonNode told =
        AuthFlowSupport.json(
                mockMvc
                    .perform(authedGet("/api/import-batches", reader))
                    .andExpect(status().isOk())
                    .andReturn())
            .get("largeUpload");
    assertThat(told.get("maxBytes").asLong()).isEqualTo(31_457_280);
    assertThat(told.get("xlsMaxBytes").asLong()).isEqualTo(20L * 1024 * 1024);

    for (Map.Entry<String, String> each :
        Map.of("고객.csv", "maxBytes", "고객.xlsx", "maxBytes", "고객.xls", "xlsMaxBytes").entrySet()) {
      Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
      long limit = told.get(each.getValue()).asLong();
      assertError(declare(cookie, each.getKey(), limit + 1), ErrorCode.FILE_TOO_LARGE);
      declare(cookie, each.getKey(), limit).andExpect(status().isCreated());
    }
  }
}
