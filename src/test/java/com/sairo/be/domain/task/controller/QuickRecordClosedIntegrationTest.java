package com.sairo.be.domain.task.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(properties = "sairo.quick-record.enabled=false")
class QuickRecordClosedIntegrationTest extends CustomerIntegrationTestBase {

  @Test
  void 빠른_저장이_닫혀_있으면_아무것도_저장하지_않고_조회는_빈_목록이다() throws Exception {
    Cookie cookie = cookieOf(newStaff(OfficeMembershipRole.OWNER));
    String url = "/api/quick-records";
    assertError(
        mockMvc.perform(
            jsonPutAs(
                url + "/customer-defaults",
                "{\"dataSource\":\"전화 문의\",\"processingBasis\":\"CONTRACT_PERFORMANCE\","
                    + "\"dataPurpose\":\"매물 상담\",\"retentionMonths\":12}",
                cookie,
                null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(jsonPostAs(url + "/customers", "{\"name\":\"빠른 고객\"}", cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(
            jsonPostAs(
                url + "/properties",
                "{\"name\":\"현장 매물\",\"categoryId\":" + categoryIdOf("APARTMENT") + "}",
                cookie)),
        ErrorCode.FEATURE_NOT_OPEN);
    for (String table :
        new String[] {"office_customer_intake_default", "quick_record", "customer", "property"}) {
      assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM " + table, Long.class))
          .as(table)
          .isZero();
    }
    mockMvc
        .perform(authedGet(url, cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.items").isEmpty());
    mockMvc
        .perform(authedGet("/api/work/features", cookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.quickRecords").value(false))
        .andExpect(jsonPath("$.unclassifiedProperty").value(false));
  }
}
