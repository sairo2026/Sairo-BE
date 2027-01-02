package com.sairo.be.domain.billing.controller;

import static com.sairo.be.support.AuthFlowSupport.json;
import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.LaunchPaidPromotionPolicyService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

@IntegrationTest
@TestPropertySource(
    properties = {
      "sairo.billing.launch-paid-promotion-statement-version=V2",
      "sairo.billing.refund-subscription-end-enabled=true"
    })
class LaunchPolicyV2IntegrationTest extends OpsConsoleTestBase {
  private static final String ENDPOINT = "/api/ops/launch-paid-promotion-policies";

  @Test
  void refusesUnsupportedSchedulesBeforeWritingAndChecksAgainOnApproval() throws Exception {
    var proposer = sessionOf(operator("Proposer", OperatorRole.OPS, OperatorRole.BILLING));
    var approver = sessionOf(operator("Approver", OperatorRole.BILLING));
    stepUp(proposer);
    stepUp(approver);
    Instant start = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String offer =
        """
        {"programCode":"%s","action":"SCHEDULE","effectiveAt":"%s","applicationStartsAt":"%s",
         "applicationEndsAt":"%s","firstPaymentDiscountPercent":50,"freeMonthsAfterFirstPayment":1,
         "eligiblePlanCodes":["PERSONAL","PRO","BUSINESS"],"capacity":null,
         "firstPaymentDeadlineAt":null,"excludeSpecialTargets":true,"publicVisible":true,
         "publicTitle":"신규 혜택","publicDescription":"첫 달 반값","internalDescription":"격리 시험",
         "evidenceReference":"SCHEDULE-V2"}
        """
            .formatted(
                LaunchPaidPromotionPolicyService.DEFAULT_PROGRAM,
                start,
                start,
                start.plus(31, ChronoUnit.DAYS));
    String count =
        "SELECT count(*) FROM billing_launch_paid_promotion_policy_revision WHERE"
            + " evidence_reference = 'SCHEDULE-V2'";
    for (int months : new int[] {0, 2, 12}) {
      assertError(
          post(ENDPOINT, offer.replace("Payment\":1,", "Payment\":" + months + ","), proposer),
          ErrorCode.UNSUPPORTED_PROMOTION_FREE_MONTHS);
    }
    assertThat(jdbcTemplate.queryForObject(count, Long.class)).isZero();
    long id =
        json(post(ENDPOINT, offer, proposer).andExpect(status().isCreated()).andReturn())
            .get("id")
            .asLong();
    assertError(
        post(
            ENDPOINT + "/" + id + "/approve",
            offer.replace("Payment\":1,", "Payment\":2,"),
            approver),
        ErrorCode.UNSUPPORTED_PROMOTION_FREE_MONTHS);
    assertThat(jdbcTemplate.queryForObject(count, Long.class)).isOne();
  }
}
