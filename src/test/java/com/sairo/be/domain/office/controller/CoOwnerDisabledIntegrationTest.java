package com.sairo.be.domain.office.controller;

import static com.sairo.be.support.ErrorResponseAssertions.assertError;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sairo.be.domain.office.entity.OfficeMembershipRole;
import com.sairo.be.domain.office.service.OfficeClosureMembershipService;
import com.sairo.be.domain.office.service.OfficeWithdrawalService;
import com.sairo.be.global.error.ErrorCode;
import com.sairo.be.support.IntegrationTest;
import com.sairo.be.support.PropertyIntegrationTestBase;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class CoOwnerDisabledIntegrationTest extends PropertyIntegrationTestBase {

  @Autowired private OfficeWithdrawalService withdrawalService;
  @Autowired private OfficeClosureMembershipService closureService;
  @Autowired private PlatformTransactionManager transactions;

  @Test
  void 기본값은_꺼짐이라_지정할_수_없고_남아_있는_권한도_열리지_않는다() throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var partner = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    Cookie ownerCookie = cookieOf(owner);
    jdbcTemplate.update(
        "INSERT INTO office_co_owner (office_id, membership_id, status, can_manage_staff,"
            + " can_manage_consent, granted_by_membership_id, granted_at, updated_at) VALUES"
            + " (?, ?, 'ACTIVE', true, true, ?, now(), now())",
        owner.office().getId(),
        partner.membership().getId(),
        owner.membership().getId());

    mockMvc
        .perform(authedGet("/api/offices/current/co-owners", ownerCookie))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.enabled").value(false))
        .andExpect(jsonPath("$.canManage").value(false))
        .andExpect(jsonPath("$.items.length()").value(0));
    grantStepUp(ownerCookie);
    assertError(
        mockMvc.perform(
            jsonPutAs(
                "/api/offices/current/co-owners/" + partner.membership().getId(),
                "{\"permissions\":[\"STAFF\"]}",
                ownerCookie,
                null)),
        ErrorCode.FEATURE_NOT_OPEN);
    assertError(
        mockMvc.perform(authedGet("/api/offices/current/work-status", cookieOf(partner))),
        ErrorCode.FORBIDDEN);
  }

  @ParameterizedTest
  @ValueSource(strings = {"SUSPEND", "WITHDRAW", "CLOSE"})
  void 꺼져_있으면_소속이_끝나도_공동_대표_표를_읽거나_쓰지_않는다(String end) throws Exception {
    var owner = newStaff(OfficeMembershipRole.OWNER);
    var partner = staffIn(owner.office(), OfficeMembershipRole.AGENT);
    jdbcTemplate.execute("ALTER TABLE office_co_owner RENAME TO office_co_owner_hidden");
    try {
      mockMvc
          .perform(authedGet("/api/offices/current/work-status", cookieOf(owner)))
          .andExpect(status().isOk());
      if (end.equals("SUSPEND")) {
        mockMvc
            .perform(
                jsonPostAs(
                    "/api/memberships/" + partner.membership().getId() + "/suspend",
                    "{\"reason\":\"정리\"}",
                    cookieOf(owner)))
            .andExpect(status().isOk());
      } else {
        new TransactionTemplate(transactions)
            .executeWithoutResult(
                status -> {
                  if (end.equals("WITHDRAW")) {
                    withdrawalService.releaseForWithdrawal(partner.user().getId(), Instant.now());
                  } else {
                    closureService.releaseAll(owner.office().getId(), Instant.now());
                  }
                });
      }
    } finally {
      jdbcTemplate.execute("ALTER TABLE office_co_owner_hidden RENAME TO office_co_owner");
    }
    assertThat(
            jdbcTemplate.queryForObject(
                "SELECT status FROM office_membership WHERE id = ?",
                String.class,
                partner.membership().getId()))
        .isEqualTo(end.equals("SUSPEND") ? "SUSPENDED" : "REVOKED");
  }
}
