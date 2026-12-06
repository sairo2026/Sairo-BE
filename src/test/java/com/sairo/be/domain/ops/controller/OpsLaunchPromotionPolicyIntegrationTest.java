package com.sairo.be.domain.ops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.billing.service.LaunchPromotionPolicyService;
import com.sairo.be.global.security.OperatorRole;
import com.sairo.be.global.support.TimeRules;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.OpsConsoleTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;

@IntegrationTest
class OpsLaunchPromotionPolicyIntegrationTest extends OpsConsoleTestBase {

  private static final String ROOT = "/api/ops/launch-promotion-policies";

  @Autowired private LaunchPromotionPolicyService policies;

  @Test
  void draftCannotChangeEligibilityAndIndependentApprovalMakesRevisionEffective() throws Exception {
    var proposer = operator("Policy proposer", OperatorRole.OPS, OperatorRole.BILLING);
    var approver = operator("Policy approver", OperatorRole.BILLING);
    Cookie proposerSession = sessionOf(proposer);
    Cookie approverSession = sessionOf(approver);
    stepUp(proposerSession);
    stepUp(approverSession);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String body = request(effective, "2027-04-30", "POLICY-EXTENSION-1");

    String response =
        post(ROOT, body, proposerSession)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.status").value("PROPOSED"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    long id = Long.parseLong(response.replaceAll("(?s).*\"id\":(\\d+).*", "$1"));
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE approved_at IS NOT NULL"))
        .isEqualTo(1);
    assertThat(policies.effectiveAt(effective.plusSeconds(1)).orElseThrow().joinedThrough())
        .hasToString("2027-03-31");
    mockMvc
        .perform(get(ROOT + "/" + id).cookie(proposerSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("PROPOSED"));
    mockMvc
        .perform(get(ROOT).cookie(approverSession))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.revisions[0].id").value(id))
        .andExpect(jsonPath("$.revisions[0].status").value("PROPOSED"));
    post(ROOT + "/" + id + "/approve", body, proposerSession).andExpect(status().isForbidden());
    post(
            ROOT + "/" + id + "/approve",
            request(effective, "2027-05-31", "POLICY-EXTENSION-1"),
            approverSession)
        .andExpect(status().isConflict());
    post(ROOT + "/" + id + "/approve", body, approverSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE approved_at IS NOT NULL"))
        .isEqualTo(2);
    assertThat(policies.effectiveAt(effective.plusSeconds(1)).orElseThrow().joinedThrough())
        .hasToString("2027-04-30");
    assertThat(auditCount("LAUNCH_PROMOTION_POLICY_APPROVED")).isEqualTo(1);
    assertThatThrownBy(
            () ->
                jdbcTemplate.update(
                    "UPDATE billing_launch_promotion_policy_revision SET free_months = 4 WHERE id = ?",
                    id))
        .isInstanceOf(DataAccessException.class);
  }

  @Test
  void approvalIsInvalidatedWhenTheProposerIsNoLongerActive() throws Exception {
    var proposer = operator("Retired policy proposer", OperatorRole.OPS);
    var approver = operator("Policy approver after retirement", OperatorRole.BILLING);
    Cookie proposerSession = sessionOf(proposer);
    Cookie approverSession = sessionOf(approver);
    stepUp(proposerSession);
    stepUp(approverSession);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    String body = request(effective, "2027-04-30", "POLICY-EXTENSION-3");
    String response =
        post(ROOT, body, proposerSession)
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    long id = Long.parseLong(response.replaceAll("(?s).*\"id\":(\\d+).*", "$1"));
    jdbcTemplate.update(
        "UPDATE operator_account SET status = 'DISABLED' WHERE id = ?", proposer.id());

    post(ROOT + "/" + id + "/approve", body, approverSession).andExpect(status().isConflict());
    assertThat(
            count(
                "SELECT count(*) FROM billing_launch_promotion_policy_revision WHERE approved_at IS NOT NULL"))
        .isEqualTo(1);
  }

  @Test
  void proposalRequiresStepUpAndBillingCannotPropose() throws Exception {
    var billing = operator("Billing reviewer", OperatorRole.BILLING);
    var ops = operator("Operations proposer", OperatorRole.OPS);
    Cookie billingSession = sessionOf(billing);
    Cookie opsSession = sessionOf(ops);
    Instant effective = Instant.now().plus(7, ChronoUnit.DAYS);
    String body = request(effective, "2027-04-30", "POLICY-EXTENSION-2");

    post(ROOT, body, billingSession).andExpect(status().isForbidden());
    post(ROOT, body, opsSession).andExpect(status().isUnauthorized());
    assertThat(count("SELECT count(*) FROM billing_launch_promotion_policy_revision")).isEqualTo(1);
  }

  @Test
  void newCampaignCanStartAfterThePriorEnrollmentWindowEnds() throws Exception {
    var proposer = operator("New campaign proposer", OperatorRole.OPS);
    var reviewer = operator("New campaign reviewer", OperatorRole.BILLING);
    Cookie proposerSession = sessionOf(proposer);
    Cookie reviewerSession = sessionOf(reviewer);
    stepUp(proposerSession);
    stepUp(reviewerSession);

    Instant firstAfterWindow = Instant.parse("2027-03-31T15:00:00Z");
    Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    Instant effective = tomorrow.isAfter(firstAfterWindow) ? tomorrow : firstAfterWindow;
    var joinStart = TimeRules.displayDate(effective);
    String body =
        """
        {"action":"SCHEDULE","effectiveAt":"%s","joinedFrom":"%s","joinedThrough":"%s",
         "freeCalendarMonths":7,"evidenceReference":"NEW-CAMPAIGN"}
        """
            .formatted(effective, joinStart, joinStart.plusMonths(1));
    String response =
        post(ROOT, body, proposerSession)
            .andExpect(status().isCreated())
            .andReturn()
            .getResponse()
            .getContentAsString();
    long id = Long.parseLong(response.replaceAll("(?s).*\"id\":(\\d+).*", "$1"));
    post(ROOT + "/" + id + "/approve", body, reviewerSession)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.status").value("APPROVED"));

    assertThat(policies.effectiveAt(effective.plusSeconds(1)).orElseThrow().freeMonths())
        .isEqualTo(7);
  }

  private static String request(Instant effective, String through, String evidence) {
    return "{\"action\":\"EXTEND\",\"effectiveAt\":\""
        + effective
        + "\","
        + "\"joinedFrom\":\"2026-12-07\",\"joinedThrough\":\""
        + through
        + "\","
        + "\"freeCalendarMonths\":3,\"evidenceReference\":\""
        + evidence
        + "\"}";
  }
}
