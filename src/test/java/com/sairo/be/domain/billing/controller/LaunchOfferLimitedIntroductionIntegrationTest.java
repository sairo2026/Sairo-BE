package com.sairo.be.domain.billing.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.support.AuthIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class LaunchOfferLimitedIntroductionIntegrationTest extends AuthIntegrationTestBase {

  @DynamicPropertySource
  static void limitedIntroduction(DynamicPropertyRegistry properties) {
    properties.add("sairo.billing.launch-offer-published", () -> true);
    properties.add("sairo.billing.launch-paid-promotion-enabled", () -> false);
    properties.add("sairo.billing.launch-paid-promotion-test-office-ids", () -> "5,6");
  }

  @Test
  void 전체_개방_전_시험_사무소가_있으면_공개_응답은_승인된_사무소_한정_초기_도입으로_알리고_구매는_열지_않는다() throws Exception {
    mockMvc
        .perform(get("/api/public/launch-offer"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.published").value(true))
        .andExpect(jsonPath("$.limitedIntroduction.active").value(true))
        .andExpect(jsonPath("$.limitedIntroduction.mode").value("APPROVED_OFFICES_ONLY"))
        .andExpect(jsonPath("$.purchaseEnabled").value(false));
  }
}
