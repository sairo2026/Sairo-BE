package com.sairo.be.domain.visit.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.VisitRequestIntegrationTestBase;
import org.junit.jupiter.api.Test;

@IntegrationTest
class CobrokerageDisabledIntegrationTest extends VisitRequestIntegrationTestBase {

  @Test
  void 스위치가_꺼져_있으면_제안을_만들_수_없고_목록은_빈_상태다() throws Exception {
    RequestFixture f = requestFixture();
    String url =
        "/api/properties/"
            + f.propertyId()
            + "/access-approvals/"
            + f.approvalId()
            + "/cobrokerage-offers";

    assertError(
        mockMvc.perform(jsonPostAs(url, "{\"granteeOfficeId\":1,\"shareItems\":[]}", f.cookie())),
        ErrorCode.FEATURE_NOT_OPEN);
    for (String list : new String[] {url, "/api/cobrokerage-offers/received"}) {
      mockMvc
          .perform(authedGet(list, f.cookie()))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.enabled").value(false))
          .andExpect(jsonPath("$.items").isEmpty())
          .andExpect(jsonPath("$.hasNext").value(false));
    }
  }
}
