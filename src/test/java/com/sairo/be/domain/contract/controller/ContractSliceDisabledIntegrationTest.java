package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ContractSliceDisabledIntegrationTest extends ContractIntegrationTestBase {

  @Test
  void 설정을_켜지_않으면_이어_읽기는_없는_주소로_답하고_기존_목록은_그대로_읽는다() throws Exception {
    assertError(
        mockMvc.perform(jsonPostAs("/api/contracts/slice", "{\"criteria\":{}}", ownerCookie)),
        ErrorCode.RESOURCE_NOT_FOUND);
    mockMvc.perform(authedGet("/api/contracts", ownerCookie)).andExpect(status().isOk());
  }
}
