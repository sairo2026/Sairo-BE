package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ContractNoticeTimingDisabledIntegrationTest extends ContractIntegrationTestBase {

  private static final String BASE = "/api/offices/current/contract-notice-timings";

  @Test
  void 스위치가_꺼져_있으면_조회만_되고_기존_만기_설정은_그대로_동작한다() throws Exception {
    mockMvc
        .perform(authedGet(BASE, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.items[0].active").value(true))
        .andExpect(jsonPath("$.items[1].active").value(false));
    assertError(
        mockMvc.perform(jsonPutAs(BASE + "/BALANCE", "{\"leadDays\":[5]}", ownerCookie, null)),
        ErrorCode.FEATURE_NOT_OPEN);
    mockMvc
        .perform(
            jsonPutAs(
                "/api/offices/current/expiry-notice-policy",
                "{\"leadDays\":[60]}",
                ownerCookie,
                null))
        .andExpect(status().isOk());
    mockMvc
        .perform(authedGet(BASE, ownerCookie))
        .andExpect(jsonPath("$.items[0].leadDays").value(contains(60)));
    assertThat(longValue("SELECT count(*) FROM contract_notice_timing")).isZero();
  }
}
