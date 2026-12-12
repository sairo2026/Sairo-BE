package com.sairo.be.domain.legal.controller;

import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.support.CustomerIntegrationTestBase;
import com.sairo.be.support.IntegrationTest;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@IntegrationTest
class OfficeSubprocessingRestrictionPolicyUndecidedIntegrationTest
    extends CustomerIntegrationTestBase {

  @DynamicPropertySource
  static void restrictionPolicy(DynamicPropertyRegistry registry) {
    LocalDate today = LocalDate.now();
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> true);
    registry.add("sairo.privacy.subprocessing-consent.post-grace-policy", () -> "UNDECIDED");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.minusDays(10).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.minusDays(1).toString());
  }

  @Test
  void 제한_정책이_정해지지_않았으면_동의가_없어도_어떤_쓰기도_제한하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers",
                customerBody("미정 시험", "010-7777-0006", owner.membership().getId(), ""),
                cookieOf(owner)))
        .andExpect(status().isCreated());
  }
}
