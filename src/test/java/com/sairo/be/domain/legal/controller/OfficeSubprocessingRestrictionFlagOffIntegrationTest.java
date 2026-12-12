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
class OfficeSubprocessingRestrictionFlagOffIntegrationTest extends CustomerIntegrationTestBase {

  @DynamicPropertySource
  static void restrictionPolicy(DynamicPropertyRegistry registry) {
    LocalDate today = LocalDate.now();
    registry.add("sairo.privacy.subprocessing-consent.enabled", () -> false);
    registry.add(
        "sairo.privacy.subprocessing-consent.post-grace-policy",
        () -> "RESTRICT_NEW_CUSTOMER_DATA_WRITES");
    registry.add(
        "sairo.privacy.subprocessing-consent.effective-on", () -> today.minusDays(10).toString());
    registry.add(
        "sairo.privacy.subprocessing-consent.grace-ends-on", () -> today.minusDays(1).toString());
  }

  @Test
  void 재위탁_동의_기능이_꺼져_있으면_정책과_날짜가_있어도_어떤_쓰기도_제한하지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    mockMvc
        .perform(
            jsonPostAs(
                "/api/customers",
                customerBody("꺼짐 시험", "010-7777-0005", owner.membership().getId(), ""),
                cookieOf(owner)))
        .andExpect(status().isCreated());
  }
}
