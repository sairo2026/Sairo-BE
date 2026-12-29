package com.sairo.be.domain.contract.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;

@IntegrationTest
class ContractChecklistDisabledIntegrationTest extends ContractIntegrationTestBase {

  private static final String SETTING = "/api/offices/current/contract-checklist";

  @Test
  void 스위치가_꺼져_있으면_조회는_꺼짐을_알리고_바꾸기는_막는다() throws Exception {
    long contractId = createJeonse(property, today().plusDays(10), today().plusYears(2));
    String url = "/api/contracts/" + contractId + "/checklist";
    mockMvc
        .perform(authedGet(SETTING, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.items.length()").value(3));
    mockMvc
        .perform(authedGet(url, ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.editable").value(false))
        .andExpect(jsonPath("$.items.length()").value(0));
    assertError(
        mockMvc.perform(jsonPutAs(SETTING, "{\"activeKinds\":[\"MOVE_OUT\"]}", ownerCookie, null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(jsonPutAs(url + "/MOVE_OUT", "{\"status\":\"DONE\"}", ownerCookie, 1L)),
        ErrorCode.FEATURE_NOT_OPEN);
  }
}
